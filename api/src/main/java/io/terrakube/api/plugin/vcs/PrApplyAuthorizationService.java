package io.terrakube.api.plugin.vcs;

import io.terrakube.api.plugin.vcs.provider.bitbucket.BitBucketWebhookService;
import io.terrakube.api.plugin.vcs.provider.github.GitHubWebhookService;
import io.terrakube.api.plugin.vcs.provider.gitlab.GitLabWebhookService;
import io.terrakube.api.rs.vcs.Vcs;
import io.terrakube.api.rs.webhook.PrApplyRequirement;
import io.terrakube.api.rs.workspace.Workspace;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Decides whether the author of a "terrakube apply" comment may apply. The job that comment creates
 * auto-approves, so it skips the template's approval step and its team: without this check, anyone
 * who can comment on the pull request could apply it.
 *
 * <p>The author is checked against the repository, since a VCS login does not map to a Terrakube
 * user: GitHub and Bitbucket Cloud need write access or more, GitLab the Developer role or more.
 * When the provider cannot be asked, the apply is refused. Azure DevOps is not checked yet; with the
 * default {@link PrApplyRequirement#WRITE} its comments keep working as before and are logged.
 *
 * <p>With {@link PrApplyRequirement#APPROVED} (on the pull request trigger, or as the organization
 * minimum), the pull request must also be approved under the VCS's own rules. The decision is read
 * for the commit the apply will run on: the job checks out the head commit read when the comment
 * arrived, so if the head has moved since, the apply is refused and has to be asked for again.
 * On GitHub, whether an approval given on an earlier commit still counts is the repository's rule
 * (dismiss stale approvals). On GitLab, where "Reset approvals on push" needs Premium, Terrakube checks
 * it itself: only approvals given after the latest push count, as many as the merge request requires
 * ({@code GitLabWebhookService#getMergeRequestApproval}). Approvals are read from GitHub and GitLab
 * only: on Bitbucket and Azure DevOps a comment that needs one is refused, since nothing can confirm it.
 */
@Slf4j
@Service
@AllArgsConstructor
public class PrApplyAuthorizationService {

    /** The legacy "permission" field GitHub returns; "maintain" is reported as "write". */
    static final Set<String> GITHUB_APPLY_PERMISSIONS = Set.of("admin", "write");

    static final int GITLAB_DEVELOPER_ACCESS_LEVEL = 30;

    /** The effective repository permissions Bitbucket Cloud reports; "write" is needed to push. */
    static final Set<String> BITBUCKET_APPLY_PERMISSIONS = Set.of("admin", "write");

    /**
     * A GitHub or GitLab username that can be @-mentioned in the notice. Anything else, such as the
     * "unknown user" placeholder or a bot login, is quoted as code instead.
     */
    static final Pattern MENTIONABLE = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9_.-]{0,254}$");

    GitHubWebhookService gitHubWebhookService;
    GitLabWebhookService gitLabWebhookService;
    BitBucketWebhookService bitBucketWebhookService;

    /**
     * @return why the comment author may not apply, or empty when the apply can go ahead
     */
    public Optional<String> refusalReason(Workspace workspace, WebhookResult webhookResult,
            PrApplyRequirement triggerRequirement) {
        PrApplyRequirement requirement = PrApplyRequirement.strictest(triggerRequirement,
                workspace.getOrganization() != null ? workspace.getOrganization().getPrApplyMinRequirement() : null);
        Vcs vcs = workspace.getVcs();
        String author = webhookResult.getCreatedBy();
        if (vcs == null || vcs.getVcsType() == null) {
            if (requirement == PrApplyRequirement.APPROVED) {
                // Fail closed: an approval was asked for and nothing can confirm it.
                log.warn("Refusing PR apply comment by {} on workspace {}: approval required but no VCS connection",
                        author, workspace.getName());
                return Optional.of(cannotCheckQuoted(quote(author)));
            }
            log.warn("PR apply comment on workspace {} has no VCS connection to check the author against",
                    workspace.getName());
            return Optional.empty();
        }

        return switch (vcs.getVcsType()) {
            case GITHUB -> checkGitHub(workspace, vcs, author)
                    .or(() -> checkApproval(requirement, workspace, webhookResult, author,
                            () -> gitHubWebhookService.getPullRequestApproval(vcs, workspace.getSource(),
                                    prNumber(webhookResult))));
            case GITLAB -> checkGitLab(workspace, author, webhookResult.getCommentAuthorId())
                    .or(() -> checkApproval(requirement, workspace, webhookResult, author,
                            () -> gitLabWebhookService.getMergeRequestApproval(workspace, prNumber(webhookResult))));
            case BITBUCKET -> checkBitbucket(workspace, author, webhookResult.getCommentAuthorId())
                    .or(() -> approvalNotCheckable(requirement, workspace, vcs, author));
            default -> approvalNotCheckable(requirement, workspace, vcs, author).or(() -> {
                log.warn("PR apply comment by {} on workspace {} is not checked: no permission check for {}",
                        singleLineName(author), workspace.getName(), vcs.getVcsType());
                return Optional.empty();
            });
        };
    }

    /** Fail closed: approvals cannot be read from this provider yet, so a comment that needs one is refused. */
    private static Optional<String> approvalNotCheckable(PrApplyRequirement requirement, Workspace workspace, Vcs vcs,
            String author) {
        if (requirement != PrApplyRequirement.APPROVED) {
            return Optional.empty();
        }
        log.warn("Refusing PR apply comment by {} on workspace {}: approval required, not checked for {}",
                singleLineName(author), workspace.getName(), vcs.getVcsType());
        // Bitbucket and Azure DevOps send a display name, not a login: quote it, never mention.
        return Optional.of(approvalNotSupported(quote(author)));
    }

    private static String whoOf(String author) {
        return author == null || author.isBlank() ? "unknown user" : author;
    }

    private static int prNumber(WebhookResult webhookResult) {
        return webhookResult.getPrNumber() != null ? webhookResult.getPrNumber().intValue() : 0;
    }

    /**
     * The pull request must be approved, and the decision must be for the commit the job will check out
     * (the comment's commit): an approval of an earlier head does not let a later head be applied.
     */
    private Optional<String> checkApproval(PrApplyRequirement requirement, Workspace workspace,
            WebhookResult webhookResult, String author, Supplier<Optional<PullRequestApproval>> approvalLookup) {
        if (requirement != PrApplyRequirement.APPROVED) {
            return Optional.empty();
        }
        String who = whoOf(author);
        String commit = webhookResult.getCommit();
        if (prNumber(webhookResult) <= 0 || commit == null || commit.isBlank()) {
            log.error("PR apply comment by {} on workspace {} has no pull request number or commit to check", who,
                    workspace.getName());
            return Optional.of(cannotCheck(who));
        }
        Optional<PullRequestApproval> approval = approvalLookup.get();
        if (approval.isEmpty()) {
            return Optional.of(cannotCheck(who));
        }
        if (approval.get().headSha() == null || approval.get().headSha().isBlank()) {
            // Without the head the decision cannot be tied to the commit; asking again would not help.
            log.error("PR apply comment by {} on workspace {}: the provider returned no head commit", who,
                    workspace.getName());
            return Optional.of(cannotCheck(who));
        }
        if (approval.get().state() == null) {
            log.error("PR apply comment by {} on workspace {}: the provider returned no pull request state", who,
                    workspace.getName());
            return Optional.of(cannotCheck(who));
        }
        if (!approval.get().open()) {
            // An approval does not survive the pull request being closed: a closed one was not accepted as it is.
            log.info("Refusing PR apply comment by {} on workspace {}: pull request is {}", who, workspace.getName(),
                    approval.get().state());
            return Optional.of(notOpen(who, approval.get().state()));
        }
        if (!commit.equals(approval.get().headSha())) {
            log.info("Refusing PR apply comment by {} on workspace {}: head moved from {} to {}", who,
                    workspace.getName(), commit, approval.get().headSha());
            return Optional.of(headMoved(who));
        }
        if (!approval.get().approved()) {
            log.info("Refusing PR apply comment by {} on workspace {}: pull request is not approved ({})", who,
                    workspace.getName(), approval.get().decision());
            if (PullRequestApproval.NO_REVIEW_REQUIRED.equals(approval.get().decision())) {
                // Commenting again after an approval would not help: the repository must require a review first.
                return Optional.of(noReviewRequired(who));
            }
            if (approval.get().approvedBeforeLatestPush()) {
                // Clicking Approve again does nothing on GitLab: the approval has to be revoked and given again.
                return Optional.of(approvedBeforeLatestPush(who, approval.get().decision()));
            }
            return Optional.of(notApproved(who, approval.get().decision()));
        }
        return Optional.empty();
    }

    private Optional<String> checkGitHub(Workspace workspace, Vcs vcs, String author) {
        if (author == null || author.isBlank()) {
            return Optional.of(cannotCheck(whoOf(author)));
        }
        Optional<String> permission = gitHubWebhookService.getRepositoryPermission(vcs, workspace.getSource(), author);
        if (permission.isEmpty()) {
            return Optional.of(cannotCheck(author));
        }
        if (!GITHUB_APPLY_PERMISSIONS.contains(permission.get())) {
            log.info("Refusing PR apply comment by {} on workspace {}: repository permission is {}", author,
                    workspace.getName(), permission.get());
            return Optional.of(notAllowed(mention(author), "write access to the repository"));
        }
        return Optional.empty();
    }

    private Optional<String> checkGitLab(Workspace workspace, String author, String authorId) {
        String who = whoOf(author);
        if (authorId == null || authorId.isBlank()) {
            return Optional.of(cannotCheck(who));
        }
        Optional<Integer> accessLevel = gitLabWebhookService.getProjectAccessLevel(workspace, authorId);
        if (accessLevel.isEmpty()) {
            return Optional.of(cannotCheck(who));
        }
        if (accessLevel.get() < GITLAB_DEVELOPER_ACCESS_LEVEL) {
            log.info("Refusing PR apply comment by {} on workspace {}: project access level is {}", who,
                    workspace.getName(), accessLevel.get());
            return Optional.of(notAllowed(mention(who), "the Developer role or higher in the project"));
        }
        return Optional.empty();
    }

    /** Bitbucket Cloud sends a display name, which is quoted in the notice and never mentioned. */
    private Optional<String> checkBitbucket(Workspace workspace, String author, String authorUuid) {
        String who = singleLineName(author);
        if (authorUuid == null || authorUuid.isBlank()) {
            return Optional.of(cannotCheckQuoted(quote(author)));
        }
        Optional<String> permission = bitBucketWebhookService.getRepositoryPermission(workspace, authorUuid);
        if (permission.isEmpty()) {
            return Optional.of(cannotCheckQuoted(quote(author)));
        }
        if (!BITBUCKET_APPLY_PERMISSIONS.contains(permission.get())) {
            log.info("Refusing PR apply comment by {} on workspace {}: repository permission is {}", who,
                    workspace.getName(), permission.get());
            return Optional.of(notAllowed(quote(author), "write access to the repository"));
        }
        return Optional.empty();
    }

    /**
     * Mentions the comment author, so the notice reaches them; quotes what is not a plain username.
     * Only for GitHub and GitLab, which send the author's login: other providers send a display name,
     * which could mention someone else.
     */
    static String mention(String author) {
        if (author != null && MENTIONABLE.matcher(author).matches()) {
            return "@" + author;
        }
        return quote(author);
    }

    /** Quotes a name as code, cleaned by {@link #singleLineName}. */
    static String quote(String author) {
        return "`" + singleLineName(author) + "`";
    }

    /**
     * The author without backticks and line breaks, or "unknown user" when nothing is left. A Bitbucket display
     * name is free text: cleaned, it cannot close the code span of the notice and add markdown, such as a link,
     * to it, nor start a new line in the log.
     */
    static String singleLineName(String author) {
        String name = author == null ? ""
                : author.replace("`", "").replaceAll("[\\p{Cc}\\p{Zl}\\p{Zp}]+", " ").strip();
        return name.isEmpty() ? "unknown user" : name;
    }

    /** @param formattedAuthor the author, already mentioned or quoted */
    private static String notAllowed(String formattedAuthor, String requirement) {
        return "%s cannot apply from a comment: it needs %s. Apply this plan from the Terrakube UI, or ask someone who has it."
                .formatted(formattedAuthor, requirement);
    }

    private static String notApproved(String author, String decision) {
        return "%s cannot apply from a comment: this workspace requires the pull request to be approved first (current state: %s). Comment again once it is approved, or apply this plan from the Terrakube UI."
                .formatted(mention(author), decision);
    }

    private static String approvedBeforeLatestPush(String author, String decision) {
        return "%s cannot apply from a comment: this workspace requires the pull request to be approved after its latest push (current state: %s). On GitLab, ask the approver to revoke their approval and approve again, then comment again, or apply this plan from the Terrakube UI."
                .formatted(mention(author), decision);
    }

    private static String notOpen(String author, String state) {
        return "%s cannot apply from a comment: the pull request is not open (state: %s). Reopen it to apply from a comment, or apply this plan from the Terrakube UI."
                .formatted(mention(author), state.toLowerCase(Locale.ROOT));
    }

    private static String noReviewRequired(String author) {
        return "%s cannot apply from a comment: this workspace requires an approved pull request, but the repository's branch protection does not require a review, so GitHub never reports the pull request as approved. Require a pull request review in the branch protection of the base branch, or apply this plan from the Terrakube UI."
                .formatted(mention(author));
    }

    private static String approvalNotSupported(String quotedAuthor) {
        return "%s cannot apply from a comment: this workspace requires an approved pull request, and Terrakube cannot check approvals on this VCS provider yet. Apply this plan from the Terrakube UI."
                .formatted(quotedAuthor);
    }

    private static String headMoved(String author) {
        return "The pull request changed while the apply requested by %s was being checked, so it was not started. Review the latest commit and comment again."
                .formatted(mention(author));
    }

    private static String cannotCheck(String author) {
        return cannotCheckQuoted(mention(author));
    }

    private static String cannotCheckQuoted(String formattedAuthor) {
        return "Could not check whether %s may apply from a comment, so the apply was not started. If this was a temporary error, comment again; otherwise apply this plan from the Terrakube UI."
                .formatted(formattedAuthor);
    }
}

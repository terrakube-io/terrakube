package io.terrakube.api.plugin.vcs;

/**
 * Whether a pull request is approved under the VCS's own rules, read together with the head commit
 * the decision applies to.
 *
 * @param approved whether the VCS considers the pull request approved
 * @param decision the provider's own wording, for logs and the refusal notice (for example GitHub's
 *                 {@code REVIEW_REQUIRED}); never null
 * @param headSha  the head commit of the pull request when the decision was read, or null if unknown
 * @param state    the provider's state of the pull request ({@code OPEN}, {@code CLOSED}, {@code MERGED} on
 *                 GitHub; {@code opened}, {@code closed}, {@code merged}, {@code locked} on GitLab), or null
 *                 if unknown
 */
public record PullRequestApproval(boolean approved, String decision, String headSha, String state) {

    /** Only an open pull request may be applied: a closed or merged one was not accepted as it is. */
    public boolean open() {
        return "OPEN".equals(state) || "opened".equals(state);
    }

    /**
     * GitHub's decision when no branch protection requires a review ({@code reviewDecision} is null): the
     * pull request can never read as approved, however many reviews approve it.
     */
    public static final String NO_REVIEW_REQUIRED = "no review required";

    /** GitLab's decision when every approval was given before the current head was pushed. */
    public static final String APPROVED_BEFORE_LATEST_PUSH = "approved before the latest push";

    private static final String FRESH_APPROVALS_SUFFIX = " approvals given after the latest push";

    /** GitLab's decision when fewer approvals than required were given after the current head was pushed. */
    public static String freshApprovals(long fresh, int required) {
        return "only %d of %d%s".formatted(fresh, required, FRESH_APPROVALS_SUFFIX);
    }

    /** Whether the pull request was approved, but not after its latest push: an approver has to approve again. */
    public boolean approvedBeforeLatestPush() {
        return APPROVED_BEFORE_LATEST_PUSH.equals(decision)
                || (decision != null && decision.endsWith(FRESH_APPROVALS_SUFFIX));
    }
}

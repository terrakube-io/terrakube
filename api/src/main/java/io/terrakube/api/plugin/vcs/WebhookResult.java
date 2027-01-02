package io.terrakube.api.plugin.vcs;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.terrakube.api.plugin.execution.WorkspaceBranchPolicy;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;
import lombok.extern.slf4j.Slf4j;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

@Getter
@Setter
@ToString
@Slf4j
@JsonIgnoreProperties(ignoreUnknown = true)
public class WebhookResult {
    // SQL Server sizes the varchar(512) comments column in bytes, not characters.
    private static final int MAX_TITLE_BYTES = 512;

    private String workspaceId;
    private String branch;
    private String baseBranch;
    private boolean isValid;
    private String event;
    private String createdBy;
    private String via;
    private List<String> fileChanges;
    private String commit;
    private String runTitle;
    private Number prNumber;
    private boolean isRelease;
    private String commentBody;
    private String commentCommand;
    private String commentId;
    /** Provider id of the comment author, for providers whose permission API takes an id (GitLab, Bitbucket). */
    private String commentAuthorId;
    private boolean isPrComment;
    private String prFilesUrl;
    private String rawPayload;
    private String prDetailsUrl;
    /** The tag that was pushed or created, or null. Marks the modules of the repository due for a refresh. */
    private String tag;

    public void setRunTitle(String value) {
        String title = value == null ? "" : value.lines().findFirst().orElse("").strip();
        int end = 0;
        int bytes = 0;
        while (end < title.length()) {
            int next = title.offsetByCodePoints(end, 1);
            bytes += title.substring(end, next).getBytes(StandardCharsets.UTF_8).length;
            if (bytes > MAX_TITLE_BYTES) {
                break;
            }
            end = next;
        }
        title = title.substring(0, end);
        runTitle = title.isEmpty() ? null : title;
    }

    public WebhookResult copy() {
        WebhookResult copy = new WebhookResult();
        copy.workspaceId = this.workspaceId;
        copy.branch = this.branch;
        copy.baseBranch = this.baseBranch;
        copy.isValid = this.isValid;
        copy.event = this.event;
        copy.createdBy = this.createdBy;
        copy.via = this.via;
        copy.fileChanges = this.fileChanges != null ? new ArrayList<>(this.fileChanges) : null;
        copy.commit = this.commit;
        copy.runTitle = this.runTitle;
        copy.prNumber = this.prNumber;
        copy.isRelease = this.isRelease;
        copy.commentBody = this.commentBody;
        copy.commentCommand = this.commentCommand;
        copy.commentId = this.commentId;
        copy.commentAuthorId = this.commentAuthorId;
        copy.isPrComment = this.isPrComment;
        copy.prFilesUrl = this.prFilesUrl;
        copy.rawPayload = this.rawPayload;
        copy.prDetailsUrl = this.prDetailsUrl;
        copy.tag = this.tag;
        return copy;
    }

    /** Whether this result is for a pull request or a comment command on one. */
    @JsonIgnore
    public boolean isPullRequestOrComment() {
        if (isRelease) {
            return false;
        }
        return isPrComment || prNumber != null
                || "pull_request".equals(event) || "merge_request".equals(event);
    }

    /** What started the run, for the workspace branch policy. Derived from the other fields, so not serialized. */
    @JsonIgnore
    public WorkspaceBranchPolicy.Source getBranchPolicySource() {
        if (isRelease) {
            return WorkspaceBranchPolicy.Source.RELEASE;
        }
        return isPullRequestOrComment() ? WorkspaceBranchPolicy.Source.PULL_REQUEST : WorkspaceBranchPolicy.Source.PUSH;
    }

    /**
     * Tag creation events (GitHub create, GitLab tag_push) only refresh modules. Workspaces never received them,
     * so they must not reach the workspace matching.
     */
    @JsonIgnore
    public boolean isModuleOnly() {
        return "create".equals(event) || "tag_push".equals(event);
    }

    public String getNormalizedEvent() {
        String normalizedEvent = "unknown";
        if (this.event != null) {
            switch (this.event) {
                case "push":
                    normalizedEvent = "push";
                    break;
                case "pull_request":
                case "merge_request":
                    normalizedEvent = "pull_request";
                    break;
                case "issue_comment":
                case "note":
                    normalizedEvent = "pr_comment";
                    break;
                case "release":
                    normalizedEvent = "release";
                    break;
                default:
                    normalizedEvent = "unknown";
                    break;
            }
        }
        log.info("Current event {} Normalized event: {}", this.event, normalizedEvent);
        return normalizedEvent;
    }
}

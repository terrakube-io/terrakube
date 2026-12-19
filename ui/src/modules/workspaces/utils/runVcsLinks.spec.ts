import runVcsLinks from "./runVcsLinks";

const SHA = "2d75a3a9c1f04e8b7d6a5c4b3a291807f6e5d4c3";

describe("runVcsLinks", () => {
  // source, via -> pull request #7 and commit SHA
  test.each([
    [
      "https://github.com/acme/infra.git",
      "Github",
      "PR #7",
      "https://github.com/acme/infra/pull/7",
      `https://github.com/acme/infra/commit/${SHA}`,
    ],
    [
      "git@github.com:acme/infra.git",
      "Github",
      "PR #7",
      "https://github.com/acme/infra/pull/7",
      `https://github.com/acme/infra/commit/${SHA}`,
    ],
    // Self-hosted: the hostname says nothing, the webhook that made the run does.
    [
      "https://git.acme.internal/platform/infra.git",
      "Github",
      "PR #7",
      "https://git.acme.internal/platform/infra/pull/7",
      `https://git.acme.internal/platform/infra/commit/${SHA}`,
    ],
    [
      "https://gitlab.acme.internal/group/sub/infra.git",
      "Gitlab",
      "MR !7",
      "https://gitlab.acme.internal/group/sub/infra/-/merge_requests/7",
      `https://gitlab.acme.internal/group/sub/infra/-/commit/${SHA}`,
    ],
    [
      "git@bitbucket.org:acme/infra.git",
      "Bitbucket",
      "PR #7",
      "https://bitbucket.org/acme/infra/pull-requests/7",
      `https://bitbucket.org/acme/infra/commits/${SHA}`,
    ],
    [
      "https://bitbucket.acme.internal/scm/PLAT/infra.git",
      "Bitbucket",
      "PR #7",
      "https://bitbucket.acme.internal/projects/PLAT/repos/infra/pull-requests/7",
      `https://bitbucket.acme.internal/projects/PLAT/repos/infra/commits/${SHA}`,
    ],
    [
      "ssh://git@github.com/acme/infra.git",
      "Github",
      "PR #7",
      "https://github.com/acme/infra/pull/7",
      `https://github.com/acme/infra/commit/${SHA}`,
    ],
    [
      "ssh://git@bitbucket.acme.internal:7999/plat/infra.git",
      "Bitbucket",
      "PR #7",
      "https://bitbucket.acme.internal/projects/plat/repos/infra/pull-requests/7",
      `https://bitbucket.acme.internal/projects/plat/repos/infra/commits/${SHA}`,
    ],
    // Bitbucket Server personal repositories clone from ~user but browse under /users/user.
    [
      "https://bitbucket.acme.internal/scm/~jdoe/infra.git",
      "Bitbucket",
      "PR #7",
      "https://bitbucket.acme.internal/users/jdoe/repos/infra/pull-requests/7",
      `https://bitbucket.acme.internal/users/jdoe/repos/infra/commits/${SHA}`,
    ],
    [
      "ssh://git@bitbucket.acme.internal:7999/~jdoe/infra.git",
      "Bitbucket",
      "PR #7",
      "https://bitbucket.acme.internal/users/jdoe/repos/infra/pull-requests/7",
      `https://bitbucket.acme.internal/users/jdoe/repos/infra/commits/${SHA}`,
    ],
    [
      "https://acme@dev.azure.com/acme/platform/_git/infra",
      "AzureDevops",
      "PR !7",
      "https://dev.azure.com/acme/platform/_git/infra/pullrequest/7",
      `https://dev.azure.com/acme/platform/_git/infra/commit/${SHA}`,
    ],
    [
      "git@ssh.dev.azure.com:v3/acme/platform/infra",
      "AzureDevops",
      "PR !7",
      "https://dev.azure.com/acme/platform/_git/infra/pullrequest/7",
      `https://dev.azure.com/acme/platform/_git/infra/commit/${SHA}`,
    ],
    // Legacy visualstudio.com SSH; the organisation is browsable on dev.azure.com.
    [
      "ssh://acme@vs-ssh.visualstudio.com:22/v3/acme/platform/infra",
      "AzureDevops",
      "PR !7",
      "https://dev.azure.com/acme/platform/_git/infra/pullrequest/7",
      `https://dev.azure.com/acme/platform/_git/infra/commit/${SHA}`,
    ],
  ])("%s via %s", (source, via, prLabel, prHref, commitHref) => {
    expect(runVcsLinks({ source, via, prNumber: 7, commitId: SHA })).toEqual({
      pullRequest: { label: prLabel, href: prHref },
      commit: { label: "2d75a3a", href: commitHref },
    });
  });

  test("a push to the branch has a commit but no pull request", () => {
    expect(runVcsLinks({ source: "https://github.com/acme/infra", via: "Github", commitId: SHA })).toEqual({
      commit: { label: "2d75a3a", href: `https://github.com/acme/infra/commit/${SHA}` },
    });
  });

  test("a run queued in the UI still links its commit, recognising the host", () => {
    expect(runVcsLinks({ source: "https://gitlab.com/acme/infra.git", via: "UI", commitId: SHA }).commit?.href).toBe(
      `https://gitlab.com/acme/infra/-/commit/${SHA}`
    );
  });

  test("a run queued in the UI on a self-hosted host links via the workspace's VCS connection", () => {
    expect(
      runVcsLinks({
        source: "https://git.acme.internal/platform/infra.git",
        vcsType: "GITHUB_ENTERPRISE",
        via: "UI",
        commitId: SHA,
      }).commit?.href
    ).toBe(`https://git.acme.internal/platform/infra/commit/${SHA}`);
  });

  test("the webhook that made the run outranks the workspace's VCS connection", () => {
    expect(
      runVcsLinks({
        source: "https://git.acme.internal/platform/infra.git",
        vcsType: "GITHUB",
        via: "Gitlab",
        prNumber: 7,
      }).pullRequest
    ).toEqual({ label: "MR !7", href: "https://git.acme.internal/platform/infra/-/merge_requests/7" });
  });

  test("Azure DevOps through a service principal or managed identity is still Azure DevOps", () => {
    expect(
      runVcsLinks({
        source: "https://devops.acme.internal/Collection/platform/_git/infra",
        vcsType: "AZURE_SP_MI",
        via: "UI",
        commitId: SHA,
      }).commit?.href
    ).toBe(`https://devops.acme.internal/Collection/platform/_git/infra/commit/${SHA}`);
  });

  test("a pull request with no usable link is still named in its provider's words", () => {
    expect(runVcsLinks({ source: "empty", vcsType: "GITLAB_ENTERPRISE", via: "UI", prNumber: 7 })).toEqual({
      pullRequest: { label: "MR !7" },
    });
  });

  test("an unrecognised host with no webhook behind the run is not guessed at", () => {
    expect(runVcsLinks({ source: "https://code.gitea.io/acme/infra.git", via: "UI", commitId: SHA })).toEqual({
      commit: { label: "2d75a3a" },
    });
  });

  test.each([
    "empty",
    "",
    "javascript:alert(1)//github.com/a/b",
    "file:///etc/passwd",
    "https://github.com/",
    // An owner is not a repository.
    "https://github.com/acme",
    "https://dev.azure.com/acme",
  ])("source %j yields labels but no links", (source) => {
    expect(runVcsLinks({ source, via: "Github", prNumber: 7, commitId: SHA })).toEqual({
      pullRequest: { label: "PR #7" },
      commit: { label: "2d75a3a" },
    });
  });

  test.each([
    undefined,
    null,
    "",
    "000000000",
    "0000000000000000000000000000000000000000",
    "main",
    "abc",
    "2d75a3a; rm",
  ])("commit %j is no commit", (commitId) => {
    expect(runVcsLinks({ source: "https://github.com/acme/infra", via: "Github", commitId }).commit).toBeUndefined();
  });

  test.each([undefined, null, 0, -1, 1.5])("PR number %j is no pull request", (prNumber) => {
    expect(runVcsLinks({ source: "https://github.com/acme/infra", via: "Github", prNumber })).toEqual({});
  });
});

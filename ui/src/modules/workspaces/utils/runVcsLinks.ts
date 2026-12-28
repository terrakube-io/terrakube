import formatSshUrl from "./formatSshUrl";
import getVcsTypeFromUrl from "./getVcsTypeFromUrl";
import { JobVia, VcsType } from "@/domain/types";

export type VcsRunLink = {
  /** Absent when the repository has no web address we can build links on; render `label` as text then. */
  href?: string;
  label: string;
};

export type VcsRunLinks = {
  pullRequest?: VcsRunLink;
  commit?: VcsRunLink;
};

type Provider = VcsType.GITHUB | VcsType.GITLAB | VcsType.BITBUCKET | VcsType.AZURE_DEVOPS;

/** A repository's web UI root and URL format. */
type RepoWeb = { provider: Provider; root: string };

const PROVIDER_BY_VIA: Record<string, Provider> = {
  [JobVia.Github]: VcsType.GITHUB,
  [JobVia.Gitlab]: VcsType.GITLAB,
  [JobVia.Bitbucket]: VcsType.BITBUCKET,
  [JobVia.AzureDevops]: VcsType.AZURE_DEVOPS,
};

/** The workspace's configured VCS connection (vcs.vcsType) */
const PROVIDER_BY_VCS_TYPE: Record<string, Provider> = {
  GITHUB: VcsType.GITHUB,
  GITHUB_APP: VcsType.GITHUB,
  GITHUB_ENTERPRISE: VcsType.GITHUB,
  GITLAB: VcsType.GITLAB,
  GITLAB_ENTERPRISE: VcsType.GITLAB,
  GITLAB_COMMUNITY: VcsType.GITLAB,
  BITBUCKET: VcsType.BITBUCKET,
  BITBUCKET_SERVER: VcsType.BITBUCKET,
  AZURE_DEVOPS: VcsType.AZURE_DEVOPS,
  AZURE_DEVOPS_SERVER: VcsType.AZURE_DEVOPS,
  // Azure DevOps reached through a service principal or managed identity.
  AZURE_SP_MI: VcsType.AZURE_DEVOPS,
};

const isProvider = (type: VcsType): type is Provider => Object.values(PROVIDER_BY_VIA).includes(type as Provider);

/**
 * Which provider's URL scheme to use, most authoritative first:
 * 1. the run's `via`: where the webhook came from
 * 2. the workspace's VCS connection
 * 3. a well-known hostname
 */
function pickProvider(
  via: string | undefined,
  vcsType: string | undefined,
  url: URL | undefined
): Provider | undefined {
  const fromHost = url ? getVcsTypeFromUrl(url.href) : VcsType.UNKNOWN;
  return (
    (via && PROVIDER_BY_VIA[via]) ||
    (vcsType && PROVIDER_BY_VCS_TYPE[vcsType]) ||
    (isProvider(fromHost) ? fromHost : undefined)
  );
}

/** The repository's web address, if the source is a URL we can browse. Only ever http(s). */
function parseWebUrl(source: string | undefined): URL | undefined {
  if (!source) return undefined;
  let url: URL;
  try {
    url = new URL(formatSshUrl(source.trim()));
  } catch {
    return undefined;
  }
  // The source is user input: only ever put a web address in an href, never e.g. javascript: or file:.
  return url.protocol === "https:" || url.protocol === "http:" ? url : undefined;
}

/** Restore the web path after formatSshUrl removes the Azure clone marker for display. */
export function azureRepositoryPath(segments: string[]): string[] {
  if (segments.length < 2 || segments.includes("_git")) return segments;
  return [...segments.slice(0, -1), "_git", segments[segments.length - 1]!];
}

function parseRepoWeb(url: URL | undefined, provider: Provider | undefined): RepoWeb | undefined {
  if (!url || !provider) return undefined;
  let segments = url.pathname.split("/").filter(Boolean);
  // Every provider names a repository with at least two segments (owner/repo, group/repo, project/repo, ...).
  if (segments.length < 2) return undefined;
  if (provider === VcsType.AZURE_DEVOPS) segments = azureRepositoryPath(segments);
  if (provider === VcsType.BITBUCKET && url.hostname !== "bitbucket.org") {
    // Bitbucket Server/Data Center clones from /scm/<project>/<repo> (https) or /<project>/<repo> (ssh), but
    // browses at /projects/<project>/repos/<repo>, or /users/<user>/repos/<repo> for a personal repository,
    // which clones from ~<user>. Bitbucket Cloud is always bitbucket.org.
    if (segments[0] === "scm") segments.shift();
    if (segments.length !== 2) return undefined;
    const [owner, repo] = segments;
    segments.splice(0, 2, ...(owner.startsWith("~") ? ["users", owner.slice(1)] : ["projects", owner]), "repos", repo);
  }
  return { provider, root: `${url.origin}/${segments.join("/")}` };
}

const pullRequestPath: Record<Provider, (n: number) => string> = {
  [VcsType.GITHUB]: (n) => `/pull/${n}`,
  [VcsType.GITLAB]: (n) => `/-/merge_requests/${n}`,
  [VcsType.BITBUCKET]: (n) => `/pull-requests/${n}`,
  [VcsType.AZURE_DEVOPS]: (n) => `/pullrequest/${n}`,
};

const pullRequestLabel: Record<Provider, (n: number) => string> = {
  [VcsType.GITHUB]: (n) => `PR #${n}`,
  [VcsType.GITLAB]: (n) => `MR !${n}`,
  [VcsType.BITBUCKET]: (n) => `PR #${n}`,
  [VcsType.AZURE_DEVOPS]: (n) => `PR !${n}`,
};

const commitPath: Record<Provider, (sha: string) => string> = {
  [VcsType.GITHUB]: (sha) => `/commit/${sha}`,
  [VcsType.GITLAB]: (sha) => `/-/commit/${sha}`,
  [VcsType.BITBUCKET]: (sha) => `/commits/${sha}`,
  [VcsType.AZURE_DEVOPS]: (sha) => `/commit/${sha}`,
};

/** Webhook runs store "000000000" when there is no commit. */
const parseCommitId = (commitId: string | null | undefined): string | undefined =>
  commitId && /^[0-9a-f]{7,64}$/i.test(commitId) && !/^0+$/.test(commitId) ? commitId : undefined;

/** Where a run came from in version control: PR/commit links. */
export default function runVcsLinks(run: {
  source?: string;
  /** The workspace's VCS connection type (vcs.vcsType), when it has one. */
  vcsType?: string;
  via?: string;
  prNumber?: number | null;
  commitId?: string | null;
}): VcsRunLinks {
  const url = parseWebUrl(run.source);
  const provider = pickProvider(run.via, run.vcsType, url);
  const repo = parseRepoWeb(url, provider);
  const links: VcsRunLinks = {};

  const prNumber =
    run.prNumber != null && Number.isInteger(run.prNumber) && run.prNumber > 0 ? run.prNumber : undefined;
  if (prNumber) {
    links.pullRequest = {
      href: repo ? repo.root + pullRequestPath[repo.provider](prNumber) : undefined,
      // Without a known provider, call it a PR: the word most people use.
      label: pullRequestLabel[provider ?? VcsType.GITHUB](prNumber),
    };
  }

  const commitId = parseCommitId(run.commitId);
  if (commitId) {
    links.commit = {
      href: repo ? repo.root + commitPath[repo.provider](commitId) : undefined,
      label: commitId.substring(0, 7),
    };
  }
  return links;
}

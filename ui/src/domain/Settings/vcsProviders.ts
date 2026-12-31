import { apiUrl } from "@/config/apiUrls";
import axiosInstance from "@/config/axiosConfig";
import { getUiRedirectUri } from "@/config/basePath";
import { VcsConnectionType, VcsType, VcsTypeExtended } from "../types";

// Vite replaces this expression at build time. The browser does not need the Node types or a process shim.
declare const process: { env: { NODE_ENV: string } };

// Provider facts shared by the VCS list, add and edit pages.

export const VCS_LABELS: Record<string, string> = {
  GITHUB: "GitHub",
  GITHUB_APP: "GitHub App",
  GITHUB_ENTERPRISE: "GitHub Enterprise",
  GITLAB: "GitLab",
  GITLAB_ENTERPRISE: "GitLab Enterprise",
  GITLAB_COMMUNITY: "GitLab Community Edition",
  BITBUCKET: "Bitbucket",
  BITBUCKET_SERVER: "Bitbucket Server",
  AZURE_DEVOPS: "Azure DevOps",
  AZURE_DEVOPS_SERVER: "Azure DevOps Server",
};

export const vcsLabel = (vcs: VcsTypeExtended) => VCS_LABELS[vcs] ?? "GitHub";

const DOCS = "https://docs.terrakube.io/user-guide/vcs-providers";

export const getDocsUrl = (vcs: VcsTypeExtended): string => {
  switch (vcs) {
    case "GITLAB":
      return `${DOCS}/gitlab.com`;
    case "GITLAB_ENTERPRISE":
    case "GITLAB_COMMUNITY":
      return `${DOCS}/gitlab-ee-and-ce`;
    case "BITBUCKET":
      return `${DOCS}/bitbucket.com`;
    case "BITBUCKET_SERVER":
      return `${DOCS}/bitbucket-server`;
    case "AZURE_DEVOPS":
    case "AZURE_DEVOPS_SERVER":
      return `${DOCS}/azure-devops`;
    case "GITHUB_ENTERPRISE":
      return `${DOCS}/github-enterprise`;
    case "GITHUB_APP":
      return `${DOCS}/github-app`;
    default:
      return `${DOCS}/github.com`;
  }
};

// The API's provider type for each picker option.
export const getVcsType = (vcs: VcsTypeExtended): VcsType => {
  switch (vcs) {
    case "GITLAB":
    case "GITLAB_ENTERPRISE":
    case "GITLAB_COMMUNITY":
      return VcsType.GITLAB;
    case "BITBUCKET":
    case "BITBUCKET_SERVER":
      return VcsType.BITBUCKET;
    case "AZURE_DEVOPS":
    case "AZURE_DEVOPS_SERVER":
      return VcsType.AZURE_SP_MI;
    default:
      return VcsType.GITHUB;
  }
};

const DEFAULT_ENDPOINTS: Partial<Record<VcsType, string>> = {
  [VcsType.GITHUB]: "https://github.com",
  [VcsType.GITLAB]: "https://gitlab.com",
  [VcsType.BITBUCKET]: "https://bitbucket.org",
  [VcsType.AZURE_SP_MI]: "https://app.vssps.visualstudio.com",
};

export const getVcsTypeExtended = (
  vcsType: VcsType,
  connectionType: VcsConnectionType,
  endpoint: string | null | undefined
): VcsTypeExtended => {
  const ep = endpoint ?? "";
  const isDefault = !ep || ep === (DEFAULT_ENDPOINTS[vcsType] ?? "");

  switch (vcsType) {
    case VcsType.GITHUB:
      if (connectionType === VcsConnectionType.STANDALONE) {
        return isDefault ? VcsTypeExtended.GITHUB_APP : VcsTypeExtended.GITHUB_ENTERPRISE;
      }
      return isDefault ? VcsTypeExtended.GITHUB : VcsTypeExtended.GITHUB_ENTERPRISE;
    case VcsType.GITLAB:
      return isDefault ? VcsTypeExtended.GITLAB : VcsTypeExtended.GITLAB_ENTERPRISE;
    case VcsType.BITBUCKET:
      return isDefault ? VcsTypeExtended.BITBUCKET : VcsTypeExtended.BITBUCKET_SERVER;
    case VcsType.AZURE_SP_MI:
    case VcsType.AZURE_DEVOPS:
      return isDefault ? VcsTypeExtended.AZURE_DEVOPS : VcsTypeExtended.AZURE_DEVOPS_SERVER;
    default:
      return VcsTypeExtended.GITHUB;
  }
};

// Cloud-hosted providers use fixed URLs; self-hosted ones ask for them.
export const usesFixedUrls = (vcs: VcsTypeExtended): boolean =>
  ["GITHUB", "GITHUB_APP", "GITLAB", "BITBUCKET", "AZURE_DEVOPS"].includes(vcs);

export const getClientIdName = (vcs: VcsTypeExtended, connectionType: VcsConnectionType): string => {
  switch (vcs) {
    case "GITLAB":
    case "GITLAB_ENTERPRISE":
    case "GITLAB_COMMUNITY":
      return "Application ID";
    case "BITBUCKET":
    case "BITBUCKET_SERVER":
      return "Key";
    case "AZURE_DEVOPS":
    case "AZURE_DEVOPS_SERVER":
      return "Managed identity app ID";
    default:
      return connectionType === VcsConnectionType.OAUTH ? "Client ID" : "App ID";
  }
};

export const getSecretIdName = (vcs: VcsTypeExtended, connectionType: VcsConnectionType): string => {
  switch (vcs) {
    case "GITLAB":
    case "GITLAB_ENTERPRISE":
    case "GITLAB_COMMUNITY":
    case "BITBUCKET":
    case "BITBUCKET_SERVER":
      return "Secret";
    case "AZURE_DEVOPS":
    case "AZURE_DEVOPS_SERVER":
      return "Client secret";
    default:
      return connectionType === VcsConnectionType.OAUTH ? "Client secret" : "Private key (PKCS#8)";
  }
};

export const validatePrivateKeyFormat = (_: unknown, value: string) => {
  if (!value) return Promise.resolve();
  if (!value.includes("-----BEGIN PRIVATE KEY-----")) {
    return Promise.reject(new Error("Private key must be in PKCS#8 format (-----BEGIN PRIVATE KEY-----)"));
  }
  if (!value.includes("-----END PRIVATE KEY-----")) {
    return Promise.reject(new Error("Private key is incomplete (missing -----END PRIVATE KEY-----)"));
  }
  return Promise.resolve();
};

export const validateUrlFormat = (_: unknown, value: string) => {
  if (!value) return Promise.resolve();
  try {
    const url = new URL(value);
    if (url.protocol !== "http:" && url.protocol !== "https:") {
      return Promise.reject(new Error("URL must start with http:// or https://"));
    }
    return Promise.resolve();
  } catch {
    return Promise.reject(new Error("Enter a valid URL, for example https://git.example.com"));
  }
};

export const getApiOrigin = () => new URL(window._env_.REACT_APP_TERRAKUBE_API_URL).origin;

export const vcsReturnUrl = (orgId: string) =>
  `${getUiRedirectUri().replace(/\/+$/, "")}/organizations/${orgId}/settings/vcs`;

const authorityOf = (value: string) => /^https?:\/\/([^/?#]+)/i.exec(value)?.[1];

export const needsVcsReturnUrlRepair = (value?: string | null): boolean => {
  if (!value?.trim()) return false;
  const authority = authorityOf(value);
  if (!authority || authority.includes("@") || /[\s\\]/.test(value)) return true;
  try {
    return new URL(value).origin !== new URL(getUiRedirectUri()).origin;
  } catch {
    return true;
  }
};

const endpointError = "Use an HTTPS VCS base URL without credentials, query or fragment.";

const checkedProviderUrl = (value: string, base: boolean): URL => {
  // URL normalizes empty userinfo and abbreviated IPv4 addresses. Check the original authority first.
  const authority = authorityOf(value);
  if (!authority || authority.includes("@") || /[\s\\]/.test(value) || (base && /[?#]/.test(value))) {
    throw new Error(endpointError);
  }
  let url: URL;
  try {
    url = new URL(value);
  } catch {
    throw new Error(endpointError);
  }
  const allowLocalHttp =
    (process.env.NODE_ENV === "development" || process.env.NODE_ENV === "test") &&
    window._env_?.REACT_APP_VCS_ALLOW_HTTP_LOOPBACK === "true" &&
    /^(?:localhost|127\.0\.0\.1|\[::1\])(?::\d+)?$/i.test(authority);
  if (
    (url.protocol !== "https:" && !(url.protocol === "http:" && allowLocalHttp)) ||
    !url.hostname ||
    url.username ||
    url.password ||
    url.port === "0" ||
    url.hash
  ) {
    throw new Error(endpointError);
  }
  return url;
};

export const isValidVcsBaseUrl = (value?: string | null): boolean => {
  try {
    if (value?.trim()) checkedProviderUrl(value, true);
    return true;
  } catch {
    return false;
  }
};

export const validateVcsBaseUrl = async (_: unknown, value?: string) => {
  if (!isValidVcsBaseUrl(value)) throw new Error(endpointError);
};

// Where the OAuth flow starts for a provider; endpoint overrides the public host. The callback accepts the code
// only with the one-time state from startVcsConnect, so a link without it cannot connect anything.
export const getConnectUrl = (
  vcsType: VcsType,
  clientId: string,
  callbackUrl: string,
  endpoint?: string | null,
  state?: string
) => {
  const withState = (url: string) => (state ? `${url}&state=${encodeURIComponent(state)}` : url);
  const configuredEndpoint = endpoint?.trim() ? checkedProviderUrl(endpoint, true).href.replace(/\/+$/, "") : undefined;
  const client = encodeURIComponent(clientId);
  let connectUrl: string;
  switch (vcsType) {
    case VcsType.GITLAB:
      connectUrl = withState(
        `${configuredEndpoint || "https://gitlab.com"}/oauth/authorize?client_id=${client}&response_type=code&scope=api&redirect_uri=${encodeURIComponent(callbackUrl)}`
      );
      break;
    case VcsType.BITBUCKET:
      connectUrl = withState(
        `${configuredEndpoint || "https://bitbucket.org"}/site/oauth2/authorize?client_id=${client}&response_type=code&scope=repository`
      );
      break;
    case VcsType.AZURE_DEVOPS:
      connectUrl = withState(
        `${configuredEndpoint || "https://app.vssps.visualstudio.com"}/oauth2/authorize?client_id=${client}&redirect_uri=${encodeURIComponent(callbackUrl)}&response_type=Assertion&scope=vso.code+vso.code_status`
      );
      break;
    default:
      connectUrl = withState(
        `${configuredEndpoint || "https://github.com"}/login/oauth/authorize?client_id=${client}&allow_signup=false&scope=repo`
      );
      break;
  }
  return checkedProviderUrl(connectUrl, false).href;
};

// Gets a one-time OAuth state for the connection, then returns the provider URL that carries it.
export const startVcsConnect = async (
  vcsId: string,
  vcsType: VcsType,
  clientId: string,
  callbackUrl: string,
  endpoint?: string | null
) => {
  // A connection saved before validation was added must not start a new flow.
  if (endpoint?.trim()) checkedProviderUrl(endpoint, true);
  const response = await axiosInstance.post(apiUrl(`/vcs/v1/${vcsId}/oauth-state`));
  const state = response.data?.state;
  // Without a state the provider's callback would be refused, so stop here instead.
  if (typeof state !== "string" || !state) {
    throw new Error("Terrakube did not return a connection state");
  }
  return getConnectUrl(vcsType, clientId, callbackUrl, endpoint, state);
};

// Only OAuth connections of providers with a code exchange; GitHub Apps, Azure managed identities and public
// connections never go through the OAuth flow. Matches VcsOAuthStateService.usesOAuth in the API.
const OAUTH_VCS_TYPES: VcsType[] = [VcsType.GITHUB, VcsType.GITLAB, VcsType.BITBUCKET, VcsType.AZURE_DEVOPS];

export const usesOAuthFlow = (vcsType: VcsType, connectionType: VcsConnectionType | null | undefined) =>
  (connectionType == null || connectionType === VcsConnectionType.OAUTH) && OAUTH_VCS_TYPES.includes(vcsType);

// A GitLab connection outside the OAuth flow holds an access token that the user enters and renews.
export const usesAccessToken = (vcsType: VcsType, connectionType: VcsConnectionType) =>
  connectionType === VcsConnectionType.STANDALONE && vcsType === VcsType.GITLAB;

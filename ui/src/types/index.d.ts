declare global {
  interface Window {
    _env_: {
      REACT_APP_AUTHORITY: string;
      REACT_APP_CLIENT_ID: string;
      REACT_APP_REDIRECT_URI: string;
      REACT_APP_BASE_PATH?: string;
      REACT_APP_SCOPE: string;
      REACT_APP_TERRAKUBE_API_URL: string;
      REACT_APP_VCS_ALLOW_HTTP_LOOPBACK?: string;
      REACT_APP_TERRAKUBE_SEND_COOKIES?: string;
      REACT_APP_ENABLE_GRAVATAR?: string;
      REACT_APP_TERRAKUBE_VERSION: string;
      REACT_APP_REGISTRY_URI: string;
      // Set only for single-domain deployments; the UI then calls canonical /api/... backend paths.
      REACT_APP_TERRAKUBE_PUBLIC_URL?: string;
    };
  }
}

export {};

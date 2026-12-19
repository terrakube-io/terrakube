import { useEffect, useState } from "react";
import { apiUrl } from "@/config/apiUrls";
import axiosInstance, { getErrorMessage } from "@/config/axiosConfig";

export type VcsCallbackUrl = {
  getCallbackUrl: (callbackId: string) => string;
  loading: boolean;
  error?: string;
};

export function useVcsCallbackUrl(): VcsCallbackUrl {
  const [oauthBaseUrl, setOauthBaseUrl] = useState<string>();
  const [error, setError] = useState<string>();

  useEffect(() => {
    let active = true;
    axiosInstance
      .get<{ oauthBaseUrl: string }>(apiUrl("/vcs/v1/config"))
      .then(({ data }) => {
        if (!data.oauthBaseUrl) throw new Error("Terrakube did not return an OAuth callback URL");
        if (active) setOauthBaseUrl(data.oauthBaseUrl);
      })
      .catch((error) => {
        if (active) setError(`Could not load the VCS callback URL: ${getErrorMessage(error)}`);
      });
    return () => {
      active = false;
    };
  }, []);

  return {
    getCallbackUrl: (callbackId: string) => (oauthBaseUrl ? `${oauthBaseUrl}/callback/v1/vcs/${callbackId}` : ""),
    loading: oauthBaseUrl === undefined && error === undefined,
    error,
  };
}

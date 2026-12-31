import { Alert, Form, Input, Spin, Typography, message } from "antd";
import { useEffect, useState } from "react";
import { useParams } from "react-router-dom";
import axiosInstance, { getErrorMessage } from "../../config/axiosConfig";
import { VcsConnectionType, VcsType, VcsTypeExtended } from "../types";
import type { VcsCallbackUrl } from "./useVcsCallbackUrl";
import "./Settings.css";
import "./components/ResourceCard.css";
import { SettingsPageHeader } from "@/components/settings/SettingsPageHeader";
import { SettingsForm } from "@/components/settings/SettingsForm";
import { IdField } from "@/components/settings/IdField";
import {
  getClientIdName,
  getDocsUrl,
  getSecretIdName,
  getVcsTypeExtended,
  isValidVcsBaseUrl,
  needsVcsReturnUrlRepair,
  usesAccessToken,
  usesFixedUrls,
  usesOAuthFlow,
  validatePrivateKeyFormat,
  validateVcsBaseUrl,
  vcsLabel,
  vcsReturnUrl,
} from "./vcsProviders";

type Props = {
  vcsId: string;
  setMode: (mode: "list" | "new" | "edit") => void;
  loadVCS: () => void;
  callbackUrl: VcsCallbackUrl;
};

type EditVcsForm = {
  name: string;
  endpoint: string;
  apiUrl: string;
  clientId: string;
  clientSecret: string;
  privateKey: string;
  accessToken: string;
};

export const EditVCS = ({ vcsId, setMode, loadVCS, callbackUrl }: Props) => {
  const { getCallbackUrl, loading: callbackLoading, error: callbackError } = callbackUrl;
  const { orgid } = useParams();
  const [loading, setLoading] = useState(true);
  const [saving, setSaving] = useState(false);
  const [vcsTypeExtended, setVcsTypeExtended] = useState<VcsTypeExtended>(VcsTypeExtended.GITHUB);
  const [vcsType, setVcsType] = useState<VcsType>(VcsType.GITHUB);
  const [connectionType, setConnectionType] = useState<VcsConnectionType>(VcsConnectionType.OAUTH);
  const [callbackId, setCallbackId] = useState(vcsId);
  const [repairUrls, setRepairUrls] = useState(false);
  const [repairReturnUrl, setRepairReturnUrl] = useState(false);
  const [form] = Form.useForm<EditVcsForm>();

  useEffect(() => {
    setLoading(true);
    axiosInstance
      .get(`organization/${orgid}/vcs/${vcsId}`)
      .then((response) => {
        const attrs = response.data.data.attributes;
        const type = usesOAuthFlow(attrs.vcsType, attrs.connectionType)
          ? VcsConnectionType.OAUTH
          : attrs.connectionType;
        setVcsTypeExtended(getVcsTypeExtended(attrs.vcsType, type, attrs.endpoint));
        setConnectionType(type);
        setVcsType(attrs.vcsType);
        setCallbackId(attrs.callback ?? vcsId);
        setRepairUrls(!isValidVcsBaseUrl(attrs.endpoint) || !isValidVcsBaseUrl(attrs.apiUrl));
        setRepairReturnUrl(needsVcsReturnUrlRepair(attrs.redirectUrl));
        form.setFieldsValue({
          name: attrs.name,
          endpoint: attrs.endpoint ?? "",
          apiUrl: attrs.apiUrl ?? "",
          clientId: attrs.clientId,
          clientSecret: "",
          privateKey: "",
          accessToken: "",
        });
      })
      .catch((err) => {
        message.error(`Could not load the VCS provider: ${getErrorMessage(err)}`);
      })
      .finally(() => setLoading(false));
  }, [vcsId]);

  const providerDefaults = usesFixedUrls(vcsTypeExtended);
  const fixedUrls = providerDefaults && !repairUrls;
  const accessToken = usesAccessToken(vcsType, connectionType);

  const onFinish = async (values: EditVcsForm) => {
    const attributes: Record<string, unknown> = {
      name: values.name,
      endpoint: fixedUrls ? undefined : values.endpoint?.trim() || null,
      apiUrl: fixedUrls ? undefined : values.apiUrl?.trim() || null,
      clientId: accessToken ? undefined : values.clientId,
    };
    if (repairReturnUrl && orgid) {
      attributes.redirectUrl = vcsReturnUrl(orgid);
    }
    if (accessToken && values.accessToken) {
      attributes.accessToken = values.accessToken;
    }
    if (connectionType === VcsConnectionType.OAUTH && values.clientSecret) {
      attributes.clientSecret = values.clientSecret;
    }
    if (connectionType === VcsConnectionType.STANDALONE && values.privateKey) {
      attributes.privateKey = values.privateKey;
    }

    setSaving(true);
    try {
      await axiosInstance.patch(
        `organization/${orgid}/vcs/${vcsId}`,
        { data: { type: "vcs", id: vcsId, attributes } },
        { headers: { "Content-Type": "application/vnd.api+json" } }
      );
      message.success("VCS provider updated");
      loadVCS();
      setMode("list");
    } catch (err: unknown) {
      message.error(`Could not update the VCS provider: ${getErrorMessage(err)}`);
    } finally {
      setSaving(false);
    }
  };

  const secretHidden =
    connectionType !== VcsConnectionType.OAUTH ||
    vcsTypeExtended === VcsTypeExtended.AZURE_DEVOPS ||
    vcsTypeExtended === VcsTypeExtended.AZURE_DEVOPS_SERVER;
  const label = vcsLabel(vcsTypeExtended);

  return (
    <Spin spinning={loading}>
      <SettingsPageHeader
        docUrl={getDocsUrl(vcsTypeExtended)}
        title="Edit VCS provider"
        description={`Update the ${label} credentials Terrakube uses to read your repositories.`}
        divider={false}
      />
      <SettingsForm form={form} onFinish={onFinish} saveLabel="Update VCS provider" saving={saving}>
        <IdField id="vcs-id" value={vcsId} copiedMessage="VCS provider ID copied" />
        {repairReturnUrl && (
          <Alert type="warning" title="Saving will reset the invalid return URL to this organization's VCS settings." />
        )}
        {usesOAuthFlow(vcsType, connectionType) &&
          (callbackError ? (
            <Alert type="error" title={callbackError} />
          ) : callbackLoading ? (
            <Typography.Text type="secondary">Loading callback URL...</Typography.Text>
          ) : (
            <IdField id="vcs-callback-url" label="Callback URL" value={getCallbackUrl(callbackId)} />
          ))}
        <Form.Item name="name" label="Name" rules={[{ required: true, message: "Name is required" }]}>
          <Input />
        </Form.Item>
        <Form.Item
          name="clientId"
          label={getClientIdName(vcsTypeExtended, connectionType)}
          hidden={accessToken}
          rules={[
            { required: !accessToken, message: `${getClientIdName(vcsTypeExtended, connectionType)} is required` },
          ]}
        >
          <Input className="resource-mono" />
        </Form.Item>
        <Form.Item
          name="endpoint"
          label="HTTPS URL"
          hidden={fixedUrls}
          rules={[
            { required: !providerDefaults, whitespace: true, message: "HTTPS URL is required" },
            { validator: validateVcsBaseUrl },
          ]}
        >
          <Input className="resource-mono" />
        </Form.Item>
        <Form.Item
          name="apiUrl"
          label="API URL"
          hidden={fixedUrls}
          rules={[
            { required: !providerDefaults, whitespace: true, message: "API URL is required" },
            { validator: validateVcsBaseUrl },
          ]}
        >
          <Input className="resource-mono" />
        </Form.Item>
        <Form.Item
          name="clientSecret"
          label={getSecretIdName(vcsTypeExtended, connectionType)}
          hidden={secretHidden}
          extra={
            fixedUrls
              ? "Leave blank to keep the current secret."
              : "Changing the HTTPS URL clears the secret. Save that URL first, then enter a new secret. Otherwise, leave blank to keep it. Reconnect after changing either URL."
          }
        >
          <Input.Password className="resource-mono" autoComplete="new-password" />
        </Form.Item>
        <Form.Item
          name="accessToken"
          label="Access token"
          hidden={!accessToken}
          extra="Leave blank to keep the current token."
        >
          <Input.Password className="resource-mono" autoComplete="new-password" />
        </Form.Item>
        <Form.Item
          name="privateKey"
          label={getSecretIdName(vcsTypeExtended, connectionType)}
          hidden={connectionType === VcsConnectionType.OAUTH || accessToken}
          extra="Leave blank to keep the current private key."
          rules={[{ validator: validatePrivateKeyFormat }]}
        >
          <Input.TextArea className="resource-mono" placeholder="-----BEGIN PRIVATE KEY-----" rows={8} />
        </Form.Item>
      </SettingsForm>
    </Spin>
  );
};

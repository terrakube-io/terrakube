import { CloseOutlined, InboxOutlined } from "@ant-design/icons";
import { Alert, Button, Drawer, Flex, Form, Input, Progress, Tag, Typography, Upload } from "antd";
import { useEffect, useMemo, useState } from "react";
import { useOrgPermissions } from "@/modules/permissions/useOrgPermissions";
import { findVersion, updateVersionProtocols, uploadReleaseFile } from "../providerService";
import { planReleaseUpload, releaseFileName } from "../releaseFiles";
import { ReleaseUploadResult } from "../types";
import { formatBytes, uploadRefusal } from "../uploadErrors";
import "../HostedProvider.css";

type FileStatus =
  | { state: "uploading"; percent: number }
  | { state: "done"; result: ReleaseUploadResult }
  | { state: "refused"; detail: string }
  | { state: "skipped" };

type Props = {
  open: boolean;
  orgId: string;
  organizationName: string;
  providerId: string;
  providerName: string;
  // Set for "Add platform": the files are added to this version.
  version?: { versionNumber: string; verified?: boolean };
  onClose: () => void;
  // Called after an upload in which at least one file was accepted.
  onPublished: () => void;
};

const RESULT_LABELS: Record<ReleaseUploadResult["result"], string> = {
  stored: "Stored",
  verified: "Verified",
  published: "Published",
  unchanged: "Unchanged",
};

const PROTOCOLS = /^\d+\.\d+(\s*,\s*\d+\.\d+)*$/;

export default function PublishVersionDrawer({
  open,
  orgId,
  organizationName,
  providerId,
  providerName,
  version,
  onClose,
  onPublished,
}: Props) {
  const { permissions } = useOrgPermissions();
  const [files, setFiles] = useState<File[]>([]);
  const [statuses, setStatuses] = useState<Record<string, FileStatus>>({});
  const [uploading, setUploading] = useState(false);
  const [protocols, setProtocols] = useState("5.0");
  const [protocolsError, setProtocolsError] = useState<string>();

  useEffect(() => {
    if (open) {
      setFiles([]);
      setStatuses({});
      setProtocols("5.0");
      setProtocolsError(undefined);
    }
  }, [open]);

  const plan = useMemo(
    () =>
      planReleaseUpload(files, {
        providerName,
        version: version?.versionNumber,
        verified: version?.verified,
      }),
    [files, providerName, version]
  );
  // FR-003: without a manifest the version's protocol versions are asked for here (adding platforms keeps them).
  const askProtocols = !version && plan.files.length > 0 && !plan.hasManifest;
  const protocolsValid = !askProtocols || PROTOCOLS.test(protocols.trim());
  const started = Object.keys(statuses).length > 0;
  // Every chosen file went through: uploading them again changes nothing. Choosing files clears the results.
  const finished = started && !uploading && plan.files.every((file) => statuses[file.name]?.state === "done");

  const setStatus = (name: string, status: FileStatus) => setStatuses((current) => ({ ...current, [name]: status }));

  const upload = async () => {
    if (!plan.version) return;
    const releaseVersion = plan.version;
    setUploading(true);
    setStatuses({});
    setProtocolsError(undefined);
    let accepted = 0;
    let refused = false;
    for (const [index, file] of plan.files.entries()) {
      setStatus(file.name, { state: "uploading", percent: 0 });
      try {
        const result = await uploadReleaseFile(organizationName, providerName, releaseVersion, file, (percent) =>
          setStatus(file.name, { state: "uploading", percent })
        );
        setStatus(file.name, { state: "done", result });
        accepted++;
      } catch (error) {
        setStatus(file.name, { state: "refused", detail: uploadRefusal(error) });
        // The server expects the files in order, so nothing after a refused file can succeed.
        plan.files.slice(index + 1).forEach((rest) => setStatus(rest.name, { state: "skipped" }));
        refused = true;
        break;
      }
    }
    if (!refused && askProtocols) {
      const wanted = protocols
        .split(",")
        .map((p) => p.trim())
        .join(",");
      try {
        const target = await findVersion(orgId, providerId, releaseVersion);
        if (target && target.protocols !== wanted) {
          await updateVersionProtocols(orgId, providerId, target.id, wanted);
        }
      } catch (error) {
        setProtocolsError(`The files were uploaded, but the protocol versions were not set: ${uploadRefusal(error)}`);
      }
    }
    setUploading(false);
    if (accepted > 0) onPublished();
  };

  const renderStatus = (status?: FileStatus) => {
    if (!status) return <Typography.Text type="secondary">Waiting</Typography.Text>;
    switch (status.state) {
      case "uploading":
        return <Progress percent={status.percent} size="small" className="hosted-upload-progress" />;
      case "done":
        return (
          <Tag color={status.result.result === "unchanged" ? "default" : "green"}>
            {RESULT_LABELS[status.result.result]}
          </Tag>
        );
      case "refused":
        return <Tag color="red">Refused</Tag>;
      case "skipped":
        return <Typography.Text type="secondary">Not uploaded</Typography.Text>;
    }
  };

  const fileCount = `${plan.files.length} file${plan.files.length === 1 ? "" : "s"}`;
  const title = version ? `Add platform to version ${version.versionNumber}` : "Publish version";

  return (
    <Drawer
      title={title}
      open={open && permissions.manageProvider}
      onClose={onClose}
      size="large"
      maskClosable={!uploading}
      footer={
        <Flex gap="small">
          <Button
            type="primary"
            loading={uploading}
            disabled={plan.files.length === 0 || plan.errors.length > 0 || !protocolsValid || finished}
            onClick={upload}
          >
            Upload {fileCount}
          </Button>
          <Button onClick={onClose} disabled={uploading}>
            {started && !uploading ? "Close" : "Cancel"}
          </Button>
        </Flex>
      }
    >
      <Typography.Paragraph type="secondary">
        {version
          ? `Choose the packages of the new platforms. Each must be listed in the checksums file of version ${version.versionNumber}.`
          : "Choose the release files as your release tooling wrote them: the checksums file, its signature, the manifest (optional), and one package per platform."}{" "}
        They are uploaded one by one in that order, and each one is checked before the next.
      </Typography.Paragraph>
      <Upload.Dragger
        multiple
        // antd sizes the drop zone at 100% of the drawer body, which pushes the file list out of view.
        style={{ height: "auto" }}
        showUploadList={false}
        disabled={uploading}
        beforeUpload={(file) => {
          setStatuses({});
          setFiles((current) => [...current.filter((f) => f.name !== file.name), file]);
          return Upload.LIST_IGNORE;
        }}
      >
        <p className="ant-upload-drag-icon">
          <InboxOutlined />
        </p>
        <p className="ant-upload-text">Click or drag release files here</p>
        <p className="ant-upload-hint">
          For example <code>{releaseFileName(providerName, version?.versionNumber ?? "1.0.0", "linux_amd64.zip")}</code>
        </p>
      </Upload.Dragger>

      {plan.errors.length > 0 && (
        <Alert
          className="hosted-upload-alert"
          type="error"
          showIcon
          title="These files cannot be uploaded together"
          description={
            <ul className="hosted-upload-errors">
              {plan.errors.map((error) => (
                <li key={error}>{error}</li>
              ))}
            </ul>
          }
        />
      )}

      {askProtocols && (
        <Form layout="vertical" className="hosted-upload-protocols">
          <Form.Item
            label="Protocol versions"
            htmlFor="release-protocols"
            validateStatus={protocolsValid ? undefined : "error"}
            help={
              protocolsValid
                ? "No manifest file was chosen. The plugin protocol versions the provider supports, separated by commas."
                : "Use versions such as 5.0 or 6.0, separated by commas."
            }
          >
            <Input
              id="release-protocols"
              value={protocols}
              disabled={uploading}
              onChange={(e) => setProtocols(e.target.value)}
            />
          </Form.Item>
        </Form>
      )}

      {plan.files.length > 0 && (
        <ol className="hosted-upload-files" aria-label="Files to upload">
          {plan.files.map((file) => {
            const status = statuses[file.name];
            return (
              <li key={file.name} data-testid="release-file" className="hosted-upload-file">
                <Flex justify="space-between" align="center" gap="small">
                  <span className="hosted-upload-name">
                    <code>{file.name}</code>
                    <Typography.Text type="secondary"> {formatBytes(file.size)}</Typography.Text>
                  </span>
                  <Flex align="center" gap="small">
                    {renderStatus(status)}
                    {!started && (
                      <Button
                        type="text"
                        size="small"
                        icon={<CloseOutlined />}
                        aria-label={`Remove ${file.name}`}
                        onClick={() => setFiles((current) => current.filter((f) => f !== file))}
                      />
                    )}
                  </Flex>
                </Flex>
                {status?.state === "refused" && (
                  <Typography.Text type="danger" className="hosted-upload-detail">
                    {status.detail}
                  </Typography.Text>
                )}
                {status?.state === "done" &&
                  status.result.warnings.map((warning) => (
                    <Typography.Text key={warning} type="warning" className="hosted-upload-detail">
                      {warning}
                    </Typography.Text>
                  ))}
              </li>
            );
          })}
        </ol>
      )}

      {protocolsError && <Alert className="hosted-upload-alert" type="warning" showIcon title={protocolsError} />}
    </Drawer>
  );
}

import { CloseOutlined, InboxOutlined } from "@ant-design/icons";
import { Alert, Button, Drawer, Flex, Form, Input, Progress, Tag, Typography, Upload } from "antd";
import { useEffect, useLayoutEffect, useMemo, useRef, useState } from "react";
import { useOrgPermissions } from "@/modules/permissions/useOrgPermissions";
import { previewVersion } from "@/modules/utils/previewVersion";
import { planReleaseUpload, releaseFileName } from "../releaseFiles";
import { FileStatus, uploadRelease } from "../releaseUpload";
import { ReleaseUploadResult } from "../types";
import { formatBytes } from "../uploadErrors";
import ProviderPreview, { type PreviewFields } from "./ProviderPreview";
import "../HostedProvider.css";

type Props = {
  open: boolean;
  orgId: string;
  organizationName: string;
  providerId: string;
  providerName: string;
  // Set for "Add platform": the files are added to this version.
  version?: { versionNumber: string; verified?: boolean };
  onClose: () => void;
  // A stopped request may also have committed before the client saw its response.
  onPublished: () => void;
};

const RESULT_LABELS: Record<ReleaseUploadResult["result"], string> = {
  stored: "Stored",
  verified: "Verified",
  published: "Published",
  unchanged: "Unchanged",
};

const PROTOCOLS = /^\d+\.\d+(,\d+\.\d+)*$/;

function retryCountdown(retryAt: number) {
  return { retryAt, seconds: Math.max(0, Math.ceil((retryAt - Date.now()) / 1000)) };
}

export default function PublishVersionDrawer(props: Props) {
  const { permissions } = useOrgPermissions();
  // The selection, requests and accepted files belong to exactly one destination.
  const { orgId, organizationName, providerId, providerName, version } = props;
  const target = JSON.stringify([
    orgId,
    organizationName,
    providerId,
    providerName,
    version?.versionNumber,
    version?.verified,
  ]);
  // A stopped upload may settle after the drawer closes. Discard its refresh if the
  // provider changes, permission is lost, the parent unmounts or a new session opens.
  const stopped = useRef<AbortSignal | null>(null);
  useLayoutEffect(
    () => () => {
      stopped.current = null;
    },
    [orgId, organizationName, providerId, providerName, permissions.manageProvider]
  );
  useLayoutEffect(() => {
    if (props.open) stopped.current = null;
  }, [props.open, target]);
  if (!props.open || !permissions.manageProvider) return null;
  return <PublishSession key={target} {...props} stopped={stopped} />;
}

function PublishSession({
  orgId,
  organizationName,
  providerId,
  providerName,
  version,
  onClose,
  onPublished,
  stopped,
}: Props & { stopped: React.RefObject<AbortSignal | null> }) {
  const [files, setFiles] = useState<File[]>([]);
  const [preview, setPreview] = useState<PreviewFields>();
  const [statuses, setStatuses] = useState<Record<string, FileStatus>>({});
  const [uploading, setUploading] = useState(false);
  const [protocols, setProtocols] = useState("5.0");
  const [protocolsError, setProtocolsError] = useState("");
  const [serial, setSerial] = useState(false);
  const [countdown, setCountdown] = useState({ retryAt: 0, seconds: 0 });
  const waitSeconds = countdown.seconds;
  const activeUpload = useRef<AbortController | null>(null);

  useLayoutEffect(() => () => activeUpload.current?.abort(), []);
  useEffect(() => {
    const { retryAt, seconds } = countdown;
    if (!seconds) return;
    // Background tabs can miss several ticks. Wake at the next second boundary or on resume.
    const tick = () => setCountdown(retryCountdown(retryAt));
    const next = retryAt - (seconds - 1) * 1000;
    const timer = setTimeout(tick, Math.max(0, Math.min(1000, next - Date.now())));
    document.addEventListener("visibilitychange", tick);
    return () => {
      clearTimeout(timer);
      document.removeEventListener("visibilitychange", tick);
    };
  }, [countdown]);

  const plan = useMemo(
    () =>
      planReleaseUpload(files, {
        providerName,
        version: version?.versionNumber,
        verified: version?.verified,
      }),
    [files, providerName, version]
  );
  // A preview constrains the upload. Its version still comes from the actual release files.
  const expected = preview && previewVersion(preview.base, preview.label, preview.commit);
  const incomplete = !!preview && !expected;
  const mismatch = !!expected && !!plan.version && plan.version !== expected;
  // Without a manifest the version's protocol versions are asked for here (adding platforms keeps them).
  const askProtocols = !version && !mismatch && plan.files.length > 0 && !plan.hasManifest;
  const wantedProtocols = protocols
    .split(",")
    .map((value) => value.trim())
    .join(",");
  const protocolsValid = !askProtocols || (wantedProtocols.length <= 64 && PROTOCOLS.test(wantedProtocols));
  const started = plan.files.some((file) => statuses[file.name]);
  const pending = plan.files.filter((file) => statuses[file.name]?.state !== "done");
  const accepted = plan.files.length - pending.length;
  const failed = pending.filter((file) => statuses[file.name]?.state === "refused").length;
  const retry = !uploading && (failed > 0 || !!protocolsError);
  const finished = pending.length === 0 && !protocolsError;
  const published = plan.files.some((file) => file.name.endsWith(".zip") && statuses[file.name]?.state === "done");
  const blocked = incomplete || mismatch || !!waitSeconds || finished || plan.errors.length > 0 || !protocolsValid;

  const upload = async () => {
    if (!plan.version || activeUpload.current || blocked) return;
    const controller = new AbortController();
    activeUpload.current = controller;
    setUploading(true);
    setStatuses(Object.fromEntries(Object.entries(statuses).filter(([, status]) => status.state === "done")));
    setProtocolsError("");
    try {
      const result = await uploadRelease({
        orgId,
        organizationName,
        providerId,
        providerName,
        version: plan.version,
        files: pending,
        protocols: askProtocols && !published ? wantedProtocols : undefined,
        serial,
        signal: controller.signal,
        setStatus: (name, status) => setStatuses((current) => ({ ...current, [name]: status })),
      });
      if (controller.signal.aborted) {
        if (stopped.current === controller.signal) {
          stopped.current = null;
          if (result.writeStarted) onPublished();
        }
        return;
      }
      setProtocolsError(result.protocolsError);
      setSerial(result.serial);
      setCountdown(retryCountdown(result.retryAt));
      if (result.accepted) onPublished();
    } finally {
      activeUpload.current = null;
      if (!controller.signal.aborted) setUploading(false);
    }
  };

  const close = () => {
    if (activeUpload.current) {
      stopped.current = activeUpload.current.signal;
      activeUpload.current.abort();
    }
    onClose();
  };

  const renderStatus = (file: File, status?: FileStatus) => {
    if (!status) return <Typography.Text type="secondary">{retry ? "Not uploaded" : "Waiting"}</Typography.Text>;
    switch (status.state) {
      case "uploading":
        return status.percent >= 100 ? (
          <Typography.Text type="secondary">Checking</Typography.Text>
        ) : (
          <Progress
            aria-label={`Uploading ${file.name}`}
            percent={status.percent}
            size="small"
            className="hosted-upload-progress"
          />
        );
      case "done":
        return (
          <Tag color={status.result.result === "unchanged" ? "default" : "green"}>
            {RESULT_LABELS[status.result.result]}
          </Tag>
        );
      case "refused":
        return <Tag color="red">Refused</Tag>;
    }
  };

  const actionLabel = () => {
    if (uploading) return "Uploading";
    if (waitSeconds) return `Retry in ${waitSeconds}s`;
    const count = plan.errors.length ? files.length : pending.length;
    if (count) return `${retry ? "Retry" : "Upload"} ${count} file${count === 1 ? "" : "s"}`;
    if (retry) return "Retry protocols";
    return started ? "Files uploaded" : "Upload files";
  };
  const title = version ? `Add platform to version ${version.versionNumber}` : "Publish version";

  return (
    <Drawer
      title={title}
      open
      onClose={close}
      size="large"
      mask={{ closable: !uploading }}
      keyboard={!uploading}
      closable={!uploading}
      className="hosted-upload-drawer"
      footer={
        <Flex gap="small" align="center" wrap>
          <Button type="primary" loading={uploading} disabled={!plan.version || blocked} onClick={upload}>
            {actionLabel()}
          </Button>
          <Button onClick={close}>{uploading ? "Stop and close" : started ? "Close" : "Cancel"}</Button>
          <Typography.Text type="secondary" role="status">
            {started &&
              `${accepted} of ${plan.files.length} file${plan.files.length === 1 ? "" : "s"} accepted${failed ? `, ${failed} failed` : ""}`}
          </Typography.Text>
        </Flex>
      }
    >
      {!files.length && (
        <Typography.Paragraph type="secondary">
          {version
            ? `Choose packages listed in the checksums file for version ${version.versionNumber}.`
            : "Choose the checksums file, its signature, the optional manifest and one ZIP per platform. Packages upload two at a time after verification."}
        </Typography.Paragraph>
      )}
      {!version && !files.length && (
        <>
          <Button
            className="hosted-preview-toggle"
            type="link"
            size="small"
            aria-expanded={!!preview}
            onClick={() => setPreview(preview ? undefined : { base: "", label: "", commit: "" })}
          >
            {preview ? "Cancel preview" : "Prepare a preview"}
          </Button>
          {preview && (
            <ProviderPreview providerName={providerName} fields={preview} version={expected} onChange={setPreview} />
          )}
        </>
      )}
      {expected && files.length > 0 && (
        <Typography.Paragraph>
          Preview <code>{expected}</code>
        </Typography.Paragraph>
      )}
      <Upload.Dragger
        multiple
        // antd sizes the drop zone at 100% of the drawer body, which pushes the file list out of view.
        style={{ height: "auto" }}
        showUploadList={false}
        disabled={uploading || incomplete}
        beforeUpload={(file) => {
          if (incomplete || activeUpload.current || statuses[file.name]?.state === "done") return Upload.LIST_IGNORE;
          setFiles((current) => [...current.filter((f) => f.name !== file.name), file]);
          setStatuses((current) => {
            const next = { ...current };
            delete next[file.name];
            return next;
          });
          return Upload.LIST_IGNORE;
        }}
      >
        {incomplete ? (
          <span>Complete the preview details to choose release files.</span>
        ) : files.length ? (
          <span>
            <InboxOutlined /> {failed ? "Add files or replace a failed upload" : "Add release files"}
          </span>
        ) : (
          <>
            <p className="ant-upload-drag-icon">
              <InboxOutlined />
            </p>
            <p className="ant-upload-text">Click or drag release files here</p>
            <p className="ant-upload-hint">
              For example{" "}
              <code>
                {releaseFileName(providerName, expected ?? version?.versionNumber ?? "1.0.0", "linux_amd64.zip")}
              </code>
            </p>
          </>
        )}
      </Upload.Dragger>

      {mismatch && (
        <Alert
          className="hosted-upload-alert"
          type="error"
          showIcon
          title={`These files are for version ${plan.version}.`}
          description="Remove them and select the files built and signed for this preview. Keep their original filenames."
        />
      )}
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
                ? "Without a manifest, enter the plugin protocol versions the provider supports, separated by commas."
                : "Use comma-separated versions such as 5.0,6.0 with at most 64 characters."
            }
          >
            <Input
              id="release-protocols"
              value={protocols}
              disabled={uploading || published || finished}
              onChange={(e) => setProtocols(e.target.value)}
            />
          </Form.Item>
        </Form>
      )}

      {protocolsError && <Alert className="hosted-upload-alert" type="error" showIcon title={protocolsError} />}
      {failed > 0 && !uploading && (
        <Typography.Paragraph type="secondary" className="hosted-upload-alert">
          {serial ? "Remaining packages will upload one at a time." : "Retry sends only failed and skipped files."}
        </Typography.Paragraph>
      )}
      {files.length > 0 && (
        <ol className="hosted-upload-files" aria-label="Files to upload">
          {(plan.errors.length ? files : plan.files).map((file) => {
            const status = statuses[file.name];
            return (
              <li key={file.name} data-testid="release-file" className="hosted-upload-file">
                <Flex justify="space-between" align="center" gap="small" wrap>
                  <span className="hosted-upload-name">{file.name}</span>
                  <Flex className="hosted-upload-status" align="center" gap="small">
                    <Typography.Text type="secondary">{formatBytes(file.size)}</Typography.Text>
                    {renderStatus(file, status)}
                    {!uploading && status?.state !== "done" && (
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
    </Drawer>
  );
}

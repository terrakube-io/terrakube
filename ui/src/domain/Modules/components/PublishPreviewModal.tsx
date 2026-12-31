import { CopyOutlined } from "@ant-design/icons";
import { Alert, Button, Checkbox, Form, Input, Modal, Typography } from "antd";
import type { AxiosError } from "axios";
import { useEffect, useRef, useState } from "react";
import { axiosAuxiliary } from "@/config/axiosConfig";
import { apiUrl } from "@/config/apiUrls";
import { isOrgId } from "@/config/orgId";
import type { ModuleModel, ModuleVersionAttributes } from "../../types";
import { isPreviewBaseVersion, isPreviewCommit, isPreviewLabel, previewVersion } from "@/modules/utils/previewVersion";
import { isPreviewBranch } from "../previewBranch";
import { moduleBlockLabel, REGISTRY_ADDRESS_MISSING, registryHostname } from "../registryHelpers";
import "./PublishPreviewModal.css";

type PreviewInput = { branch: string; commit: string; baseVersion: string; label: string };
type Receipt = { version: string; branch: string; commit: string; sha256: string };
type PublicationWarning = { title?: string; message: string };
type Published = Receipt & { created: boolean; rowId?: string; warning?: PublicationWarning };
type Version = ModuleVersionAttributes & { id: string };
type VersionRow = { id: string; type: string; attributes: ModuleVersionAttributes };

type Props = {
  module: ModuleModel;
  versions: Version[];
  organizationId: string;
  organizationName: string;
  onPublished: () => (version: Version) => void;
  onCopy: (text: string) => void;
  onClose: () => void;
};

// Publishing disables the focused submit button, so move focus to the result when it mounts.
function focusResult(label: HTMLSpanElement | null) {
  label?.focus();
}

// A fresh version check can remove the focused copy button while the receipt stays open.
function focusWarning(label: HTMLSpanElement | null) {
  if (document.activeElement === document.body) label?.focus();
}

function validation(check: (value: string) => boolean, message: string) {
  return {
    validator: async (_rule: unknown, value = "") => {
      if (!check(value)) throw new Error(message);
    },
  };
}

function publishError(error: unknown): string {
  switch ((error as AxiosError)?.response?.status) {
    case 400:
      return "Check the branch, commit, target version and label.";
    case 403:
      return "You need the Manage modules permission in the publishing organization.";
    case 404:
      return "This module is unavailable or you don’t have access.";
    case 409:
      return "The branch moved or the version already exists. Review the latest commit and check the version before trying again.";
    case 413:
      return "The preview exceeds the limit of 32 MiB or 4,096 files.";
    case 422:
      return "Check the repository connection and module folder. Symlinks and Git submodules are unsupported.";
    case 429:
      return "The registry is busy. Try again in five seconds.";
    case 503:
      return "Preview publishing is temporarily unavailable. Try again with the same commit.";
    default:
      return "Could not confirm publication. Check the module’s versions before trying again.";
  }
}

// Read only this version through Elide. The POST receipt does not carry an entity ID.
async function readPublishedVersion(path: string, receipt: Receipt, signal: AbortSignal) {
  const { data } = await axiosAuxiliary.get<{ data: VersionRow[] }>(
    `${path}/version?filter[module_version]=version=='${receipt.version}'`,
    { signal, timeout: 10_000, auxClass: "module-preview" }
  );
  if (!Array.isArray(data.data) || data.data.length !== 1) return;
  const [row] = data.data;
  if (row?.type !== "module_version" || typeof row.id !== "string" || !isOrgId(row.id) || !row.attributes) return;
  if (matchesReceipt(row.attributes, receipt)) return { ...row.attributes, id: row.id };
}

function matchesReceipt(row: ModuleVersionAttributes, receipt: Receipt) {
  return (
    row.gitTag == null &&
    (row.status === "active" || row.status === "deprecated" || row.status === "removed") &&
    row.version === receipt.version &&
    row.commit === receipt.commit &&
    row.previewBranch === receipt.branch &&
    row.previewSha256 === receipt.sha256
  );
}

function publicationWarning(row: ModuleVersionAttributes | null | undefined): PublicationWarning | undefined {
  if (row === null) return { message: "Reload the module to verify the saved version before using this preview." };
  if (!row) return { message: "The saved version did not match this preview. Reload the module before using it." };
  if (row.status === "removed") {
    return { title: "Preview removed", message: "This preview was removed and is no longer available." };
  }
  if (row.status === "deprecated") {
    return { title: "Preview deprecated", message: "This preview is deprecated. Check the module for a replacement." };
  }
}

export default function PublishPreviewModal({
  module,
  versions,
  organizationId,
  organizationName,
  onPublished,
  onCopy,
  onClose,
}: Props) {
  const [fields, setFields] = useState<Partial<PreviewInput>>({});
  const { branch = "", commit = "", baseVersion = "", label = "" } = fields;
  const version = previewVersion(baseVersion, label, commit);
  const tooLong = !version && isPreviewBaseVersion(baseVersion) && isPreviewLabel(label) && isPreviewCommit(commit);
  const [confirmed, setConfirmed] = useState(false);
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState<string>();
  const [published, setPublished] = useState<Published>();
  const request = useRef<AbortController | undefined>(undefined);

  useEffect(() => () => request.current?.abort(), []);

  const publish = async () => {
    if (!confirmed || !version || !isPreviewBranch(branch) || request.current || published) return;
    const input = { branch, commit, baseVersion, label };
    const controller = new AbortController();
    request.current = controller;
    const { signal } = controller;
    const path = `organization/${encodeURIComponent(organizationId)}/module/${encodeURIComponent(module.id)}`;
    setError(undefined);
    setSaving(true);
    try {
      const { data, status } = await axiosAuxiliary.post<Receipt>(apiUrl(`/module/v1/${path}/preview`), input, {
        signal,
        timeout: 60_000,
        auxClass: "module-preview",
      });
      if (signal.aborted) return;
      if (
        (status !== 200 && status !== 201) ||
        data.version !== version ||
        data.commit !== input.commit ||
        data.branch !== input.branch ||
        typeof data.sha256 !== "string" ||
        !/^[a-f0-9]{64}$/.test(data.sha256)
      ) {
        setError("Could not verify the published version. Reload the module before using this preview.");
        return;
      }

      // A failure to reload the list must never trigger a second publication.
      const acceptVersion = onPublished();
      const row = await readPublishedVersion(path, data, signal).catch(() => null);
      if (signal.aborted) return;
      if (row) acceptVersion(row);
      setPublished({ ...data, created: status === 201, rowId: row?.id, warning: publicationWarning(row) });
    } catch (error) {
      if (!signal.aborted) setError(publishError(error));
    } finally {
      if (!signal.aborted) {
        request.current = undefined;
        setSaving(false);
        setConfirmed(false);
      }
    }
  };

  if (published) {
    const host = registryHostname("");
    // A version check can complete while this receipt stays open.
    const current = versions.find((item) => item.id === published.rowId);
    const warning: PublicationWarning | undefined =
      published.warning ??
      publicationWarning(current && matchesReceipt(current, published) ? current : undefined) ??
      (!host ? { message: REGISTRY_ADDRESS_MISSING } : undefined);
    const snippet = `module "${moduleBlockLabel(module.attributes.name)}" {
  source  = "${host}/${module.attributes.registryPath}"
  version = "${published.version}"
}`;
    return (
      <Modal
        open
        width={640}
        title={
          <span ref={focusResult} tabIndex={-1}>
            {warning?.title ?? (published.created ? "Preview published" : "Preview already published")}
          </span>
        }
        onCancel={onClose}
        footer={
          <Button type="primary" onClick={onClose}>
            Done
          </Button>
        }
      >
        {warning ? (
          <Alert
            type="warning"
            showIcon
            title={
              <span ref={focusWarning} tabIndex={-1}>
                {warning.message}
              </span>
            }
          />
        ) : (
          <>
            <Typography.Paragraph>
              Use this exact version in <strong>{organizationName}</strong>. It stays pinned to the reviewed commit.
            </Typography.Paragraph>
            <pre className="registry-snippet">{snippet}</pre>
            <Button icon={<CopyOutlined aria-hidden="true" />} onClick={() => onCopy(snippet)}>
              Copy configuration
            </Button>
          </>
        )}
        <dl className="registry-preview-provenance">
          {warning && (
            <>
              <dt>Version</dt>
              <dd>
                <code className="registry-mono">{published.version}</code>
              </dd>
            </>
          )}
          <dt>Branch</dt>
          <dd>
            <code className="registry-mono">{published.branch}</code>
          </dd>
          <dt>Commit</dt>
          <dd>
            <code className="registry-mono">{published.commit}</code>
          </dd>
          <dt>SHA-256</dt>
          <dd>
            <code className="registry-mono">{published.sha256}</code>
          </dd>
        </dl>
      </Modal>
    );
  }

  return (
    <Modal
      open
      width={580}
      title="Publish preview"
      onCancel={onClose}
      onOk={publish}
      okText="Publish preview"
      confirmLoading={saving}
      okButtonProps={{ disabled: !confirmed || !version || !isPreviewBranch(branch) || saving }}
      cancelButtonProps={{ disabled: saving }}
      closable={!saving}
      mask={{ closable: !saving }}
      keyboard={!saving}
    >
      <Typography.Paragraph>
        Only <strong>{organizationName}</strong> can use this preview of <strong>{module.attributes.name}</strong>.
        Previews are never shared with other organizations.
      </Typography.Paragraph>
      <Form<PreviewInput>
        layout="vertical"
        autoComplete="off"
        disabled={saving}
        validateTrigger="onBlur"
        onValuesChange={(_, values) => {
          setFields(values);
          setConfirmed(false);
          setError(undefined);
        }}
      >
        <Form.Item
          name="branch"
          label="Branch"
          extra={
            <>
              Use the exact branch name without the <code>refs/heads/</code> prefix.
            </>
          }
          rules={[validation(isPreviewBranch, "Use a plain Git branch name of up to 128 characters.")]}
        >
          <Input.TextArea
            className="registry-mono-input"
            autoSize={{ minRows: 1, maxRows: 6 }}
            placeholder="feature/network"
            spellCheck={false}
            autoCapitalize="none"
          />
        </Form.Item>
        <Form.Item
          name="commit"
          label="Reviewed commit"
          rules={[validation(isPreviewCommit, "Enter all 40 lowercase hexadecimal characters.")]}
        >
          <Input.TextArea
            className="registry-mono-input"
            autoSize={{ minRows: 1, maxRows: 3 }}
            placeholder="Full 40-character Git commit ID"
            spellCheck={false}
            autoCapitalize="none"
          />
        </Form.Item>
        <div className="registry-preview-target">
          <Form.Item
            name="baseVersion"
            label="Target version"
            rules={[
              validation(isPreviewBaseVersion, "Use X.Y.Z with up to nine digits per part and no leading zeros."),
            ]}
          >
            <Input placeholder="1.2.0" spellCheck={false} />
          </Form.Item>

          <Form.Item
            name="label"
            label="Preview label"
            rules={[
              validation(
                isPreviewLabel,
                "Use 1–24 lowercase letters, digits or hyphens. Start with a letter and end with a letter or digit."
              ),
            ]}
          >
            <Input placeholder="pr42" spellCheck={false} autoCapitalize="none" />
          </Form.Item>
        </div>
        <div className="registry-preview-version" role="status">
          <span>Preview version</span>
          {tooLong ? (
            <Typography.Text type="danger">Shorten the label or target version to fit 64 characters.</Typography.Text>
          ) : version ? (
            <code className="registry-mono">{version}</code>
          ) : (
            <span>Enter the commit, target version and label to see the pin.</span>
          )}
        </div>
        <Checkbox
          disabled={!version || !isPreviewBranch(branch) || saving}
          checked={confirmed}
          onChange={(event) => setConfirmed(event.target.checked)}
        >
          I reviewed this commit. The preview stays pinned even if the branch changes.
        </Checkbox>
        {error && (
          <Alert
            className="registry-preview-error"
            type="error"
            showIcon
            title={
              <span ref={focusResult} tabIndex={-1}>
                {error}
              </span>
            }
          />
        )}
      </Form>
    </Modal>
  );
}

import { DeleteOutlined, InboxOutlined } from "@ant-design/icons";
import { Alert, Button, Flex, Modal, Progress, Typography, Upload, message } from "antd";
import { useEffect, useState } from "react";
import DeleteConfirmationModal from "@/components/modals/DeleteConfirmationModal/DeleteConfirmationModal";
import { deleteDocumentation, uploadDocumentation } from "../providerService";
import { DocumentationUploadResult } from "../types";
import { formatBytes, uploadRefusal } from "../uploadErrors";

type Props = {
  open: boolean;
  orgId: string;
  organizationName: string;
  providerId: string;
  providerName: string;
  version: { id: string; versionNumber: string; documentationId?: string };
  canManage: boolean;
  onClose: () => void;
  // The documentation was replaced or deleted.
  onChanged: () => void;
};

/** FR-031/FR-039: upload, replace, or delete the documentation set of one version. */
export default function UploadDocumentationModal({
  open,
  orgId,
  organizationName,
  providerId,
  providerName,
  version,
  canManage,
  onClose,
  onChanged,
}: Props) {
  const [archive, setArchive] = useState<File>();
  const [percent, setPercent] = useState<number>();
  const [result, setResult] = useState<DocumentationUploadResult>();
  const [error, setError] = useState<string>();
  const [deleteOpen, setDeleteOpen] = useState(false);
  const uploading = percent !== undefined && !result && !error;

  useEffect(() => {
    if (open) {
      setArchive(undefined);
      setPercent(undefined);
      setResult(undefined);
      setError(undefined);
    }
  }, [open]);

  const upload = async () => {
    if (!archive) return;
    setResult(undefined);
    setError(undefined);
    setPercent(0);
    try {
      setResult(await uploadDocumentation(organizationName, providerName, version.versionNumber, archive, setPercent));
      onChanged();
    } catch (err) {
      setError(uploadRefusal(err));
    }
  };

  const remove = async () => {
    if (!version.documentationId) return;
    try {
      await deleteDocumentation(orgId, providerId, version.id, version.documentationId);
      message.success(`Documentation of version ${version.versionNumber} deleted`);
      onChanged();
      onClose();
    } catch (err) {
      message.error(`Could not delete the documentation: ${uploadRefusal(err)}`);
    }
  };

  return (
    <Modal
      className="form-modal"
      title={`Upload documentation for version ${version.versionNumber}`}
      open={open}
      onCancel={onClose}
      maskClosable={!uploading}
      footer={
        <Flex gap="small" justify="space-between" wrap>
          <Flex gap="small">
            <Button type="primary" disabled={!archive || !canManage || !!result} loading={uploading} onClick={upload}>
              Upload
            </Button>
            <Button onClick={onClose} disabled={uploading}>
              {result ? "Close" : "Cancel"}
            </Button>
          </Flex>
          {canManage && version.documentationId && !result && (
            <Button danger icon={<DeleteOutlined />} disabled={uploading} onClick={() => setDeleteOpen(true)}>
              Delete documentation
            </Button>
          )}
        </Flex>
      }
    >
      <Typography.Paragraph type="secondary">
        Choose a zip archive of the provider&apos;s <code>docs</code> directory, as the documentation tooling generates
        it. It replaces the current documentation of this version; packages and signatures are not changed.
      </Typography.Paragraph>
      <Upload.Dragger
        accept=".zip,application/zip"
        maxCount={1}
        showUploadList={false}
        disabled={uploading || !canManage}
        beforeUpload={(file) => {
          setArchive(file);
          setPercent(undefined);
          setResult(undefined);
          setError(undefined);
          return Upload.LIST_IGNORE;
        }}
      >
        <p className="ant-upload-drag-icon">
          <InboxOutlined />
        </p>
        <p className="ant-upload-text">{archive ? archive.name : "Click or drag a .zip archive here"}</p>
        {archive && <p className="ant-upload-hint">{formatBytes(archive.size)}</p>}
      </Upload.Dragger>
      {percent !== undefined && !error && <Progress percent={percent} className="hosted-upload-progress" />}
      {error && <Alert className="hosted-upload-alert" type="error" showIcon title={error} />}
      {result && (
        <Alert
          className="hosted-upload-alert"
          type={result.skipped.length > 0 ? "warning" : "success"}
          showIcon
          title={`Published ${result.pageCount} page${result.pageCount === 1 ? "" : "s"} (${formatBytes(result.totalBytes)}).`}
          description={
            result.skipped.length > 0 && (
              <>
                {result.skipped.length} file{result.skipped.length === 1 ? " was" : "s were"} skipped:
                <ul className="hosted-upload-errors" aria-label="Skipped files">
                  {result.skipped.map((s) => (
                    <li key={s.file}>
                      <code>{s.file}</code>: {s.reason}
                    </li>
                  ))}
                </ul>
              </>
            )
          }
        />
      )}
      <DeleteConfirmationModal
        open={deleteOpen}
        title="Delete documentation"
        okText="Delete documentation"
        message={
          <>
            This deletes the documentation of version <strong>{version.versionNumber}</strong>. The version still
            installs as before.
          </>
        }
        onConfirm={() => {
          setDeleteOpen(false);
          remove();
        }}
        onCancel={() => setDeleteOpen(false)}
      />
    </Modal>
  );
}

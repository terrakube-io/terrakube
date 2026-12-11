import { DeleteOutlined, EditOutlined, KeyOutlined, PlusOutlined } from "@ant-design/icons";
import { Button, Form, Input, Tag, Tooltip, Typography, message } from "antd";
import { useCallback, useEffect, useState } from "react";
import { useParams } from "react-router-dom";
import { getErrorMessage, isPermissionError } from "../../config/axiosConfig";
import "./Settings.css";
import { AccessDeniedAlert } from "@/components/feedback/AccessDeniedAlert";
import { SettingsPageHeader } from "@/components/settings/SettingsPageHeader";
import { Loading } from "@/components/feedback/Loading";
import { EmptyState } from "@/components/feedback/EmptyState";
import { CrudFormModal } from "@/components/modals/CrudFormModal";
import DeleteConfirmationModal from "@/components/modals/DeleteConfirmationModal/DeleteConfirmationModal";
import { formatDateTime } from "@/modules/utils/dates";
import {
  createSigningKey,
  deleteSigningKey,
  listSigningKeys,
  updateSigningKeyDescription,
} from "../Providers/providerService";
import { ProviderSigningKeyModel } from "../Providers/types";
import ResourceCard from "./components/ResourceCard";

type Params = {
  orgid: string;
};

type Props = {
  managePermission?: boolean;
};

type AddKeyValues = { asciiArmor: string; description?: string };
type DescribeValues = { description?: string };

const isExpired = (expiresDate?: string | null) => !!expiresDate && new Date(expiresDate).getTime() < Date.now();

/** FR-012: the public keys that release signatures of custom providers are verified with. */
export const ProviderSigningKeysSettings = ({ managePermission = true }: Props) => {
  const { orgid } = useParams<Params>();
  const [keys, setKeys] = useState<ProviderSigningKeyModel[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string>();
  const [addOpen, setAddOpen] = useState(false);
  const [describing, setDescribing] = useState<ProviderSigningKeyModel | null>(null);
  const [pendingDelete, setPendingDelete] = useState<ProviderSigningKeyModel | null>(null);
  const [saving, setSaving] = useState(false);
  const [addForm] = Form.useForm<AddKeyValues>();
  const [describeForm] = Form.useForm<DescribeValues>();

  const loadKeys = useCallback(() => {
    if (!orgid) return;
    listSigningKeys(orgid)
      .then(setKeys)
      .catch((err) => {
        if (isPermissionError(err)) setError(getErrorMessage(err));
        else message.error(`Could not load the signing keys: ${getErrorMessage(err)}`);
      })
      .finally(() => setLoading(false));
  }, [orgid]);

  useEffect(() => {
    setLoading(true);
    loadKeys();
  }, [loadKeys]);

  const onAdd = (values: AddKeyValues) => {
    if (!orgid) return;
    setSaving(true);
    createSigningKey(orgid, values.asciiArmor.trim(), values.description?.trim() || undefined)
      .then((key) => {
        message.success(`Signing key ${key?.attributes?.keyId ?? ""} added`);
        setAddOpen(false);
        loadKeys();
      })
      .catch((err) => message.error(`Could not add the key: ${getErrorMessage(err)}`))
      .finally(() => setSaving(false));
  };

  const onDescribe = (values: DescribeValues) => {
    if (!orgid || !describing) return;
    setSaving(true);
    updateSigningKeyDescription(orgid, describing.id, values.description?.trim() ?? "")
      .then(() => {
        message.success(`Description of key ${describing.attributes.keyId} saved`);
        setDescribing(null);
        loadKeys();
      })
      .catch((err) => message.error(`Could not save the description: ${getErrorMessage(err)}`))
      .finally(() => setSaving(false));
  };

  const onDelete = (key: ProviderSigningKeyModel) => {
    if (!orgid) return;
    deleteSigningKey(orgid, key.id)
      .then(() => {
        message.success(`Signing key ${key.attributes.keyId} deleted`);
        loadKeys();
      })
      // 409 while versions use the key; the server's detail names them (FR-014).
      .catch((err) => message.error(`Could not delete the key: ${getErrorMessage(err)}`));
  };

  const openAdd = () => {
    addForm.resetFields();
    setAddOpen(true);
  };

  const openDescribe = (key: ProviderSigningKeyModel) => {
    describeForm.setFieldsValue({ description: key.attributes.description ?? "" });
    setDescribing(key);
  };

  const renderList = () => {
    if (loading) return <Loading loading description="Loading signing keys..." />;
    if (keys.length === 0) {
      return (
        <EmptyState
          simple
          description="No signing keys yet. Add the public key your provider releases are signed with."
        >
          {managePermission && (
            <Button icon={<PlusOutlined />} onClick={openAdd}>
              Add key
            </Button>
          )}
        </EmptyState>
      );
    }
    return (
      <>
        <Typography.Title level={4} className="resource-list-title">
          Provider signing keys ({keys.length})
        </Typography.Title>
        <div className="resource-list">
          {keys.map((key) => {
            const { keyId, fingerprint, algorithm, identity, expiresDate, description, createdBy, createdDate } =
              key.attributes;
            return (
              <ResourceCard
                key={key.id}
                icon={<KeyOutlined />}
                name={<span className="resource-mono">{keyId}</span>}
                tags={
                  <>
                    {algorithm && <Tag className="resource-mono">{algorithm}</Tag>}
                    {expiresDate && (
                      <Tag color={isExpired(expiresDate) ? "red" : undefined}>
                        {isExpired(expiresDate) ? "Expired" : "Expires"} {formatDateTime(expiresDate)}
                      </Tag>
                    )}
                  </>
                }
                actions={
                  <>
                    <Tooltip title="Edit description">
                      <Button
                        icon={<EditOutlined />}
                        disabled={!managePermission}
                        aria-label={`Edit description of key ${keyId}`}
                        onClick={() => openDescribe(key)}
                      />
                    </Tooltip>
                    <Tooltip title="Delete">
                      <Button
                        icon={<DeleteOutlined />}
                        disabled={!managePermission}
                        aria-label={`Delete key ${keyId}`}
                        onClick={() => setPendingDelete(key)}
                      />
                    </Tooltip>
                  </>
                }
              >
                {identity && <Typography.Text className="resource-card-meta">{identity}</Typography.Text>}
                {description && <Typography.Text className="resource-card-meta">{description}</Typography.Text>}
                <Typography.Text className="resource-card-meta resource-mono">{fingerprint}</Typography.Text>
                {(createdBy || createdDate) && (
                  <Typography.Text type="secondary" className="resource-card-meta">
                    Added{createdBy ? ` by ${createdBy}` : ""}
                    {createdDate ? ` on ${formatDateTime(createdDate)}` : ""}
                  </Typography.Text>
                )}
              </ResourceCard>
            );
          })}
        </div>
      </>
    );
  };

  return (
    <div className="setting">
      {error ? (
        <AccessDeniedAlert description={error} />
      ) : (
        <>
          <SettingsPageHeader
            docUrl="https://docs.terrakube.io/user-guide/private-registry"
            title="Provider signing keys"
            description="Releases of custom providers must be signed with one of these keys. Terraform and OpenTofu check the signature when they install a provider."
            divider={false}
            actions={
              <Button type="primary" onClick={openAdd} icon={<PlusOutlined />} disabled={!managePermission}>
                Add key
              </Button>
            }
          />
          {renderList()}

          <CrudFormModal<AddKeyValues>
            open={addOpen}
            title="Add a provider signing key"
            okText="Add key"
            form={addForm}
            formName="providerSigningKey"
            onCancel={() => setAddOpen(false)}
            onSubmit={onAdd}
            confirmLoading={saving}
          >
            <Form.Item label="Public key" htmlFor="provider-signing-key-armor" required>
              <Typography.Paragraph type="secondary" className="modal-field-hint">
                Paste the ASCII-armored public key, the output of{" "}
                <Typography.Text code>gpg --armor --export &lt;key id&gt;</Typography.Text>. Never paste a private key.
              </Typography.Paragraph>
              <Form.Item name="asciiArmor" noStyle rules={[{ required: true, message: "Public key is required" }]}>
                <Input.TextArea
                  id="provider-signing-key-armor"
                  className="resource-mono"
                  rows={8}
                  autoComplete="off"
                  placeholder="-----BEGIN PGP PUBLIC KEY BLOCK-----"
                />
              </Form.Item>
            </Form.Item>
            <Form.Item name="description" label="Description" rules={[{ max: 256 }]}>
              <Input />
            </Form.Item>
          </CrudFormModal>

          <CrudFormModal<DescribeValues>
            open={describing !== null}
            title={`Describe key ${describing?.attributes.keyId ?? ""}`}
            okText="Save"
            form={describeForm}
            formName="providerSigningKeyDescription"
            onCancel={() => setDescribing(null)}
            onSubmit={onDescribe}
            confirmLoading={saving}
          >
            <Form.Item name="description" label="Description" rules={[{ max: 256 }]}>
              <Input />
            </Form.Item>
          </CrudFormModal>

          <DeleteConfirmationModal
            open={pendingDelete !== null}
            title="Delete signing key"
            message={
              <>
                Key <strong>{pendingDelete?.attributes.keyId}</strong> can only be deleted when no published version was
                signed with it. New releases signed with it will be refused. This cannot be undone.
              </>
            }
            confirmValue={pendingDelete?.attributes.keyId ?? ""}
            okText="Delete key"
            onConfirm={() => {
              if (pendingDelete) onDelete(pendingDelete);
              setPendingDelete(null);
            }}
            onCancel={() => setPendingDelete(null)}
          />
        </>
      )}
    </div>
  );
};

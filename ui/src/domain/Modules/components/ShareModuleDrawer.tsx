import { CopyOutlined } from "@ant-design/icons";
import { Alert, Button, Drawer, Flex, Input, Modal, Pagination, Spin, Typography } from "antd";
import { isAxiosError } from "axios";
import { useEffect, useId, useRef, useState } from "react";
import { axiosAuxiliary } from "@/config/axiosConfig";
import { isOrgId } from "@/config/orgId";
import type { ModuleModel, ModuleVersionAttributes } from "../../types";
import {
  moduleBlockLabel,
  REGISTRY_ADDRESS_MISSING,
  registryHostname,
  renderRegistryAddress,
} from "../registryHelpers";
import "./ShareModuleDrawer.css";

type Grant = { id: string; type: "module_share"; attributes: { consumerId: string } };
type Change = { consumerId: string; revokeId?: string };

type Props = {
  organizationId: string;
  module: ModuleModel;
  versions: ModuleVersionAttributes[];
  onCopy: (text: string) => void;
  onClose: () => void;
};

const STABLE = /^(?:0|[1-9]\d*)\.(?:0|[1-9]\d*)\.(?:0|[1-9]\d*)(?:\+[0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*)?$/;

// Match the registry's stable, commit-bound tags. ModuleDetails already orders versions newest first.
function installVersion(versions: ModuleVersionAttributes[], prefix: string) {
  return versions.find(
    ({ version, status, gitTag, commit }) =>
      status === "active" &&
      version.length <= 128 &&
      STABLE.test(version) &&
      /^[0-9a-f]{40}$/.test(commit) &&
      (gitTag === prefix + version || gitTag === prefix + "v" + version)
  )?.version;
}

function validateTarget(value: string, owner: string, grants: Grant[]) {
  if (!isOrgId(value)) return "Enter a valid organization ID.";
  if (value === owner.toLowerCase()) return "Choose an organization other than the publisher.";
  if (grants.some((grant) => grant.attributes.consumerId.toLowerCase() === value)) {
    return "This organization already has access.";
  }
}

const PAGE_SIZE = 500;
const VISIBLE_GRANTS = 8;

// A failed page must not make a module look private or leave an incomplete list of grants to manage.
async function readGrants(path: string, signal: AbortSignal): Promise<Grant[]> {
  const grants = new Map<string, Grant>();
  let expected: number | undefined;
  for (let page = 1; ; page++) {
    const { data } = await axiosAuxiliary.get<{ data: Grant[]; meta: { page: { totalRecords: number } } }>(path, {
      signal,
      timeout: 15000,
      params: { "page[size]": PAGE_SIZE, "page[number]": page, "page[totals]": true, sort: "id" },
    });
    signal.throwIfAborted();
    // Deleting an earlier grant moves the next row behind the offset. Never show
    // a partial access list or allow changes until every page agrees.
    const total = data?.meta?.page?.totalRecords;
    expected ??= total;
    if (
      !Number.isSafeInteger(total) ||
      total !== expected ||
      !Array.isArray(data?.data) ||
      data.data.length !== Math.min(PAGE_SIZE, total - grants.size)
    ) {
      throw new Error("Incomplete module access list");
    }
    for (const grant of data.data) {
      if (
        grant?.type !== "module_share" ||
        typeof grant.id !== "string" ||
        !isOrgId(grant.id) ||
        grants.has(grant.id) ||
        typeof grant.attributes?.consumerId !== "string" ||
        !isOrgId(grant.attributes.consumerId)
      ) {
        throw new Error("Invalid or repeated grant");
      }
      grants.set(grant.id, grant);
    }
    if (grants.size === total) return Array.from(grants.values());
  }
}

function GrantList({ grants, onRevoke }: { grants: Grant[]; onRevoke: (change: Change) => void }) {
  const [filter, setFilter] = useState("");
  const [page, setPage] = useState(1);
  const query = filter.trim().toLowerCase();
  const matches = grants.filter(({ attributes }) => attributes.consumerId.toLowerCase().includes(query));
  const visible = matches.slice((page - 1) * VISIBLE_GRANTS, page * VISIBLE_GRANTS);
  return (
    <>
      {grants.length > VISIBLE_GRANTS && (
        <Input
          allowClear
          aria-label="Filter by organization ID"
          placeholder="Filter by organization ID"
          onChange={(event) => {
            setFilter(event.target.value);
            setPage(1);
          }}
          value={filter}
        />
      )}
      {matches.length === 0 ? (
        <p role="status">No organization IDs match this filter.</p>
      ) : (
        <ul className="module-share-list">
          {visible.map(({ id, attributes: { consumerId } }) => (
            <li key={id}>
              <code className="registry-mono">{consumerId}</code>
              <Button
                danger
                size="small"
                aria-label={`Revoke access for ${consumerId}`}
                onClick={() => onRevoke({ consumerId, revokeId: id })}
              >
                Revoke
              </Button>
            </li>
          ))}
        </ul>
      )}
      <Pagination
        simple={{ readOnly: true }}
        size="small"
        hideOnSinglePage
        showSizeChanger={false}
        pageSize={VISIBLE_GRANTS}
        total={matches.length}
        current={page}
        onChange={setPage}
        aria-label="Organizations with access"
      />
    </>
  );
}

const accessScope =
  "Read-only access includes source files for all current and future stable versions, including deprecated releases. Check these files for secrets before sharing. The grant excludes prereleases, providers, workspace state and VCS credentials.";

const revocation = "Revoking access stops new downloads. Previously downloaded copies remain available.";

export default function ShareModuleDrawer({ organizationId, module, versions, onCopy, onClose }: Props) {
  const { registryPath, tagPrefix } = module.attributes;
  const host = registryHostname("");
  const address = host ? `${host}/${registryPath}` : registryPath;
  const path = `organization/${encodeURIComponent(organizationId)}/module/${encodeURIComponent(module.id)}/share`;
  const inputId = useId();
  const panel = useRef<HTMLDivElement>(null);
  const [input, setInput] = useState("");
  const [reviewed, setReviewed] = useState(false);
  const [change, setChange] = useState<Change>();
  const [saving, setSaving] = useState(false);
  const [refresh, setRefresh] = useState(0);
  const [access, setAccess] = useState<{ grants: Grant[]; signal: AbortSignal }>();
  const [error, setError] = useState<string>();
  const [result, setResult] = useState<string>();

  useEffect(() => {
    const controller = new AbortController();
    const { signal } = controller;
    readGrants(path, signal)
      .then((grants) => {
        if (!signal.aborted) setAccess({ grants, signal });
      })
      .catch(() => {
        if (!signal.aborted) setError("Could not load access for this module.");
      });
    return () => controller.abort();
  }, [path, refresh]);

  const consumerId = input.trim().toLowerCase();
  const invalid = validateTarget(consumerId, organizationId, access?.grants ?? []);
  const version = installVersion(versions, tagPrefix ?? "");
  const parts = registryPath.split("/");
  const validPath = parts.length === 3 && parts.every((part) => /^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$/.test(part));
  const name = moduleBlockLabel(parts[1] ?? "");
  const snippet = `module "${name}" {
  source  = "${address}"
  version = "${version}"

  # Set the required inputs here.
}`;

  const save = async () => {
    if (!change || !access || access.signal.aborted || saving) return;
    const { signal } = access;
    const { revokeId, consumerId } = change;
    const config = { signal, timeout: 15000, headers: { "Content-Type": "application/vnd.api+json" } };
    setSaving(true);
    setResult(undefined);
    try {
      if (revokeId) {
        await axiosAuxiliary.delete(`${path}/${revokeId}`, config);
      } else {
        await axiosAuxiliary.post(path, { data: { type: "module_share", attributes: { consumerId } } }, config);
      }
      if (signal.aborted) return;
      setResult(revokeId ? `Revoked access for ${consumerId}.` : `Shared with ${consumerId}.`);
      setInput("");
      setReviewed(false);
      setRefresh((value) => value + 1);
    } catch (error) {
      if (signal.aborted) return;
      const status = isAxiosError(error) && error.response?.status;
      if (status === 400 && !revokeId)
        setError("Check the organization ID with the recipient and confirm the organization is enabled.");
      else if (status === 403) setError("You need the Manage modules permission to change access.");
      else if (status === 409) setError("The module or its access changed. Reload this module before sharing.");
      else setError("Could not confirm the change. Reload access before trying again.");
    } finally {
      if (!signal.aborted) {
        setSaving(false);
        setChange(undefined);
        setAccess(undefined);
      }
    }
  };

  return (
    <Drawer
      title="Share module"
      open
      size="min(100vw, 600px)"
      onClose={onClose}
      keyboard={!change}
      mask={{ closable: !change }}
    >
      <Flex
        vertical
        gap={20}
        className="module-share"
        role="group"
        aria-label="Module access"
        ref={panel}
        tabIndex={-1}
      >
        <Flex vertical gap={6}>
          <div className="registry-detail-address">{renderRegistryAddress(address)}</div>
          <Typography.Text type="secondary">{accessScope}</Typography.Text>
        </Flex>
        {result && <Alert showIcon type="success" title={result} />}
        {error ? (
          <Alert
            showIcon
            type="error"
            title={error}
            action={
              <Button
                size="small"
                onClick={() => {
                  setError(undefined);
                  setRefresh((value) => value + 1);
                }}
              >
                Reload access
              </Button>
            }
          />
        ) : !access ? (
          <Spin aria-label="Loading module access" />
        ) : (
          <>
            <form
              onSubmit={(event) => {
                event.preventDefault();
                setReviewed(true);
                if (!invalid) setChange({ consumerId });
              }}
            >
              <label htmlFor={inputId}>
                <Typography.Text strong>Organization ID</Typography.Text>
              </label>
              <div className="module-share-input">
                <Input
                  id={inputId}
                  className="registry-mono-input"
                  autoComplete="off"
                  value={input}
                  onChange={(event) => setInput(event.target.value)}
                  aria-describedby={`${inputId}-help`}
                  aria-invalid={reviewed && !!invalid}
                  status={reviewed && invalid ? "error" : undefined}
                />
                <Button type="primary" htmlType="submit">
                  Review access
                </Button>
              </div>
              <div id={`${inputId}-help`} aria-live="polite">
                <Typography.Text type={reviewed && invalid ? "danger" : "secondary"}>
                  {(reviewed && invalid) || "Ask the recipient for the ID in their organization’s Terrakube URL."}
                </Typography.Text>
              </div>
            </form>
            <section aria-label="Organizations with access">
              <Typography.Text strong>Organizations with access ({access.grants.length})</Typography.Text>
              {access.grants.length === 0 ? (
                <div>
                  <Typography.Text type="secondary">
                    This module is private to the publisher until you share it with an organization.
                  </Typography.Text>
                </div>
              ) : (
                <>
                  <GrantList grants={access.grants} onRevoke={setChange} />
                  <Typography.Text type="secondary">{revocation}</Typography.Text>
                </>
              )}
            </section>
            <section aria-label="Install in the receiving organization">
              <Typography.Text strong>Install in the receiving organization</Typography.Text>
              {host && version && validPath ? (
                <>
                  <pre className="registry-snippet">{snippet}</pre>
                  <Button icon={<CopyOutlined aria-hidden="true" />} onClick={() => onCopy(snippet)}>
                    Copy configuration
                  </Button>
                </>
              ) : (
                <div>
                  <Typography.Text type="secondary">
                    {host ? "No active stable release is available to copy." : REGISTRY_ADDRESS_MISSING}
                  </Typography.Text>
                </div>
              )}
            </section>
          </>
        )}
      </Flex>
      <Modal
        open={!!change}
        destroyOnHidden
        title={change?.revokeId ? "Revoke module access?" : "Share this module?"}
        okText={change?.revokeId ? "Revoke access" : "Share module"}
        okButtonProps={{ danger: !!change?.revokeId }}
        confirmLoading={saving}
        cancelButtonProps={{ disabled: saving }}
        closable={!saving}
        keyboard={!saving}
        mask={{ closable: !saving }}
        onCancel={() => setChange(undefined)}
        onOk={save}
        afterClose={() => {
          // Refreshing access can remove the button that opened this confirmation.
          if (document.activeElement === document.body) panel.current?.focus();
        }}
      >
        <Flex vertical gap={10} className="module-share">
          <div>
            Module
            <br />
            <div className="registry-detail-address">{renderRegistryAddress(address)}</div>
          </div>
          <div>
            Receiving organization
            <br />
            <code className="registry-mono">{change?.consumerId}</code>
          </div>
          {change?.revokeId ? (
            revocation
          ) : (
            <>
              <div>{accessScope}</div>
              <Typography.Text type="secondary">
                You can revoke access here later. Recipients keep downloaded copies.
              </Typography.Text>
            </>
          )}
        </Flex>
      </Modal>
    </Drawer>
  );
}

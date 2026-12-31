import { DeleteOutlined, StarOutlined } from "@ant-design/icons";
import { Alert, Button, Dropdown, Flex, Input, type InputRef, Modal, Typography } from "antd";
import { useId, useRef, useState } from "react";
import { useBrowserAccount } from "@/hooks/useBrowserAccount";
import { MAX_VIEW_NAME, type SavedView, type ViewScope, addView, loadViews, removeView } from "./viewStore";

type Props = {
  orgid: string;
  /** What the list shows now, as a query string. Empty when nothing is filtered or sorted away from the default. */
  currentQuery: string;
  onApply: (query: string) => void;
};

type ManagedView = { name: string; deleted?: SavedView };

const SAVE_KEY = "__save";
const MANAGE_KEY = "__manage";
const VIEW_PREFIX = "view:";

/** Named filters kept in this browser, for the lists a person opens every day. One menu holds all of it. */
export default function SavedViews({ orgid, ...props }: Props) {
  const account = useBrowserAccount();
  if (!account || !orgid) return null;
  const scope = { account, orgid };
  return <ViewMenu key={`${account}:${orgid}`} {...props} scope={scope} />;
}

function ViewMenu({ currentQuery, onApply, scope }: Omit<Props, "orgid"> & { scope: ViewScope }) {
  const [views, setViews] = useState<SavedView[]>(() => loadViews(scope));
  const [saveOpen, setSaveOpen] = useState(false);
  // Keep each action in the same row until the dialog closes so Undo stays in the keyboard tab order.
  const [managedViews, setManagedViews] = useState<ManagedView[]>([]);
  const [manageError, setManageError] = useState("");
  const labelPrefix = useId();
  const [name, setName] = useState("");
  const [saveError, setSaveError] = useState("");
  const nameRef = useRef<InputRef>(null);

  const closeSave = () => {
    setSaveOpen(false);
    setSaveError("");
  };

  const save = () => {
    const result = addView(scope, name, currentQuery);
    setViews(result.views);
    if ("error" in result) {
      setSaveError(result.error);
      return;
    }
    setName("");
    closeSave();
  };

  const closeManage = () => {
    setManagedViews([]);
    setManageError("");
  };

  const toggleDeletion = ({ name, deleted }: ManagedView) => {
    // Another tab can replace a view while this dialog is open. Undo belongs to the row
    // that deleted it, and must restore the query we removed, even if the name is reused.
    const result = deleted ? addView(scope, name, deleted.query) : removeView(scope, name);
    setViews(result.views);
    if ("error" in result) {
      setManageError(`Could not ${deleted ? "restore" : "delete"} ${name}. ${result.error}`);
      return;
    }
    setManageError("");
    setManagedViews((rows) =>
      rows.map((row) => (row.name === name ? { name, deleted: deleted ? undefined : result.changed } : row))
    );
  };

  // Plain labels only: a button nested in a menu item cannot be reached from the keyboard.
  const saveBlocked = currentQuery === "";
  // The view whose query is the list's query right now: the toolbar says which one is applied, or that it was changed.
  const activeView = views.find((view) => view.query === currentQuery);
  const items = [
    { key: "scope", type: "group" as const, label: "Saved in this browser" },
    ...views.map((view) => ({
      key: `${VIEW_PREFIX}${view.name}`,
      label: <span className="projects-saved-view-name">{view.name}</span>,
    })),
    ...(views.length === 0 ? [{ key: "none", disabled: true, label: "No saved views yet" }] : []),
    { type: "divider" as const },
    {
      key: SAVE_KEY,
      disabled: saveBlocked,
      label: "Save current view…",
      title: saveBlocked ? "Filter or sort the list first" : undefined,
    },
    {
      key: MANAGE_KEY,
      disabled: views.length === 0,
      label: "Delete a view…",
      icon: <DeleteOutlined aria-hidden="true" />,
    },
  ];

  return (
    <>
      <Dropdown
        trigger={["click"]}
        menu={{
          className: "projects-saved-view-menu",
          items,
          selectedKeys: activeView ? [`${VIEW_PREFIX}${activeView.name}`] : [],
          onClick: ({ key, domEvent }) => {
            if (key === SAVE_KEY || key === MANAGE_KEY) {
              // Enter must not also click the dialog's newly focused Close button.
              domEvent.preventDefault();
              if (key === SAVE_KEY) setSaveOpen(true);
              else setManagedViews(views.map(({ name }) => ({ name })));
            } else if (key.startsWith(VIEW_PREFIX)) {
              const view = views.find((item) => item.name === key.slice(VIEW_PREFIX.length));
              if (view) onApply(view.query);
            }
          },
        }}
      >
        <Button
          className="projects-saved-view-trigger"
          icon={<StarOutlined aria-hidden="true" />}
          title={activeView?.name}
        >
          <span className="projects-saved-view-label">
            {activeView ? `View: ${activeView.name}` : `Views${views.length > 0 ? ` (${views.length})` : ""}`}
          </span>
        </Button>
      </Dropdown>
      <Modal
        className="projects-saved-view-dialog"
        title="Save this view"
        open={saveOpen}
        onCancel={closeSave}
        onOk={save}
        okText="Save view"
        afterOpenChange={(open) => open && nameRef.current?.focus()}
        width={400}
      >
        <Flex vertical gap={8}>
          <Input
            ref={nameRef}
            aria-label="View name"
            placeholder="For example Failing runs"
            value={name}
            maxLength={MAX_VIEW_NAME}
            onChange={(event) => {
              setName(event.target.value);
              setSaveError("");
            }}
            onPressEnter={save}
            status={saveError ? "error" : undefined}
          />
          {saveError && (
            <Typography.Text type="danger" role="alert">
              {saveError}
            </Typography.Text>
          )}
          <Typography.Text type="secondary">Saved views stay in this browser for your account.</Typography.Text>
        </Flex>
      </Modal>
      <Modal
        className="projects-saved-view-dialog"
        title="Delete a saved view"
        open={managedViews.length > 0}
        onCancel={closeManage}
        footer={<Button onClick={closeManage}>Close</Button>}
        width={400}
      >
        <Flex vertical gap={8}>
          {managedViews.map((view, index) => {
            const removed = !!view.deleted;
            const label = `${labelPrefix}-${index}`;
            return (
              <Flex key={view.name} justify="space-between" align="center" gap={12}>
                <span id={label} className="projects-saved-view-name" aria-live="polite">
                  {removed && "Deleted "}
                  {view.name}
                </span>
                <Button
                  type={removed ? "link" : "text"}
                  className="projects-saved-view-action"
                  danger={!removed}
                  aria-label={removed ? undefined : `Delete view ${view.name}`}
                  aria-describedby={removed ? label : undefined}
                  icon={removed ? undefined : <DeleteOutlined aria-hidden="true" />}
                  onClick={() => toggleDeletion(view)}
                >
                  {removed ? "Undo" : null}
                </Button>
              </Flex>
            );
          })}
          {manageError && <Alert type="warning" title={manageError} />}
          <Typography.Text type="secondary">You can undo deletions until you close this window.</Typography.Text>
        </Flex>
      </Modal>
    </>
  );
}

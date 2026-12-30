import { DeleteOutlined, StarOutlined } from "@ant-design/icons";
import { Alert, Button, Dropdown, Flex, Input, type InputRef, Modal, Typography } from "antd";
import { useId, useRef, useState } from "react";
import { useBrowserAccount } from "@/hooks/useBrowserAccount";
import {
  MAX_VIEW_NAME,
  SavedView,
  type ViewScope,
  addView,
  loadViews,
  removeView,
  validateViewName,
} from "./viewStore";

type Props = {
  orgid: string;
  /** What the list shows now, as a query string. Empty when nothing is filtered or sorted away from the default. */
  currentQuery: string;
  onApply: (query: string) => void;
};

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
  const [managedViews, setManagedViews] = useState<SavedView[]>([]);
  const [restoreError, setRestoreError] = useState("");
  const labelPrefix = useId();
  const [name, setName] = useState("");
  const [touched, setTouched] = useState(false);
  const nameRef = useRef<InputRef>(null);

  const problem = validateViewName(name, views);
  const save = () => {
    setTouched(true);
    if (problem) return;
    setViews(addView(scope, name, currentQuery));
    setName("");
    setTouched(false);
    setSaveOpen(false);
  };

  const closeSave = () => {
    setSaveOpen(false);
    setTouched(false);
  };

  const closeManage = () => {
    setManagedViews([]);
    setRestoreError("");
  };

  const restore = (view: SavedView) => {
    // Another tab may have used the name or filled the list since the view was deleted.
    const reason = validateViewName(view.name, loadViews(scope));
    if (reason) {
      setRestoreError(`Could not restore ${view.name}. ${reason}`);
      return;
    }
    setRestoreError("");
    setViews(addView(scope, view.name, view.query));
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
    { key: MANAGE_KEY, disabled: views.length === 0, label: "Delete a view…", icon: <DeleteOutlined /> },
  ];

  return (
    <>
      <Dropdown
        trigger={["click"]}
        menu={{
          items,
          selectedKeys: activeView ? [`${VIEW_PREFIX}${activeView.name}`] : [],
          onClick: ({ key, domEvent }) => {
            if (key === SAVE_KEY || key === MANAGE_KEY) {
              // Enter must not also click the dialog's newly focused Close button.
              domEvent.preventDefault();
              if (key === SAVE_KEY) setSaveOpen(true);
              else setManagedViews(views);
            } else if (key.startsWith(VIEW_PREFIX)) {
              const view = views.find((item) => item.name === key.slice(VIEW_PREFIX.length));
              if (view) onApply(view.query);
            }
          },
        }}
      >
        <Button className="projects-saved-view-trigger" icon={<StarOutlined />} title={activeView?.name}>
          <span className="projects-saved-view-label">
            {activeView ? `View: ${activeView.name}` : `Views${views.length > 0 ? ` (${views.length})` : ""}`}
          </span>
        </Button>
      </Dropdown>
      <Modal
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
            onChange={(event) => setName(event.target.value)}
            onPressEnter={save}
            status={touched && problem ? "error" : undefined}
          />
          {touched && problem && <Typography.Text type="danger">{problem}</Typography.Text>}
          <Typography.Text type="secondary">Saved views stay in this browser for your account.</Typography.Text>
        </Flex>
      </Modal>
      <Modal
        title="Delete a saved view"
        open={managedViews.length > 0}
        onCancel={closeManage}
        footer={<Button onClick={closeManage}>Close</Button>}
        width={400}
      >
        <Flex vertical gap={8}>
          {managedViews.map((view, index) => {
            const removed = !views.some((item) => item.name === view.name);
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
                  icon={removed ? undefined : <DeleteOutlined />}
                  onClick={() => {
                    if (removed) restore(view);
                    else {
                      setRestoreError("");
                      setViews(removeView(scope, view.name));
                    }
                  }}
                >
                  {removed ? "Undo" : null}
                </Button>
              </Flex>
            );
          })}
          {restoreError && <Alert type="warning" title={restoreError} />}
          <Typography.Text type="secondary">You can undo deletions until you close this window.</Typography.Text>
        </Flex>
      </Modal>
    </>
  );
}

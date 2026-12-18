import { DeleteOutlined, StarOutlined } from "@ant-design/icons";
import { Button, Dropdown, Flex, Input, type InputRef, Modal, Typography, message } from "antd";
import { useEffect, useRef, useState } from "react";
import { MAX_VIEW_NAME, SavedView, addView, loadViews, removeView, validateViewName } from "./viewStore";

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
export default function SavedViews({ orgid, currentQuery, onApply }: Props) {
  const [views, setViews] = useState<SavedView[]>(() => loadViews(orgid));
  const [saveOpen, setSaveOpen] = useState(false);
  const [manageOpen, setManageOpen] = useState(false);
  const [name, setName] = useState("");
  const [touched, setTouched] = useState(false);
  const nameRef = useRef<InputRef>(null);
  // Every Undo toast belongs to the organization it was shown for. More than one can be open at a time.
  const undoKeys = useRef<Set<string>>(new Set());
  const currentOrg = useRef(orgid);
  currentOrg.current = orgid;

  const destroyUndoToasts = () => {
    undoKeys.current.forEach((key) => message.destroy(key));
    undoKeys.current.clear();
  };

  useEffect(() => destroyUndoToasts, []);

  // The views belong to the organization: when the page moves to another one, show its views and not the last one's.
  useEffect(() => {
    destroyUndoToasts();
    setViews(loadViews(orgid));
    setSaveOpen(false);
    setManageOpen(false);
    setName("");
    setTouched(false);
  }, [orgid]);

  const problem = validateViewName(name, views);
  const save = () => {
    setTouched(true);
    if (problem) return;
    setViews(addView(orgid, name, currentQuery));
    setName("");
    setTouched(false);
    setSaveOpen(false);
  };

  const closeSave = () => {
    setSaveOpen(false);
    setTouched(false);
  };

  const remove = (view: SavedView) => {
    setViews(removeView(orgid, view.name));
    const viewOrg = orgid;
    const key = `saved-view-${viewOrg}-${view.name}`;
    undoKeys.current.add(key);
    message.success({
      key,
      content: (
        <span>
          Deleted the view {view.name}.{" "}
          <Button
            type="link"
            size="small"
            onClick={() => {
              // A toast that outlived a change of organization must not write into the one shown now.
              if (currentOrg.current !== viewOrg) {
                message.destroy(key);
                undoKeys.current.delete(key);
                return;
              }
              // The name may have been used again, or the list filled up, since the view was deleted.
              const reason = validateViewName(view.name, loadViews(viewOrg));
              if (reason) {
                message.warning({ key, content: `The view ${view.name} was not restored. ${reason}`, duration: 6 });
                return;
              }
              setViews(addView(viewOrg, view.name, view.query));
              message.destroy(key);
              undoKeys.current.delete(key);
            }}
          >
            Undo
          </Button>
        </span>
      ),
      duration: 12,
    });
  };

  // Plain labels only: a button nested in a menu item cannot be reached from the keyboard.
  const saveBlocked = currentQuery === "";
  // The view whose query is the list's query right now: the toolbar says which one is applied, or that it was changed.
  const activeView = views.find((view) => view.query === currentQuery);
  const items = [
    { key: "scope", type: "group" as const, label: "Saved in this browser" },
    ...views.map((view) => ({ key: `${VIEW_PREFIX}${view.name}`, label: view.name })),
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
          onClick: ({ key }) => {
            if (key === SAVE_KEY) setSaveOpen(true);
            else if (key === MANAGE_KEY) setManageOpen(true);
            else if (key.startsWith(VIEW_PREFIX)) {
              const view = views.find((item) => item.name === key.slice(VIEW_PREFIX.length));
              if (view) onApply(view.query);
            }
          },
        }}
      >
        <Button icon={<StarOutlined />}>
          {activeView ? `View: ${activeView.name}` : `Views${views.length > 0 ? ` (${views.length})` : ""}`}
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
          <Typography.Text type="secondary">Saved views stay in this browser. Nobody else sees them.</Typography.Text>
        </Flex>
      </Modal>
      <Modal
        title="Delete a saved view"
        open={manageOpen}
        onCancel={() => setManageOpen(false)}
        footer={<Button onClick={() => setManageOpen(false)}>Close</Button>}
        width={400}
      >
        {views.length === 0 ? (
          <Typography.Text type="secondary">No saved views yet.</Typography.Text>
        ) : (
          <Flex vertical gap={4}>
            {views.map((view) => (
              <Flex key={view.name} justify="space-between" align="center" gap={12}>
                <span>{view.name}</span>
                <Button
                  type="text"
                  size="small"
                  danger
                  aria-label={`Delete view ${view.name}`}
                  icon={<DeleteOutlined />}
                  onClick={() => remove(view)}
                />
              </Flex>
            ))}
          </Flex>
        )}
      </Modal>
    </>
  );
}

import { Alert, Button, Modal, Select, Typography, message } from "antd";
import { useEffect, useRef, useState } from "react";
import workspaceService from "@/modules/workspaces/workspaceService";
import { WorkspaceListItem } from "@/modules/workspaces/types";
import { moveWorkspaces, removeWorkspacesFromProject } from "./bulkWorkspaceActions";
import { reportBulkOutcome } from "./bulkOutcomeReport";
import MoveImpact from "./MoveImpact";
import { notifyProjectChanged } from "./projectEvents";

const MAX_SELECT_ALL = 500;

type Props = {
  orgid: string;
  projectId: string;
  projectName: string;
  open: boolean;
  onClose: () => void;
  onMoved: () => void;
  /** Whether the person may take workspaces out of a project. Undo of an add is that, so it is offered only then. */
  canRemove?: boolean;
};

/** Picks workspaces that are in no project and moves them here, after showing what that changes. */
export default function MoveExistingModal({
  orgid,
  projectId,
  projectName,
  open,
  onClose,
  onMoved,
  canRemove = false,
}: Props) {
  const [options, setOptions] = useState<WorkspaceListItem[]>([]);
  const [chosen, setChosen] = useState<string[]>([]);
  const [working, setWorking] = useState(false);
  const [failed, setFailed] = useState(false);
  const [matching, setMatching] = useState(0);
  const [searchText, setSearchText] = useState("");
  const [selectingAll, setSelectingAll] = useState(false);
  // Names of every workspace seen, so a ticked workspace keeps its name when a new search replaces the results.
  const names = useRef(new Map<string, string>());
  // Only the newest search may fill the list, and a keystroke waits a moment for the next one.
  const latest = useRef(0);
  const timer = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);

  const search = async (text: string) => {
    const current = ++latest.current;
    // A Select all that was waiting is replaced by this search, and will not report back to clear its own spinner.
    setSelectingAll(false);
    setSearchText(text);
    const response = await workspaceService.listWorkspacePage(
      {
        organizationId: orgid,
        first: 20,
        after: 0,
        search: text,
        projectId: "__unassigned__",
        sort: "name_asc",
      },
      false
    );
    if (current !== latest.current) return;
    setFailed(response.isError);
    if (!response.isError) {
      const found = response.data?.workspaces ?? [];
      found.forEach((workspace) => names.current.set(workspace.id, workspace.name));
      setOptions(found);
      setMatching(response.data?.pageInfo.totalRecords ?? found.length);
    }
  };

  // Everything the search matches, up to the cap the bulk bar uses, so a hundred are not picked one by one.
  const selectAllMatching = async () => {
    const current = ++latest.current;
    setSelectingAll(true);
    try {
      const response = await workspaceService.listWorkspacePage(
        {
          organizationId: orgid,
          first: MAX_SELECT_ALL,
          after: 0,
          search: searchText,
          projectId: "__unassigned__",
          sort: "name_asc",
        },
        false
      );
      // A newer search has replaced the list this was asked for.
      if (current !== latest.current) return;
      if (response.isError || !response.data) {
        message.error(response.error?.message || "The matching workspaces could not be loaded");
        return;
      }
      const found = response.data.workspaces;
      found.forEach((workspace) => names.current.set(workspace.id, workspace.name));
      // What was picked before stays picked: this adds the matches to it.
      setChosen((before) => Array.from(new Set([...before, ...found.map((workspace) => workspace.id)])));
    } catch (err: any) {
      if (current === latest.current) message.error(err?.message || "The matching workspaces could not be loaded");
    } finally {
      if (current === latest.current) setSelectingAll(false);
    }
  };

  const searchSoon = (text: string) => {
    clearTimeout(timer.current);
    timer.current = setTimeout(() => search(text), 250);
  };

  useEffect(() => () => clearTimeout(timer.current), []);

  useEffect(() => {
    if (open) {
      setChosen([]);
      search("");
    }
  }, [open]);

  const move = async () => {
    setWorking(true);
    const outcome = await moveWorkspaces(orgid, chosen, projectId);
    setWorking(false);
    // They came from no project, so taking them out again is the way back.
    reportBulkOutcome(
      "Added",
      outcome,
      (id) => names.current.get(id) ?? id,
      canRemove
        ? () => {
            removeWorkspacesFromProject(orgid, outcome.succeeded).then((back) => {
              reportBulkOutcome("Took out", back, (id) => names.current.get(id) ?? id, undefined, false);
              notifyProjectChanged();
              onMoved();
            });
          }
        : undefined,
      false
    );
    notifyProjectChanged();
    onMoved();
    onClose();
  };

  return (
    <Modal
      title={`Add unassigned workspaces to ${projectName}`}
      open={open}
      onCancel={onClose}
      onOk={move}
      okText={chosen.length ? `Move ${chosen.length} workspace${chosen.length === 1 ? "" : "s"}` : "Move"}
      okButtonProps={{ disabled: chosen.length === 0 }}
      confirmLoading={working}
      width={560}
    >
      <Typography.Paragraph type="secondary">
        This lists workspaces that are in no project. To bring one over from another project, use Move to project there.
      </Typography.Paragraph>
      {failed && (
        <Alert type="warning" showIcon title="Workspaces could not be loaded." className="project-overview-alert" />
      )}
      {matching > options.length && (
        <Button type="link" onClick={selectAllMatching} loading={selectingAll}>
          {matching > MAX_SELECT_ALL
            ? `Select the first ${MAX_SELECT_ALL} of ${matching} unassigned`
            : `Select all ${matching} unassigned`}
        </Button>
      )}
      <Select
        mode="multiple"
        showSearch
        filterOption={false}
        onSearch={searchSoon}
        aria-label="Workspaces to move"
        placeholder="Search workspaces that are not in a project"
        style={{ width: "100%" }}
        value={chosen}
        onChange={setChosen}
        options={[
          ...chosen.map((id) => ({ value: id, label: names.current.get(id) ?? id })),
          ...options
            .filter((workspace) => !chosen.includes(workspace.id))
            .map((workspace) => ({ value: workspace.id, label: workspace.name })),
        ]}
        notFoundContent="No workspaces without a project"
      />
      {chosen.length > 0 && (
        <MoveImpact
          orgid={orgid}
          sourceProjectId={null}
          targetProjectId={projectId}
          targetName={projectName}
          workspaceCount={chosen.length}
        />
      )}
    </Modal>
  );
}

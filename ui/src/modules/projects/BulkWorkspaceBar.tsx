import {
  Alert,
  Button,
  Checkbox,
  Dropdown,
  Flex,
  Input,
  Modal,
  Select,
  Skeleton,
  Typography,
  message,
  notification,
} from "antd";
import { DownOutlined } from "@ant-design/icons";
import { useEffect, useRef, useState } from "react";
import { ProjectSummaryModel } from "@/domain/types";
import { TagModel } from "@/modules/organizations/types";
import { WorkspaceListItem } from "@/modules/workspaces/types";
import projectService, { OrganizationTemplate } from "./projectService";
import DisabledReason from "./DisabledReason";
import { notifyProjectChanged } from "./projectEvents";
import MoveImpact from "./MoveImpact";
import {
  BulkOutcome,
  WaitingRun,
  addTagToWorkspaces,
  approveRuns,
  findWaitingRuns,
  planWorkspaces,
  moveWorkspaces,
  onBulkProgress,
  planTotals,
  removeWorkspacesFromProject,
  setWorkspacesLocked,
} from "./bulkWorkspaceActions";
import { nameList, reportBulkOutcome } from "./bulkOutcomeReport";

// The verbs a toast with an Undo can carry.
const UNDO_VERBS = ["Removed", "Locked", "Unlocked", "Moved", "Put back", "Moved back", "Locked again"];

type Props = {
  orgid: string;
  projectId: string;
  /** The selected rows: the ones ticked on the page, or, in the "all" scope, every workspace the filters match. */
  selected: WorkspaceListItem[];
  total: number;
  /** "page": only rows that are on screen. "all": every workspace matching the filters, whatever page it is on. */
  scope?: "page" | "all";
  /** Given when the whole page is ticked and more match the filters: selects all of them. */
  onSelectAll?: () => void;
  /** Why selecting every match is not possible, when it is not. */
  selectAllDisabledReason?: string;
  selectingAll?: boolean;
  tags: TagModel[];
  /** Taking a workspace out of every project needs the organization level right; a project admin cannot. */
  canRemove?: boolean;
  onClear: () => void;
  /** Given the ids that failed, so they can stay selected for another try. Without it the selection is cleared. */
  onKeepSelected?: (ids: string[]) => void;
  onDone: () => void;
};

/** Actions on the workspaces ticked in the project workspace list. Hidden until something is selected. */
export default function BulkWorkspaceBar({
  orgid,
  projectId,
  selected,
  total,
  tags,
  scope = "page",
  onSelectAll,
  selectAllDisabledReason,
  selectingAll = false,
  canRemove = false,
  onClear,
  onKeepSelected,
  onDone,
}: Props) {
  const [moveOpen, setMoveOpen] = useState(false);
  const [tagOpen, setTagOpen] = useState(false);
  const [targets, setTargets] = useState<ProjectSummaryModel[]>([]);
  const [target, setTarget] = useState<string>();
  const [tagId, setTagId] = useState<string>();
  const [tagValue, setTagValue] = useState("");
  const [working, setWorking] = useState(false);
  // The state is stale inside an Undo that was handed out earlier, so the guard is a ref.
  const busy = useRef(false);
  const mounted = useRef(true);
  const begin = () => {
    busy.current = true;
    setWorking(true);
  };
  // An Undo toast outlives the action, but not the page it would refresh.
  useEffect(() => {
    mounted.current = true;
    return () => {
      mounted.current = false;
      UNDO_VERBS.forEach((verb) => {
        message.destroy(`bulk-undo-${verb}`);
        notification.destroy(`bulk-failure-${verb}`);
      });
    };
  }, []);
  const [progress, setProgress] = useState<{ done: number; total: number } | null>(null);
  useEffect(() => onBulkProgress((done, total) => setProgress({ done, total })), []);
  const [planOpen, setPlanOpen] = useState(false);
  const [templates, setTemplates] = useState<OrganizationTemplate[]>([]);
  const [templateId, setTemplateId] = useState<string>();
  const [approveOpen, setApproveOpen] = useState(false);
  // Approving runs that destroy resources is confirmed by name, not by one click.
  const [destroyAcknowledged, setDestroyAcknowledged] = useState(false);
  const [waiting, setWaiting] = useState<WaitingRun[] | null>(null);

  const searchTargets = (search: string) =>
    projectService.listProjectSummaries(orgid, { search, sort: "+name", page: 1, pageSize: 20 }).then((response) => {
      if (!response.isError) setTargets((response.data?.items ?? []).filter((project) => project.id !== projectId));
    });

  useEffect(() => {
    if (moveOpen) searchTargets("");
  }, [moveOpen]);

  useEffect(() => {
    if (!planOpen) return;
    projectService
      .listOrganizationTemplates(orgid)
      .then((all) => setTemplates(all.filter((template) => template.planOnly)))
      .catch(() => setTemplates([]));
  }, [planOpen, orgid]);

  const selectedIds = selected.map((workspace) => workspace.id);
  useEffect(() => {
    if (!approveOpen) return;
    setWaiting(null);
    setDestroyAcknowledged(false);
    // The answer for an earlier selection or a closed dialog is dropped.
    let current = true;
    findWaitingRuns(orgid, selectedIds)
      .then((runs) => current && setWaiting(runs))
      .catch((err) => {
        if (!current) return;
        message.error(err?.message ?? "Runs waiting for approval could not be listed");
        setApproveOpen(false);
      });
    return () => {
      current = false;
    };
  }, [approveOpen, orgid, selectedIds.join(",")]);

  // Nothing ticked: nothing is drawn. The bar is sticky, so it does not push the table down once it appears.
  if (selected.length === 0) return <div className="project-bulk-bar project-bulk-bar-idle" aria-hidden />;
  const count = selected.length;
  const noun = `${count} workspace${count === 1 ? "" : "s"}`;
  const ids = selected.map((workspace) => workspace.id);
  const toLock = selected.filter((workspace) => !workspace.locked);
  const toUnlock = selected.filter((workspace) => workspace.locked);

  // Taken now: Undo runs later, when the rows may be gone from the selection and an id alone would be shown.
  const names = new Map(selected.map((workspace) => [workspace.id, workspace.name]));
  const nameFor = (id: string) => names.get(id) ?? id;

  // Undo is a bulk action too: it waits for one in flight, reports what it could not undo, and never throws.
  const undoWith = (verb: string, action: () => Promise<BulkOutcome>) => {
    if (busy.current) {
      message.warning("Another bulk action is still running. Try Undo again when it has finished.");
      return;
    }
    busy.current = true;
    if (mounted.current) setWorking(true);
    action()
      .then((back) => {
        reportBulkOutcome(verb, back, nameFor);
        notifyProjectChanged();
        onDone();
      })
      .catch((err: any) => message.error(err?.message ?? "The change could not be undone"))
      .finally(() => {
        busy.current = false;
        if (mounted.current) setWorking(false);
      });
  };

  const finish = (verb: string, outcome: BulkOutcome, undo?: () => void) => {
    setProgress(null);
    reportBulkOutcome(verb, outcome, nameFor, undo);
    busy.current = false;
    setWorking(false);
    setMoveOpen(false);
    setTagOpen(false);
    setPlanOpen(false);
    setApproveOpen(false);
    setTemplateId(undefined);
    setTarget(undefined);
    setTagId(undefined);
    setTagValue("");
    if (outcome.failed.length > 0 && onKeepSelected) onKeepSelected(outcome.failed.map((each) => each.id));
    else onClear();
    onDone();
    notifyProjectChanged();
  };

  const confirmRemove = () =>
    Modal.confirm({
      title: `Remove ${noun} from this project?`,
      content: (
        <>
          <p>{nameList(selected.map((workspace) => workspace.name))}</p>
          <p>
            They stay in the organization but are no longer in a project. Teams that only had access through this
            project lose it. You can undo this right afterwards.
          </p>
        </>
      ),
      okText: "Remove",
      okButtonProps: { danger: true },
      onOk: async () => {
        begin();
        const outcome = await removeWorkspacesFromProject(orgid, ids);
        finish("Removed", outcome, () =>
          undoWith("Put back", () => moveWorkspaces(orgid, outcome.succeeded, projectId))
        );
      },
    });

  // Lock and Unlock are separate: each acts on the part of the selection it applies to, and says how many.
  const confirmLock = (lock: boolean) => {
    const group = lock ? toLock : toUnlock;
    const groupNoun = `${group.length} workspace${group.length === 1 ? "" : "s"}`;
    Modal.confirm({
      title: `${lock ? "Lock" : "Unlock"} ${groupNoun}?`,
      content: lock
        ? "No new run can start on a locked workspace until it is unlocked."
        : "Runs waiting on these workspaces can start again.",
      okText: lock ? "Lock" : "Unlock",
      onOk: async () => {
        begin();
        const outcome = await setWorkspacesLocked(
          orgid,
          group.map((workspace) => workspace.id),
          lock
        );
        finish(lock ? "Locked" : "Unlocked", outcome, () =>
          undoWith(lock ? "Unlocked" : "Locked again", () => setWorkspacesLocked(orgid, outcome.succeeded, !lock))
        );
      },
    });
  };

  const doTag = async () => {
    if (!tagId) return;
    begin();
    finish("Tagged", await addTagToWorkspaces(orgid, selected, tagId, tagValue));
  };

  const doPlan = async () => {
    if (!templateId) return;
    begin();
    finish("Planned", await planWorkspaces(orgid, ids, templateId));
  };

  // A run whose policy check found violations is never approved from here: it is looked at on its own page.
  const clear = (waiting ?? []).filter((run) => run.hardViolations + run.softViolations === 0);
  const heldBack = (waiting ?? []).filter((run) => run.hardViolations + run.softViolations > 0);
  const nameOf = (run: WaitingRun) => selected.find((workspace) => workspace.id === run.workspaceId)?.name;
  const totals = planTotals(clear);
  const describePlan = (run: WaitingRun) =>
    run.add === null || run.change === null || run.destroy === null
      ? "no plan summary"
      : `${run.add} to add, ${run.change} to change, ${run.destroy} to destroy`;

  const doApprove = async () => {
    if (clear.length === 0) return;
    begin();
    finish(
      "Approved a run on",
      await approveRuns(
        orgid,
        clear.map((run) => run.jobId)
      )
    );
  };

  const doMove = async () => {
    if (!target) return;
    begin();
    const outcome = await moveWorkspaces(orgid, ids, target);
    // Moving is the one bulk change that has a plain way back: put them where they were.
    finish("Moved", outcome, () => undoWith("Moved back", () => moveWorkspaces(orgid, outcome.succeeded, projectId)));
  };

  return (
    <Flex gap={8} align="center" wrap className="project-bulk-bar project-bulk-bar-active">
      <Typography.Text strong>
        {count} of {total} selected
      </Typography.Text>
      <Typography.Text type="secondary">{scope === "all" ? "(across all pages)" : "(this page only)"}</Typography.Text>
      {onSelectAll && (
        <DisabledReason disabled={!!selectAllDisabledReason} reason={selectAllDisabledReason ?? ""}>
          <Button
            type="link"
            onClick={onSelectAll}
            loading={selectingAll}
            disabled={!!selectAllDisabledReason}
          >{`Select all ${total} matching`}</Button>
        </DisabledReason>
      )}
      {working && progress && progress.total > 1 && (
        <Typography.Text role="status">
          Working: {progress.done} of {progress.total}
        </Typography.Text>
      )}
      <Button onClick={() => setPlanOpen(true)} disabled={working}>
        Plan
      </Button>
      <DisabledReason
        disabled={!selected.some((item) => item.lastStatus === "waitingApproval")}
        reason="None of the selected workspaces has a run waiting for approval."
      >
        <Button
          onClick={() => setApproveOpen(true)}
          disabled={working || !selected.some((item) => item.lastStatus === "waitingApproval")}
        >
          Approve
        </Button>
      </DisabledReason>
      <Button onClick={() => setMoveOpen(true)} disabled={working}>
        Move to project
      </Button>
      <Dropdown
        trigger={["click"]}
        menu={{
          items: [
            { key: "tag", label: "Add tag", onClick: () => setTagOpen(true) },
            ...(toLock.length > 0
              ? [
                  {
                    key: "lock",
                    label: `Lock ${toLock.length} workspace${toLock.length === 1 ? "" : "s"}`,
                    onClick: () => confirmLock(true),
                  },
                ]
              : []),
            ...(toUnlock.length > 0
              ? [
                  {
                    key: "unlock",
                    label: `Unlock ${toUnlock.length} workspace${toUnlock.length === 1 ? "" : "s"}`,
                    onClick: () => confirmLock(false),
                  },
                ]
              : []),
            { type: "divider" as const },
            {
              key: "remove",
              danger: true,
              disabled: !canRemove,
              onClick: confirmRemove,
              label: canRemove ? (
                "Remove from project"
              ) : (
                <>
                  Remove from project
                  <br />
                  <Typography.Text type="secondary">Needs Manage Workspaces in the organization</Typography.Text>
                </>
              ),
            },
          ],
        }}
      >
        <Button loading={working} aria-haspopup="menu">
          More <DownOutlined />
        </Button>
      </Dropdown>
      <Button type="link" onClick={onClear}>
        Clear
      </Button>

      <Modal
        title={`Plan ${noun}`}
        open={planOpen}
        onCancel={() => setPlanOpen(false)}
        onOk={doPlan}
        okText={`Plan ${noun}`}
        okButtonProps={{ disabled: !templateId }}
        confirmLoading={working}
      >
        <Select
          showSearch
          optionFilterProp="label"
          aria-label="Template"
          placeholder="Choose a template"
          style={{ width: "100%" }}
          value={templateId}
          onChange={setTemplateId}
          options={templates.map((template) => ({ value: template.id, label: template.name }))}
          notFoundContent="No template that only plans. Create one under Templates in the organization settings."
        />
        <Typography.Paragraph type="secondary" className="project-bulk-impact">
          {nameList(selected.map((workspace) => workspace.name))}
        </Typography.Paragraph>
        <Alert
          type="info"
          showIcon
          title="One plan starts on each workspace, using the workspace's own branch."
          description="Only templates that plan are offered here, so nothing is applied. To apply, start the run on each workspace."
        />
      </Modal>

      <Modal
        title="Approve runs"
        open={approveOpen}
        onCancel={() => setApproveOpen(false)}
        onOk={doApprove}
        okText={clear.length > 0 ? `Approve ${clear.length} run${clear.length === 1 ? "" : "s"}` : "Approve"}
        okButtonProps={{
          disabled: clear.length === 0 || (totals.destroy > 0 && !destroyAcknowledged),
          danger: totals.destroy > 0,
        }}
        confirmLoading={working}
      >
        {waiting === null ? (
          <Skeleton active paragraph={{ rows: 2 }} />
        ) : waiting.length === 0 ? (
          <Alert type="info" showIcon title="None of the selected workspaces has a run waiting for approval." />
        ) : (
          <>
            <Typography.Paragraph>
              {waiting.length} run{waiting.length === 1 ? " is" : "s are"} waiting for approval on{" "}
              {new Set(waiting.map((run) => run.workspaceId)).size} of the selected workspaces.{" "}
              {heldBack.length === 0
                ? `Approving lets ${waiting.length === 1 ? "it" : "them"} go ahead.`
                : `${clear.length} can be approved here; ${heldBack.length} need${heldBack.length === 1 ? "s" : ""} a closer look first.`}
            </Typography.Paragraph>
            <ul className="project-bulk-runs" aria-label="Runs to approve">
              {clear.map((run) => (
                <li key={run.jobId}>
                  <strong>{nameOf(run) ?? run.workspaceId}</strong>{" "}
                  <Typography.Text type="secondary">{describePlan(run)}</Typography.Text>
                </li>
              ))}
            </ul>
            {clear.length > 0 && (
              <Alert
                type={totals.destroy > 0 || totals.withoutSummary > 0 ? "warning" : "info"}
                showIcon
                title={
                  totals.destroy > 0
                    ? `Approving will destroy ${totals.withoutSummary > 0 ? "at least " : ""}${totals.destroy} resource${totals.destroy === 1 ? "" : "s"}`
                    : totals.withoutSummary > 0
                      ? "What approving destroys is not known for every run"
                      : "Approving will not destroy anything"
                }
                description={`In all: ${totals.add} to add, ${totals.change} to change, ${totals.destroy} to destroy.${
                  totals.withoutSummary > 0
                    ? ` ${totals.withoutSummary} run${totals.withoutSummary === 1 ? " has" : "s have"} no plan summary and ${totals.withoutSummary === 1 ? "is" : "are"} not counted.`
                    : ""
                }`}
              />
            )}
            {clear.length > 0 && totals.destroy > 0 && (
              <Checkbox
                className="project-bulk-acknowledge"
                checked={destroyAcknowledged}
                onChange={(event) => setDestroyAcknowledged(event.target.checked)}
              >
                {`I understand ${totals.withoutSummary > 0 ? "at least " : ""}${totals.destroy} resource${totals.destroy === 1 ? "" : "s"} will be destroyed`}
              </Checkbox>
            )}
            {heldBack.length > 0 && (
              <Alert
                type="warning"
                showIcon
                title={`${heldBack.length} run${heldBack.length === 1 ? " is" : "s are"} held back: the policy check found violations`}
                description={`${heldBack.map(nameOf).filter(Boolean).join(", ")}. Open the run to review the findings and approve it there.`}
              />
            )}
          </>
        )}
      </Modal>

      <Modal
        title={`Add a tag to ${noun}`}
        open={tagOpen}
        onCancel={() => setTagOpen(false)}
        onOk={doTag}
        okText="Add tag"
        okButtonProps={{ disabled: !tagId }}
        confirmLoading={working}
      >
        <Flex gap={8}>
          <Select
            showSearch
            optionFilterProp="label"
            aria-label="Tag to add"
            placeholder="Choose a tag"
            style={{ flex: 1 }}
            value={tagId}
            onChange={setTagId}
            options={tags.map((tag) => ({ value: tag.id, label: tag.name }))}
          />
          <Input
            aria-label="Tag value"
            placeholder="Value (optional)"
            maxLength={256}
            style={{ flex: 1 }}
            value={tagValue}
            onChange={(event) => setTagValue(event.target.value)}
          />
        </Flex>
        <Typography.Paragraph type="secondary" className="project-bulk-impact">
          Workspaces that already have this tag are left as they are.
        </Typography.Paragraph>
      </Modal>

      <Modal
        title={`Move ${noun}`}
        open={moveOpen}
        onCancel={() => setMoveOpen(false)}
        onOk={doMove}
        okText={`Move ${noun}`}
        okButtonProps={{ disabled: !target }}
        confirmLoading={working}
        width={560}
      >
        <Select
          showSearch
          filterOption={false}
          onSearch={searchTargets}
          placeholder="Search for a project"
          aria-label="Destination project"
          style={{ width: "100%" }}
          value={target}
          onChange={setTarget}
          options={targets.map((project) => ({ value: project.id, label: project.name }))}
        />
        <Typography.Paragraph type="secondary" className="project-bulk-impact">
          {nameList(selected.map((workspace) => workspace.name))}
        </Typography.Paragraph>
        {target && (
          <MoveImpact
            orgid={orgid}
            sourceProjectId={projectId}
            targetProjectId={target}
            targetName={targets.find((project) => project.id === target)?.name ?? ""}
            workspaceCount={count}
          />
        )}
      </Modal>
    </Flex>
  );
}

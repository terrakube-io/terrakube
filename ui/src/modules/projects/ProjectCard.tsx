import { NEVER_RUN_LABEL } from "@/modules/utils/dates";
import { Tooltip } from "antd";
import { Link } from "react-router-dom";
import { ProjectSummaryModel } from "@/domain/types";
import StatusPill from "./StatusPill";
import { ProjectHealthBar } from "./ProjectHealthBar";
import { attentionBadge, shortAgo } from "./projectHealth";
import { attentionFilter, projectWorkspacesLink } from "./projectLinks";

type Props = {
  /** False when the caller cannot see which teams have access, so the slot shows a dash and the total on hover. */
  canSeeTeams?: boolean;
  orgid: string;
  project: ProjectSummaryModel;
  /** The workspaces that are in no project. Drawn dashed, and listed in the organization workspaces, where they can be moved into a project. */
  unassigned?: boolean;
};

function plural(count: number, noun: string): string {
  return `${count} ${noun}${count === 1 ? "" : "s"}`;
}

export default function ProjectCard({ orgid, project, unassigned = false, canSeeTeams = true }: Props) {
  const badge = attentionBadge(project);

  return (
    <article className={`project-card${unassigned ? " project-card-unassigned" : ""}`}>
      <header className="project-card-header">
        {unassigned ? (
          <span className="project-card-name">{project.name}</span>
        ) : (
          <Link className="project-card-name" to={`/organizations/${orgid}/projects/${project.id}`}>
            {project.name}
          </Link>
        )}
        {badge &&
          (unassigned ? (
            <StatusPill tone={badge.tone}>{badge.text}</StatusPill>
          ) : (
            <Link
              to={projectWorkspacesLink(orgid, project.id, attentionFilter(project))}
              className="project-card-badge-link"
              aria-label={`${badge.text} in ${project.name}, show them`}
            >
              <StatusPill tone={badge.tone}>{badge.text}</StatusPill>
            </Link>
          ))}
      </header>
      {project.description && <p className="project-card-description">{project.description}</p>}
      <ProjectHealthBar summary={project} />
      <footer className="project-card-footer">
        <span>{plural(project.workspaceCount, "workspace")}</span>
        {unassigned ? (
          <Link to={`/organizations/${orgid}/workspaces`}>Find them under Workspaces</Link>
        ) : (
          <>
            {canSeeTeams && <span>{plural(project.teamCount, "team")}</span>}
            <Tooltip title={project.lastRunAt ? new Date(project.lastRunAt).toLocaleString() : "No runs yet"}>
              <span className="project-card-last-run">
                {project.lastRunAt ? `last run ${shortAgo(project.lastRunAt)}` : NEVER_RUN_LABEL.toLowerCase()}
                {/* The exact time is in the tooltip for a pointer, and here for a screen reader. */}
                {project.lastRunAt && (
                  <span className="project-sr-only"> ({new Date(project.lastRunAt).toLocaleString()})</span>
                )}
              </span>
            </Tooltip>
          </>
        )}
      </footer>
    </article>
  );
}

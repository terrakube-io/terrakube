import { ReactNode } from "react";
import { formatJobVia } from "@/domain/types";
import { VcsRunLink } from "@/modules/workspaces/utils/runVcsLinks";

/** A pull request or commit reference: a link into the repository when it has a web address, plain text otherwise. */
export default function VcsRunRef({ link, children }: { link: VcsRunLink; children?: ReactNode }) {
  const content = children ?? link.label;
  return link.href ? (
    <a href={link.href} target="_blank" rel="noopener noreferrer">
      {content}
    </a>
  ) : (
    <>{content}</>
  );
}

/** Where a run came from, e.g. "GitHub PR #7": one reference to the pull request when there is one, else just "GitHub". */
export function JobViaRef({ via, pullRequest }: { via?: string; pullRequest?: VcsRunLink }) {
  const name = formatJobVia(via);
  return pullRequest ? <VcsRunRef link={pullRequest}>{`${name} ${pullRequest.label}`}</VcsRunRef> : <>{name}</>;
}

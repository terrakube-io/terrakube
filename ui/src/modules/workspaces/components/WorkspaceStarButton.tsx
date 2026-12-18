import { StarFilled, StarOutlined } from "@ant-design/icons";
import { Button, message, Tooltip } from "antd";
import { useEffect, useState, type MouseEvent } from "react";
import { getErrorMessage } from "@/config/axiosConfig";
import workspaceService from "@/modules/workspaces/workspaceService";
import "./WorkspaceStarButton.css";

type Props = {
  organizationId: string;
  workspaceId: string;
  workspaceName: string;
  /** The caller's star on the workspace, when they starred it. */
  favoriteId?: string;
  onChange?: (favoriteId?: string) => void;
};

export default function WorkspaceStarButton({
  organizationId,
  workspaceId,
  workspaceName,
  favoriteId,
  onChange,
}: Props) {
  const [current, setCurrent] = useState(favoriteId);
  const [pending, setPending] = useState(false);

  // A reload of the list or page carries the star as the server has it.
  useEffect(() => {
    setCurrent(favoriteId);
  }, [favoriteId]);

  // The button sits on a row or card that opens the workspace, so the click stops here.
  const toggle = async (event: MouseEvent) => {
    event.preventDefault();
    event.stopPropagation();
    setPending(true);
    try {
      const next = current
        ? await workspaceService.unstarWorkspace(organizationId, workspaceId, current).then(() => undefined)
        : await workspaceService.starWorkspace(organizationId, workspaceId);
      setCurrent(next);
      onChange?.(next);
    } catch (error) {
      message.error(getErrorMessage(error));
    } finally {
      setPending(false);
    }
  };

  return (
    <Tooltip title={current ? "Unstar" : "Star"}>
      <Button
        type="text"
        size="small"
        className={current ? "workspace-star-button workspace-star-button--starred" : "workspace-star-button"}
        aria-label={`Star ${workspaceName}`}
        aria-pressed={!!current}
        icon={current ? <StarFilled /> : <StarOutlined />}
        loading={pending}
        onClick={toggle}
      />
    </Tooltip>
  );
}

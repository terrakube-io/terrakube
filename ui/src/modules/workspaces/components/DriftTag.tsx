import { PauseCircleOutlined, SwapOutlined } from "@ant-design/icons";
import { Tag, Tooltip } from "antd";
import { formatDriftCounts, formatDriftCountsAccessible } from "../driftService";

type DriftTagProps = {
  driftStatus?: string | null;
  driftAdd?: number | null;
  driftChange?: number | null;
  driftDestroy?: number | null;
  driftAutoPaused?: boolean | null;
  showCounts?: boolean;
};

export function DriftPausedTag() {
  return (
    <Tag color="error" icon={<PauseCircleOutlined />}>
      Drift paused
    </Tag>
  );
}

export default function DriftTag({
  driftStatus,
  driftAdd,
  driftChange,
  driftDestroy,
  driftAutoPaused,
  showCounts = true,
}: DriftTagProps) {
  const isDrifted = driftStatus === "drifted";
  if (!isDrifted && !driftAutoPaused) return null;

  const countsText = showCounts && isDrifted ? formatDriftCounts(driftAdd, driftChange, driftDestroy) : null;
  const countsAccessible =
    showCounts && isDrifted ? formatDriftCountsAccessible(driftAdd, driftChange, driftDestroy) : null;

  return (
    <>
      {isDrifted && (
        <Tooltip title={countsAccessible ?? undefined}>
          <Tag color="warning" icon={<SwapOutlined />} tabIndex={countsAccessible ? 0 : undefined}>
            Drifted{countsText ? ` (${countsText})` : ""}
          </Tag>
        </Tooltip>
      )}
      {driftAutoPaused && <DriftPausedTag />}
    </>
  );
}

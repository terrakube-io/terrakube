import { ReactNode } from "react";
import {
  CheckCircleOutlined,
  ClockCircleOutlined,
  CloseCircleOutlined,
  MinusCircleOutlined,
  SyncOutlined,
} from "@ant-design/icons";

export type Tone = "error" | "warning" | "accent" | "success";

/** The badge for the tone of a run status: red cross, amber clock, green check, spinner, or a dash. */
export function badgeForStatusTone(tone: "success" | "danger" | "info" | "warning" | "neutral"): {
  tone: Tone;
  icon: ReactNode;
} {
  switch (tone) {
    case "danger":
      return { tone: "error", icon: <CloseCircleOutlined /> };
    case "warning":
      return { tone: "warning", icon: <ClockCircleOutlined /> };
    case "success":
      return { tone: "success", icon: <CheckCircleOutlined /> };
    case "info":
      return { tone: "accent", icon: <SyncOutlined /> };
    default:
      return { tone: "accent", icon: <MinusCircleOutlined /> };
  }
}

import { getErrorMessage } from "@/config/axiosConfig";

/** The publish API names the refused file and the reason in `errors[0].detail`; prefer it for every status. */
export function uploadRefusal(error: unknown): string {
  const detail = (error as { response?: { data?: { errors?: { detail?: unknown }[] } } })?.response?.data?.errors?.[0]
    ?.detail;
  return typeof detail === "string" && detail.trim() !== "" ? detail : getErrorMessage(error);
}

export function formatBytes(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`;
  const units = ["KiB", "MiB", "GiB"];
  let value = bytes / 1024;
  let unit = 0;
  while (value >= 1024 && unit < units.length - 1) {
    value /= 1024;
    unit++;
  }
  return `${value.toFixed(1)} ${units[unit]}`;
}

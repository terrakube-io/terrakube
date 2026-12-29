import type { AxiosError } from "axios";
import { DateTime } from "luxon";
import { mapWithLimit } from "@/modules/utils/mapWithLimit";
import { findVersion, updateVersionProtocols, uploadReleaseFile } from "./providerService";
import type { ReleaseUploadResult } from "./types";
import { uploadRefusal } from "./uploadErrors";

export type FileStatus =
  | { state: "uploading"; percent: number }
  | { state: "done"; result: ReleaseUploadResult }
  | { state: "refused"; detail: string };

type ReleaseUpload = {
  orgId: string;
  organizationName: string;
  providerId: string;
  providerName: string;
  version: string;
  // Remaining files in planReleaseUpload order. A verified version can start with packages.
  files: File[];
  protocols?: string;
  serial: boolean;
  signal: AbortSignal;
  setStatus: (name: string, status: FileStatus) => void;
};

function retryDeadline(header: unknown, fallbackSeconds: number) {
  const now = Date.now();
  const value = typeof header === "string" || typeof header === "number" ? String(header).trim() : "";
  // Date.parse also accepts fractional numbers and unrelated date formats. Only accept HTTP dates.
  if (value) {
    const deadline = /^\d+$/.test(value) ? now + Number(value) * 1000 : DateTime.fromHTTP(value).toMillis();
    if (Number.isSafeInteger(deadline)) return deadline;
  }
  return now + fallbackSeconds * 1000;
}

export async function uploadRelease({
  orgId,
  organizationName,
  providerId,
  providerName,
  version,
  files,
  protocols,
  serial,
  signal,
  setStatus,
}: ReleaseUpload) {
  const outcome = { writeStarted: false, accepted: false, serial, retryAt: 0, protocolsError: "" };
  let paused = false;

  const refuse = (error: unknown) => {
    const response = (error as AxiosError<{ errors?: { code?: string }[] }>)?.response;
    // A full server or a lost session affects every queued package. A bad ZIP affects only its platform.
    if (response && ([401, 403, 429].includes(response.status) || response.status >= 500)) paused = true;
    const code = response?.data?.errors?.[0]?.code;
    if (code === "too_many_uploads") outcome.serial = true;
    // Split-host deployments may not expose Retry-After through CORS. Use the publish API defaults there.
    const fallback = code === "too_many_uploads" ? 10 : code === "storage_unavailable" ? 5 : 0;
    outcome.retryAt = Math.max(outcome.retryAt, retryDeadline(response?.headers?.["retry-after"], fallback));
    return uploadRefusal(error);
  };

  const send = async (file: File) => {
    if (signal.aborted || paused) return false;
    let sending = true;
    const progress = (percent: number) => {
      if (sending && !signal.aborted) setStatus(file.name, { state: "uploading", percent });
    };
    progress(0);
    try {
      outcome.writeStarted = true;
      const result = await uploadReleaseFile(organizationName, providerName, version, file, progress, signal);
      if (signal.aborted) return false;
      setStatus(file.name, { state: "done", result });
      outcome.accepted = true;
      return true;
    } catch (error) {
      if (!signal.aborted) setStatus(file.name, { state: "refused", detail: refuse(error) });
      return false;
    } finally {
      sending = false;
    }
  };

  // The first accepted package makes the release installable. Verify the signature and set the
  // supported protocols (via manifest or explicit choice) before starting any package.
  const packages: File[] = [];
  for (const file of files) {
    if (file.name.endsWith(".zip")) packages.push(file);
    else if (!(await send(file))) return outcome;
  }
  if (protocols && !signal.aborted) {
    try {
      const target = await findVersion(orgId, providerId, version, signal);
      if (!target) {
        outcome.protocolsError = `Could not find version ${version}. Retry to confirm its protocols.`;
        return outcome;
      }
      if (!signal.aborted && target.protocols !== protocols) {
        outcome.writeStarted = true;
        await updateVersionProtocols(orgId, providerId, target.id, protocols, signal);
        outcome.accepted = true;
      }
    } catch (error) {
      outcome.protocolsError = `Could not set the protocol versions. ${refuse(error)}`;
      return outcome;
    }
  }
  await mapWithLimit(packages, serial ? 1 : 2, send);
  return outcome;
}

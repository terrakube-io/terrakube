import { Button, Typography } from "antd";
import { type RefObject, useEffect, useEffectEvent, useState } from "react";
import { axiosAuxiliary, getErrorMessage } from "../../../config/axiosConfig";
import { apiUrl } from "../../../config/apiUrls";
import { readModuleDocument, unsupportedModuleFields, type ModuleDocument } from "../moduleDocument";

const QUEUED = "Version check queued. Reload the page in a moment to see the result.";

export type CheckResult = { message: string; failed?: boolean; version?: string };

type Props = {
  path: string;
  selected: string;
  lastRevision?: number;
  versionEdits: RefObject<number>;
  onView: (version: string) => void;
  onRefresh: (document: ModuleDocument) => CheckResult;
};

function revision(value?: number) {
  if (value === undefined || !Number.isSafeInteger(value) || value < 0) throw new Error("Invalid refresh revision.");
  return value;
}

export default function ModuleVersionCheck({ path, selected, lastRevision, versionEdits, onView, onRefresh }: Props) {
  const [checking, setChecking] = useState(false);
  const [result, setResult] = useState<CheckResult>();
  // A user can change version or submodule while the background worker reads the repository.
  const applyRefresh = useEffectEvent(onRefresh);

  useEffect(() => {
    if (!checking) return;
    const request = new AbortController();
    const { signal } = request;
    const config = { signal, timeout: 10_000, auxClass: "module-refresh" };
    let timer: number;
    const deadline = window.setTimeout(
      () => finish({ message: "The check may still be running. Try again in a moment." }),
      90_000
    );

    function stop() {
      request.abort();
      window.clearTimeout(timer);
      window.clearTimeout(deadline);
    }

    function finish(result: CheckResult) {
      stop();
      setResult(result);
      setChecking(false);
    }

    const readRevision = async () => {
      const { data } = await axiosAuxiliary.get<{ data: { attributes: { refreshRevision: number } } }>(
        `${path}?fields[module]=refreshRevision`,
        config
      );
      return revision(data.data.attributes.refreshRevision);
    };

    async function check() {
      const queued = await axiosAuxiliary.post<{ refreshRevision: number }>(
        apiUrl(`/module/v1/${path}/sync`),
        undefined,
        config
      );
      if (signal.aborted) return;
      // Only the API can read the baseline while invalidating the preceding lease. An
      // older replica can still accept the request without returning a revision.
      const baseline = queued.data?.refreshRevision;
      if (!Number.isSafeInteger(baseline) || baseline < 0) {
        finish({ message: QUEUED });
        return;
      }
      const before = Math.max(revision(lastRevision ?? 0), baseline);
      for (let delay = 2_000; !signal.aborted; delay = Math.min(delay * 2, 10_000)) {
        await new Promise<void>((resolve) => {
          timer = window.setTimeout(resolve, delay);
        });
        if (signal.aborted) return;
        const completed = await readRevision();
        if (signal.aborted || completed <= before) continue;

        // A status save can make this snapshot stale. Read it again on the next poll
        // without interrupting the running check or sending another sync request.
        const edits = versionEdits.current;
        const data = await readModuleDocument(axiosAuxiliary, path, config, "refresh");
        if (signal.aborted) return;
        if (edits !== versionEdits.current) continue;
        // A replica may reject preview fields before reporting that it has no revision.
        if (data.features.sync !== "revision") {
          finish({ message: QUEUED });
          return;
        }
        if (revision(data.data.attributes.refreshRevision) < completed) throw new Error("Version data is out of date.");
        finish(applyRefresh(data));
        return;
      }
    }

    check().catch((error) => {
      if (signal.aborted) return;
      if (unsupportedModuleFields(error).includes("refreshRevision")) {
        finish({ message: QUEUED });
        return;
      }
      finish({ failed: true, message: "Could not check versions. " + getErrorMessage(error) });
    });
    return stop;
  }, [checking, path, lastRevision, versionEdits]);

  const label = checking ? "Checking versions…" : "Check for new versions";
  const version = result?.version;
  return (
    <>
      <Button
        type="link"
        size="small"
        className="registry-rail-action"
        loading={checking}
        disabled={checking}
        aria-busy={checking}
        aria-label={label}
        onClick={() => {
          setResult(undefined);
          setChecking(true);
        }}
      >
        {label}
      </Button>
      <span role="status">
        {checking && <span className="registry-checking-sr">Checking for new module versions.</span>}
        {result && <Typography.Text type={result.failed ? "danger" : "secondary"}>{result.message}</Typography.Text>}
      </span>
      {version && version !== selected && (
        <Button type="link" size="small" className="registry-rail-action" onClick={() => onView(version)}>
          View {version}
        </Button>
      )}
    </>
  );
}

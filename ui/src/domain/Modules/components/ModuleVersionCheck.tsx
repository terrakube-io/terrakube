import { Button, Typography } from "antd";
import { useEffect, useEffectEvent, useState } from "react";
import { axiosAuxiliary, getErrorMessage } from "../../../config/axiosConfig";
import { apiUrl } from "../../../config/apiUrls";
import type { ModuleModel, ModuleVersionAttributes, VcsType } from "../../types";

export type ModuleDocument = {
  data: ModuleModel;
  included?: (
    | { type: "vcs"; attributes: { vcsType: VcsType } }
    | { type: "module_version"; id: string; attributes: ModuleVersionAttributes }
  )[];
};

export type CheckResult = { message: string; failed?: boolean; version?: string };

type Props = {
  path: string;
  selected: string;
  lastChecked?: string | null;
  onView: (version: string) => void;
  onRefresh: (document: ModuleDocument) => CheckResult;
};

function checkedAt(value?: string | null) {
  if (!value) return 0;
  const time = Date.parse(value);
  if (!Number.isFinite(time)) throw new Error("Invalid refresh time.");
  return time;
}

export default function ModuleVersionCheck({ path, selected, lastChecked, onView, onRefresh }: Props) {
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

    const lastRefresh = async () => {
      const { data } = await axiosAuxiliary.get<{ data: { attributes: { lastRefresh: string | null } } }>(
        `${path}?fields[module]=lastRefresh`,
        config
      );
      return checkedAt(data.data.attributes.lastRefresh);
    };

    async function check() {
      const queued = await axiosAuxiliary.post<{ lastRefreshEpochMillis: number }>(
        apiUrl(`/module/v1/${path}/sync`),
        undefined,
        config
      );
      if (signal.aborted) return;
      // Only the API can read the baseline while invalidating the preceding lease. An
      // older replica can still accept the request without returning a completion time.
      const baseline = queued.data?.lastRefreshEpochMillis;
      if (!Number.isSafeInteger(baseline) || baseline < 0) {
        finish({ message: "Version check queued. Reload the page in a moment to see the result." });
        return;
      }
      const before = Math.max(checkedAt(lastChecked), baseline);
      for (let delay = 2_000; !signal.aborted; delay = Math.min(delay * 2, 10_000)) {
        await new Promise<void>((resolve) => {
          timer = window.setTimeout(resolve, delay);
        });
        if (signal.aborted) return;
        const completed = await lastRefresh();
        if (signal.aborted || completed <= before) continue;

        const { data } = await axiosAuxiliary.get<ModuleDocument>(`${path}?include=vcs,version`, config);
        if (signal.aborted) return;
        if (checkedAt(data.data.attributes.lastRefresh) < completed) throw new Error("Version data is out of date.");
        finish(applyRefresh(data));
        return;
      }
    }

    check().catch((error) => {
      if (signal.aborted) return;
      finish({ failed: true, message: "Could not check versions. " + getErrorMessage(error) });
    });
    return stop;
  }, [checking, path, lastChecked]);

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

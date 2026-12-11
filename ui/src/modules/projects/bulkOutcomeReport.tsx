import { Button, message, notification } from "antd";
import type { BulkOutcome } from "./bulkWorkspaceActions";

const NAMES_SHOWN = 5;

/** The first few names, then how many more: a bulk action can reach hundreds of workspaces. */
export function nameList(names: string[]): string {
  if (names.length <= NAMES_SHOWN) return names.join(", ");
  return `${names.slice(0, NAMES_SHOWN).join(", ")} and ${names.length - NAMES_SHOWN} more`;
}

export function reportBulkOutcome(
  verb: string,
  outcome: BulkOutcome,
  nameOf: (id: string) => string,
  undo?: () => void,
  /** Whether the workspaces that failed are left ticked in a list. A dialog that closes leaves nothing ticked. */
  keepsSelection = true
) {
  const done = outcome.succeeded.length;
  if (outcome.failed.length === 0) {
    const text = `${verb} ${done} workspace${done === 1 ? "" : "s"}`;
    if (!undo) {
      message.success(text);
      return;
    }
    const key = `bulk-undo-${verb}`;
    message.success({
      key,
      // Long enough to read, and antd keeps a toast open while the pointer is on it.
      duration: 12,
      content: (
        <span>
          {text}.{" "}
          <Button
            type="link"
            size="small"
            onClick={() => {
              message.destroy(key);
              undo();
            }}
          >
            Undo
          </Button>
        </span>
      ),
    });
    return;
  }
  // A failure stays until someone closes it: it says which workspaces and why, and what can still be undone.
  const failedNames = nameList(outcome.failed.map((each) => nameOf(each.id)));
  const key = `bulk-failure-${verb}`;
  notification.warning({
    key,
    duration: 0,
    title: `${verb} ${done}, ${outcome.failed.length} failed`,
    description: `${failedNames}: ${outcome.failed[0].reason}.${keepsSelection ? " The ones that failed are still selected." : ""}`,
    ...(undo && done > 0
      ? {
          actions: (
            <Button
              type="link"
              size="small"
              onClick={() => {
                notification.destroy(key);
                undo();
              }}
            >
              Undo the {done} that worked
            </Button>
          ),
        }
      : {}),
  });
}

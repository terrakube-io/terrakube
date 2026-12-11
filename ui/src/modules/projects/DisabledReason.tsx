import { Tooltip } from "antd";
import { cloneElement, useId } from "react";
import type { ReactElement } from "react";

type Props = {
  disabled: boolean;
  /** Plain words for what is missing, for example "You need Manage Workspaces to create projects." */
  reason: string;
  /** One control that passes `id` on to a DOM node (an antd `Button` does). A wrapper that drops `id` loses the name. */
  children: ReactElement<{ id?: string }>;
};

/**
 * Explains a disabled control. A button that is greyed out with no explanation sends people to ask someone, so the
 * reason is shown on hover and focus. Enabled controls are returned untouched.
 */
export default function DisabledReason({ disabled, reason, children }: Props) {
  const generated = useId();
  const reasonId = `${generated}-reason`;
  if (!disabled) return children;
  // The group is named by the control and then the reason ("New project, You need ..."), so the control keeps its name.
  const controlId: string = children.props.id ?? `${generated}-control`;
  return (
    <Tooltip title={reason} trigger={["hover", "focus"]}>
      {/* The wrapper takes the hover, because browsers send no pointer events from a disabled button, and the focus,
          so the reason is reachable without a pointer. */}
      {/* eslint-disable-next-line jsx-a11y/no-noninteractive-tabindex */}
      <span className="disabled-reason" role="group" tabIndex={0} aria-labelledby={`${controlId} ${reasonId}`}>
        {cloneElement(children, { id: controlId })}
        <span id={reasonId} hidden>
          {reason}
        </span>
      </span>
    </Tooltip>
  );
}

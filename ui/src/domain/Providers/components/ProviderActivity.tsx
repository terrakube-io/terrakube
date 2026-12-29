import { Button, Tooltip, Typography } from "antd";
import { useEffect, useState } from "react";
import { getErrorMessage } from "@/config/axiosConfig";
import { formatDateTimeWithZone, relativeTime } from "@/modules/utils/dates";
import { listPublishEvents } from "../providerService";
import { ProviderPublishEventModel } from "../types";

type Props = {
  orgId: string;
  providerName: string;
  // Changes whenever the page changed something, so the list is read again.
  refreshKey: number;
};

const SHOWN = 10;

function describe({ action, versionNumber, detail }: ProviderPublishEventModel["attributes"]): string {
  const version = versionNumber ? ` ${versionNumber}` : "";
  switch (action) {
    case "provider_created":
      return "created the provider";
    case "provider_deleted":
      return "deleted the provider";
    case "version_verified":
      return `verified version${version}${detail ? ` (${detail})` : ""}`;
    case "platform_published":
      return `published platform ${detail ?? ""} of version${version}`;
    case "platform_deleted":
      return `deleted platform ${detail ?? ""} of version${version}`;
    case "version_deleted":
      return `deleted version${version}`;
    case "documentation_published":
      return `published the documentation of version${version}${detail ? ` (${detail})` : ""}`;
    case "documentation_deleted":
      return `deleted the documentation of version${version}`;
    case "signing_key_added":
      return `added signing key ${detail ?? ""}`;
    case "signing_key_deleted":
      return `deleted signing key ${detail ?? ""}`;
    default:
      return action;
  }
}

/** Who published, verified, or deleted what, newest first. */
export default function ProviderActivity({ orgId, providerName, refreshKey }: Props) {
  const [events, setEvents] = useState<ProviderPublishEventModel[]>();
  const [error, setError] = useState<string>();
  const [showAll, setShowAll] = useState(false);

  useEffect(() => {
    let current = true;
    listPublishEvents(orgId, providerName)
      .then((list) => {
        if (!current) return;
        setError(undefined);
        setEvents(list);
      })
      .catch((err) => current && setError(getErrorMessage(err)));
    return () => {
      current = false;
    };
  }, [orgId, providerName, refreshKey]);

  if (error) return <Typography.Text type="secondary">Could not load the activity: {error}</Typography.Text>;
  if (!events) return null;
  if (events.length === 0) return <Typography.Text type="secondary">Nothing has been published yet.</Typography.Text>;

  const shown = showAll ? events : events.slice(0, SHOWN);
  return (
    <>
      <ul className="hosted-activity" aria-label="Activity">
        {shown.map(({ id, attributes }) => (
          <li key={id}>
            <span>
              <strong>{attributes.actor || "Someone"}</strong> {describe(attributes)}
            </span>
            {attributes.createdDate && (
              <Tooltip title={formatDateTimeWithZone(attributes.createdDate)}>
                <time dateTime={attributes.createdDate} className="hosted-activity-time">
                  {relativeTime(attributes.createdDate)}
                </time>
              </Tooltip>
            )}
          </li>
        ))}
      </ul>
      {events.length > SHOWN && (
        <Button type="link" className="hosted-activity-more" onClick={() => setShowAll((all) => !all)}>
          {showAll ? "Show less" : `Show all ${events.length} events`}
        </Button>
      )}
    </>
  );
}

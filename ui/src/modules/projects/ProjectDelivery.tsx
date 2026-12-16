import { Button, Card, Popover, Skeleton, Typography } from "antd";
import { InfoCircleOutlined } from "@ant-design/icons";
import { useEffect, useState } from "react";
import "@/components/display/OverviewCards/OverviewCards.css";
import { formatSpan } from "./deliveryStats";
import projectService from "./projectService";
import type { DeliveryWithPrevious } from "./projectSummaryService";

const DAYS = 30;

// What each number counts. One button opens all four, so a figure does not take a tab stop of its own.
const DEFINITIONS: [string, string][] = [
  ["Runs", "Runs started in this time."],
  ["Succeeded", "Of the runs that finished. Runs a person rejected or cancelled are left out."],
  ["Median run start to approval", "From a run starting to someone approving it, so it includes the plan."],
  ["Median run time", "From a run starting to it finishing, so it includes any wait for approval."],
];

function Figure({ value, label, before }: { value: string; label: string; before?: string }) {
  return (
    <div className="overview-figure">
      <div className="overview-figure-number">{value}</div>
      <Typography.Text type="secondary">{label}</Typography.Text>
      {before !== undefined && (
        <div>
          <Typography.Text type="secondary" className="overview-figure-before">
            {`Previous ${DAYS} days: ${before}`}
          </Typography.Text>
        </div>
      )}
    </div>
  );
}

/** Four numbers about how a project's runs went lately, with where each comes from a hover away. */
export default function ProjectDelivery({ orgid, projectId }: { orgid: string; projectId: string }) {
  const [state, setState] = useState<{ delivery?: DeliveryWithPrevious; failed?: boolean } | null>(null);

  useEffect(() => {
    let alive = true;
    setState(null);
    projectService
      .getDelivery(orgid, projectId, DAYS)
      .then((response) => {
        if (alive) setState(response.isError ? { failed: true } : { delivery: response.data });
      })
      .catch(() => alive && setState({ failed: true }));
    return () => {
      alive = false;
    };
  }, [orgid, projectId]);

  const delivery = state?.delivery;
  return (
    <Card className="overview-card" role="region" aria-label="Delivery">
      <div className="overview-card-head">
        <h3 className="overview-card-title">{`Delivery, last ${DAYS} days`}</h3>
        <Popover
          title="How these are counted"
          trigger="click"
          content={
            <dl className="project-delivery-definitions">
              {DEFINITIONS.map(([term, text]) => (
                <div key={term}>
                  <dt>{term}</dt>
                  <dd>{text}</dd>
                </div>
              ))}
            </dl>
          }
        >
          <Button type="text" size="small" icon={<InfoCircleOutlined />} aria-label="How these numbers are counted" />
        </Popover>
      </div>
      {state === null && <Skeleton active paragraph={{ rows: 1 }} />}
      {state?.failed && <Typography.Text type="secondary">Not available right now.</Typography.Text>}
      {delivery && delivery.runs === 0 && (
        <Typography.Text type="secondary">
          No runs in this time.
          {delivery.previous && delivery.previous.runs > 0 && ` Previous ${DAYS} days: ${delivery.previous.runs}.`}
        </Typography.Text>
      )}
      {delivery && delivery.runs > 0 && (
        <>
          <div className="overview-figures">
            <Figure
              value={delivery.partial ? `${delivery.runs}+` : String(delivery.runs)}
              label="Runs"
              before={delivery.previous ? String(delivery.previous.runs) : undefined}
            />
            <Figure
              value={delivery.succeededPercent === null ? "-" : `${delivery.succeededPercent}%`}
              label="Succeeded"
              before={
                delivery.previous
                  ? delivery.previous.succeededPercent === null
                    ? "-"
                    : `${delivery.previous.succeededPercent}%`
                  : undefined
              }
            />
            <Figure
              value={formatSpan(delivery.medianApproveMs)}
              label="Median run start to approval"
              before={delivery.previous ? formatSpan(delivery.previous.medianApproveMs) : undefined}
            />
            <Figure
              value={formatSpan(delivery.medianRunMs)}
              label="Median run time"
              before={delivery.previous ? formatSpan(delivery.previous.medianRunMs) : undefined}
            />
          </div>
          {delivery.partial && (
            <Typography.Text type="secondary" className="project-overview-meta">
              Based on the latest runs only: there were more than could be read, so the count is at least this.
            </Typography.Text>
          )}
        </>
      )}
    </Card>
  );
}

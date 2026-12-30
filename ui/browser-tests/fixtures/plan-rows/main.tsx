import { createRoot } from "react-dom/client";
import { StructuredPlanOutput } from "@/domain/Jobs/StructuredPlanOutput";
import { navigateToResource } from "@/domain/Jobs/resourceNavigation";
import type { PlanChange } from "@/domain/Jobs/structuredPlan";

// Renders the real plan view with a large plan inside one of two run-page-like layouts:
//   ?layout=page   - the plan sits in normal flow and the page itself scrolls
//   ?layout=nested - the plan sits in a fixed-height overflow:auto panel on a page that also scrolls
const params = new URLSearchParams(window.location.search);
const layout = params.get("layout") ?? "page";
const count = Number(params.get("rows") ?? 12_000);

const changes: PlanChange[] = Array.from({ length: count }, (_, i) => ({
  address: `null_resource.item[${i}]`,
  resourceType: "null_resource",
  resourceName: "item",
  action: "create",
  actions: ["create"],
  after: { index: i, triggers: { id: `trigger-${i}` } },
}));

declare global {
  interface Window {
    navigateToResource: typeof navigateToResource;
  }
}
window.navigateToResource = navigateToResource;

const plan = <StructuredPlanOutput changes={changes} />;

createRoot(document.getElementById("root")!).render(
  <div>
    <header style={{ height: 200 }}>Run header</header>
    {layout === "nested" ? (
      <>
        <div data-testid="scroll-panel" style={{ height: 600, overflowY: "auto" }}>
          {plan}
        </div>
        <footer style={{ height: 1500 }}>Below the panel</footer>
      </>
    ) : (
      plan
    )}
  </div>
);

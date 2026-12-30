import { act, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import type { ReactElement } from "react";
import { createMemoryRouter, RouterProvider, useParams } from "react-router-dom";
import axiosInstance from "@/config/axiosConfig";
import { CreateJob } from "@/domain/Jobs/Create";
import { workspacePage, workspaceTabsPage } from "@/domain/Home/pageKey";
import type { Workspace } from "@/domain/types";
import { WorkspaceAdvanced } from "@/domain/Workspaces/Settings/Advanced";
import { WorkspaceDriftDetection } from "@/domain/Workspaces/Settings/DriftDetection";
import { WorkspacePolicies } from "@/domain/Workspaces/Settings/Policies";
import WorkspaceDrift from "@/modules/workspaces/components/WorkspaceDrift";
import { triggerDriftCheck } from "@/modules/workspaces/driftService";
import WorkspaceTabs from "../WorkspaceTabs";

jest.mock("@/config/axiosConfig", () => ({
  __esModule: true,
  default: { get: jest.fn(), post: jest.fn(), patch: jest.fn() },
  axiosClient: { get: jest.fn() },
  getErrorMessage: () => "Error",
}));
jest.mock("@/domain/Workspaces/Workspaces", () => ({ genericHeader: {} }));
jest.mock("@/modules/permissions/useOrgPermissions", () => ({
  useOrgPermissions: () => ({ permissions: { manageWorkspace: true }, loading: false }),
}));
jest.mock("@/modules/workspaces/driftService", () => ({
  ...jest.requireActual("@/modules/workspaces/driftService"),
  listDriftChecks: () => Promise.resolve({ isError: false, data: [] }),
  triggerDriftCheck: jest.fn(),
}));

// jsdom has no fetch Request, which the data router builds on every navigation.
if (typeof globalThis.Request === "undefined") {
  globalThis.Request = class {
    signal: AbortSignal;
    method = "GET";
    constructor(
      public url: string,
      init?: { signal?: AbortSignal }
    ) {
      this.signal = init?.signal ?? new AbortController().signal;
    }
  } as unknown as typeof Request;
}

const list = "/organizations/org-1/workspaces";
const wsA = `${list}/ws-a`;
const wsB = `${list}/ws-b`;
const run = `${wsA}/runs/9`;

const workspace = {
  id: "ws-a",
  attributes: {
    name: "networking",
    executionMode: "remote",
    locked: false,
    lastJobStatus: "completed",
    driftDetectionEnabled: true,
    driftScheduleMode: "NIGHTLY_BATCH",
    driftTimezone: "UTC",
  },
  relationships: { organization: { data: { id: "org-1", type: "organization" } } },
} as unknown as Workspace;

const click = (name: string | RegExp) => {
  fireEvent.click(screen.getByRole("button", { name }));
};
const post = axiosInstance.post as jest.Mock;
const patch = axiosInstance.patch as jest.Mock;
const drift = triggerDriftCheck as jest.Mock;

type Case = {
  name: string;
  element: ReactElement;
  /** The request the page navigates after, and what it answers. */
  request: jest.Mock;
  response: unknown;
  start: () => void | Promise<void>;
  target: string;
};

const cases: Case[] = [
  {
    name: "a new run",
    element: <CreateJob organizationId="org-1" workspaceId="ws-a" changeJob={jest.fn()} />,
    request: post,
    response: { data: { data: { id: "9" } } },
    start: async () => {
      await waitFor(() => expect(screen.getByRole("button", { name: /run now/i })).toBeEnabled());
      click(/run now/i);
      fireEvent.click(await screen.findByRole("button", { name: /^start/i }));
    },
    target: run,
  },
  {
    name: "a policy evaluation",
    element: <WorkspacePolicies workspace={workspace} manageWorkspace planJob />,
    request: post,
    response: { data: { jobId: "9" } },
    start: () => click(/evaluate policies now/i),
    target: run,
  },
  {
    name: "a drift check from the drift settings",
    element: <WorkspaceDriftDetection workspace={workspace} manageWorkspace planJob />,
    request: drift,
    response: { jobId: "9" },
    start: () => click(/check for drift now/i),
    target: run,
  },
  {
    name: "a drift check from the overview",
    element: <WorkspaceDrift orgId="org-1" workspace={workspace} runLink={(id) => ({ to: id })} canCheckDrift />,
    request: drift,
    response: { jobId: "9" },
    start: () => click("Check now"),
    target: run,
  },
  {
    name: "deleting the workspace",
    element: <WorkspaceAdvanced workspace={workspace} manageWorkspace />,
    request: patch,
    response: { status: 204 },
    start: () => {
      click("Delete this workspace");
      fireEvent.change(screen.getByLabelText("Type the name to confirm"), { target: { value: "networking" } });
      fireEvent.click(screen.getAllByRole("button", { name: "Delete this workspace" }).pop()!);
    },
    target: list,
  },
];

const Page = () => <p>{`page of ${useParams().id}`}</p>;

function setup(element: ReactElement) {
  const router = createMemoryRouter(
    [
      {
        path: "/organizations/:orgid/workspaces/*",
        element: (
          <WorkspaceTabs
            routes={[
              { path: "", element: <p>workspace list</p> },
              { path: "ws-a", element, handle: workspacePage },
              { path: ":id/*", element: <Page />, handle: workspacePage },
            ]}
            setWorkspaceManageState={jest.fn()}
          />
        ),
        handle: workspaceTabsPage,
      },
      { path: "/inbox", element: <p>inbox</p> },
    ],
    { initialEntries: [wsA] }
  );
  render(<RouterProvider router={router} />);
  return {
    go: (to: string | number) => act(() => router.navigate(to as string)),
    url: () => router.state.location.pathname,
  };
}

const visible = () => screen.getByRole("tabpanel");

describe.each(cases)("navigation after $name", ({ element, request, response, start, target }) => {
  let finish: () => Promise<void>;

  beforeEach(() => {
    sessionStorage.clear();
    jest.clearAllMocks();
    (axiosInstance.get as jest.Mock).mockImplementation((url: string) =>
      Promise.resolve({
        data: {
          data: url.endsWith("/template")
            ? [{ id: "t-1", attributes: { name: "Plan", description: "Plan only" } }]
            : url.endsWith("/workspace/ws-a")
              ? { attributes: { branch: "main", defaultTemplate: "t-1" } }
              : [],
        },
      })
    );
    let resolve: (value: unknown) => void;
    const pending = new Promise((done) => (resolve = done));
    request.mockReturnValue(pending);
    finish = () =>
      act(async () => {
        resolve(response);
        await new Promise((done) => setTimeout(done, 0));
      });
  });

  const startInA = async () => {
    const view = setup(element);
    await act(async () => {});
    await start();
    await waitFor(() => expect(request).toHaveBeenCalled());
    return view;
  };
  const switchToB = async (go: (to: string) => Promise<void>) => {
    fireEvent.click(screen.getByRole("button", { name: /add tab/i }));
    await go(wsB);
    expect(await within(visible()).findByText("page of ws-b")).toBeInTheDocument();
  };

  it("opens in the tab that started it, on screen", async () => {
    const { url } = await startInA();
    await finish();
    await waitFor(() => expect(url()).toBe(target));
  });

  it("stays in the tab that started it when another one is on screen", async () => {
    const { go, url } = await startInA();
    await switchToB(go);

    await finish();

    expect(url()).toBe(wsB);
    expect(within(visible()).getByText("page of ws-b")).toBeInTheDocument();

    // The first tab moved on: it shows the new page, and Back returns to the second tab.
    fireEvent.click(screen.getAllByRole("tab")[0]);
    await waitFor(() => expect(url()).toBe(target));
    await go(-1);
    expect(await within(visible()).findByText("page of ws-b")).toBeInTheDocument();
  });

  it("is ignored once the tab is closed", async () => {
    const { go, url } = await startInA();
    await switchToB(go);
    fireEvent.click(screen.getAllByRole("button", { name: /remove/i })[0]);
    expect(screen.getAllByRole("tab")).toHaveLength(1);

    await finish();

    expect(url()).toBe(wsB);
    expect(within(visible()).getByText("page of ws-b")).toBeInTheDocument();
  });

  it("is ignored once the person left the Workspaces section", async () => {
    const { go, url } = await startInA();
    await go("/inbox");
    await finish();
    expect(url()).toBe("/inbox");
  });

  it("keeps the other tab's page when Back reaches the page the request started from", async () => {
    const { go, url } = await startInA();
    fireEvent.click(screen.getByRole("button", { name: /add tab/i }));
    await finish();
    expect(url()).toBe(list);

    await go(-1);

    expect(url()).toBe(wsA);
    expect(screen.getAllByRole("tab")[0]).toHaveAttribute("aria-selected", "true");
    fireEvent.click(screen.getAllByRole("tab")[1]);
    expect(await within(visible()).findByText("workspace list")).toBeInTheDocument();
  });
});

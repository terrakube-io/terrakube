import { act, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { useEffect } from "react";
import { createMemoryRouter, Outlet, RouterProvider, useLocation, useParams, type RouteObject } from "react-router-dom";
import { workspacePage, workspaceTabsPage } from "@/domain/Home/pageKey";
import WorkspaceTabs from "../WorkspaceTabs";
import { useWorkspaceTab } from "../WorkspaceTabContext";
import { MAX_WORKSPACE_TABS } from "../workspaceTabsStore";

// jsdom has no fetch Request, which the data router builds on every navigation. These routes have no
// loaders, so the router only reads the URL and the abort signal.
if (typeof globalThis.Request === "undefined") {
  globalThis.Request = class {
    url: string;
    signal: AbortSignal;
    method = "GET";
    constructor(url: string, init?: { signal?: AbortSignal }) {
      this.url = url;
      this.signal = init?.signal ?? new AbortController().signal;
    }
  } as unknown as typeof Request;
}

let mounts: Record<string, number> = {};

const ListPage = () => {
  const tab = useWorkspaceTab();
  useEffect(() => tab?.setTitle("Workspaces"), [tab]);
  return <p>workspace list</p>;
};

const WorkspacePage = ({ section }: { section: string }) => {
  const { id } = useParams();
  const { pathname } = useLocation();
  const tab = useWorkspaceTab();
  useEffect(() => {
    mounts[id!] = (mounts[id!] ?? 0) + 1;
  }, [id]);
  useEffect(() => tab?.setTitle(`workspace ${id}`), [tab, id]);
  useEffect(() => tab?.setManageState(id === "ws-a"), [tab, id]);
  return <p>{`${section} ${pathname}`}</p>;
};

// A page that has not loaded its workspace yet, like the workspace page before its fetch returns.
const LoadingPage = () => {
  const tab = useWorkspaceTab();
  useEffect(() => tab?.setTitle("..."), [tab]);
  return <p>loading</p>;
};

const tabRoutes: RouteObject[] = [
  { path: "", element: <ListPage /> },
  { path: ":id/loading", element: <LoadingPage />, handle: workspacePage },
  { path: ":id", element: <WorkspacePage section="overview" />, handle: workspacePage },
  { path: ":id/runs", element: <WorkspacePage section="runs" />, handle: workspacePage },
];

const list = "/organizations/org-1/workspaces";
const wsA = `${list}/ws-a`;
const wsB = `${list}/ws-b`;
const setManageState = jest.fn();

function setup(initial: string) {
  const router = createMemoryRouter(
    [
      {
        path: "/",
        element: <Outlet />,
        children: [
          {
            path: "/organizations/:orgid/workspaces/*",
            element: <WorkspaceTabs routes={tabRoutes} setWorkspaceManageState={setManageState} />,
            handle: workspaceTabsPage,
          },
          { path: "/inbox", element: <p>inbox</p> },
        ],
      },
    ],
    { initialEntries: [initial] }
  );
  const view = render(
    <div className="app-content-scroll" data-testid="scroller">
      <RouterProvider router={router} />
    </div>
  );
  return {
    router,
    unmount: view.unmount,
    go: (path: string) => act(() => router.navigate(path)),
    back: () => act(() => router.navigate(-1)),
    url: () => router.state.location.pathname,
  };
}

const tab = (name: string) => screen.getByRole("tab", { name });
const tabNames = () => screen.getAllByRole("tab").map((item) => item.textContent);
// antd puts a tab's close button next to the tab, in the same item.
const closeButton = (name: string) => within(tab(name).parentElement!).queryByRole("button", { name: /remove/i });
const visible = () => screen.getByRole("tabpanel");

describe("WorkspaceTabs", () => {
  beforeEach(() => {
    mounts = {};
    sessionStorage.clear();
    setManageState.mockClear();
  });

  it("opens on the page in the URL, and a new tab opens on the workspace list", async () => {
    const { url } = setup(wsA);
    expect(await screen.findByText(`overview ${wsA}`)).toBeInTheDocument();
    expect(tab("workspace ws-a")).toBeInTheDocument();

    fireEvent.click(screen.getByRole("button", { name: /add tab/i }));

    expect(await within(visible()).findByText("workspace list")).toBeInTheDocument();
    expect(url()).toBe(list);
    expect(screen.getAllByRole("tab")).toHaveLength(2);
  });

  it("keeps a tab's page mounted while another tab is shown, and puts its URL back", async () => {
    const { go, url } = setup(`${wsA}/runs`);
    await screen.findByText(`runs ${wsA}/runs`);

    fireEvent.click(screen.getByRole("button", { name: /add tab/i }));
    await go(wsB);
    expect(await within(visible()).findByText(`overview ${wsB}`)).toBeInTheDocument();

    fireEvent.click(tab("workspace ws-a"));

    expect(await within(visible()).findByText(`runs ${wsA}/runs`)).toBeInTheDocument();
    expect(url()).toBe(`${wsA}/runs`);
    expect(mounts).toEqual({ "ws-a": 1, "ws-b": 1 });
  });

  it("moves only the tab on screen when the URL changes", async () => {
    const { go } = setup(wsA);
    await screen.findByText(`overview ${wsA}`);
    fireEvent.click(screen.getByRole("button", { name: /add tab/i }));

    await go(wsB);

    expect(await screen.findByText(`overview ${wsA}`)).toBeInTheDocument();
    expect(within(visible()).getByText(`overview ${wsB}`)).toBeInTheDocument();
  });

  it("shows the next tab when the one on screen closes, and never closes the last one", async () => {
    const { go, url } = setup(wsA);
    await screen.findByText(`overview ${wsA}`);
    fireEvent.click(screen.getByRole("button", { name: /add tab/i }));
    await go(wsB);
    await within(visible()).findByText(`overview ${wsB}`);

    fireEvent.click(closeButton("workspace ws-b")!);

    expect(await within(visible()).findByText(`overview ${wsA}`)).toBeInTheDocument();
    expect(url()).toBe(wsA);
    expect(closeButton("workspace ws-a")).not.toBeInTheDocument();
  });

  it("restores the organization's tabs when the section opens again", async () => {
    const first = setup(wsA);
    await screen.findByText(`overview ${wsA}`);
    fireEvent.click(screen.getByRole("button", { name: /add tab/i }));
    await first.go(wsB);
    await within(visible()).findByText(`overview ${wsB}`);
    first.unmount();

    setup(list);

    expect(await within(visible()).findByText("workspace list")).toBeInTheDocument();
    expect(screen.getAllByRole("tab")).toHaveLength(2);
    expect(tab("workspace ws-a")).toBeInTheDocument();
  });

  it("tells the sidebar what the person can do in the workspace on screen", async () => {
    const { go } = setup(wsA);
    await screen.findByText(`overview ${wsA}`);
    expect(setManageState).toHaveBeenLastCalledWith(true);

    fireEvent.click(screen.getByRole("button", { name: /add tab/i }));
    await go(wsB);
    await within(visible()).findByText(`overview ${wsB}`);
    expect(setManageState).toHaveBeenLastCalledWith(false);

    fireEvent.click(tab("workspace ws-a"));
    await within(visible()).findByText(`overview ${wsA}`);
    expect(setManageState).toHaveBeenLastCalledWith(true);
  });

  it("goes back to the tab that was on screen instead of copying it into the current one", async () => {
    const { go, back, url } = setup(wsA);
    await screen.findByText(`overview ${wsA}`);
    fireEvent.click(screen.getByRole("button", { name: /add tab/i }));
    await go(wsB);
    await within(visible()).findByText(`overview ${wsB}`);
    fireEvent.click(tab("workspace ws-a"));
    await within(visible()).findByText(`overview ${wsA}`);

    await back();

    expect(await within(visible()).findByText(`overview ${wsB}`)).toBeInTheDocument();
    expect(url()).toBe(wsB);
    expect(tabNames()).toEqual(["workspace ws-a", "workspace ws-b"]);

    // Further back moves the tab on screen through its own pages.
    await back();
    expect(await within(visible()).findByText("workspace list")).toBeInTheDocument();
    expect(tabNames()).toEqual(["workspace ws-a", "Workspaces"]);
  });

  it("goes back to the first tab when both tabs show the same page", async () => {
    const { go, back, url } = setup(wsA);
    await go(list);
    await within(visible()).findByText("workspace list");
    fireEvent.click(screen.getByRole("button", { name: /add tab/i }));
    await waitFor(() => expect(screen.getAllByRole("tab")[1]).toHaveAttribute("aria-selected", "true"));

    await back();

    expect(url()).toBe(list);
    expect(screen.getAllByRole("tab")[0]).toHaveAttribute("aria-selected", "true");
  });

  it("keeps the active tab after a reload when another one shows the same page", async () => {
    const first = setup(list);
    await screen.findByText("workspace list");
    fireEvent.click(screen.getByRole("button", { name: /add tab/i }));
    await waitFor(() => expect(screen.getAllByRole("tab")[1]).toHaveAttribute("aria-selected", "true"));
    first.unmount();

    setup(list);

    await within(visible()).findByText("workspace list");
    expect(screen.getAllByRole("tab")[1]).toHaveAttribute("aria-selected", "true");
    const saved = JSON.parse(sessionStorage.getItem("terrakube.workspaceTabs.org-1")!);
    expect(saved.activeKey).toBe(saved.tabs[1].key);
  });

  it("returns to where each tab was scrolled, and opens a new one at the top", async () => {
    setup(wsA);
    await screen.findByText(`overview ${wsA}`);
    const scroller = screen.getByTestId("scroller");
    // Like a browser: only the workspace page is long enough to scroll, and only once antd shows it.
    let top = 0;
    Object.defineProperty(scroller, "scrollTop", {
      get: () => top,
      set: (value: number) => {
        const page = screen.getByRole("tabpanel");
        const tall = page.textContent?.startsWith("overview") && !page.classList.contains("ant-tabs-content-hidden");
        top = tall ? value : 0;
      },
    });
    scroller.scrollTop = 1500;
    fireEvent.scroll(scroller);

    fireEvent.click(screen.getByRole("button", { name: /add tab/i }));
    await within(visible()).findByText("workspace list");
    expect(scroller.scrollTop).toBe(0);

    fireEvent.click(tab("workspace ws-a"));
    await within(visible()).findByText(`overview ${wsA}`);
    expect(scroller.scrollTop).toBe(1500);
  });

  it("closes the oldest tab, but not the one being left, when a new tab would pass the cap", async () => {
    const tabs = Array.from({ length: MAX_WORKSPACE_TABS }, (_, i) => ({
      key: `t${i}`,
      path: `${list}/ws-${i}`,
      title: `workspace ws-${i}`,
    }));
    sessionStorage.setItem("terrakube.workspaceTabs.org-1", JSON.stringify({ tabs, activeKey: "t0" }));
    setup(`${list}/ws-0`);
    await within(visible()).findByText(`overview ${list}/ws-0`);

    fireEvent.click(screen.getByRole("button", { name: /add tab/i }));

    expect(await within(visible()).findByText("workspace list")).toBeInTheDocument();
    expect(tabNames()).toEqual(["workspace ws-0", ...tabs.slice(2).map((item) => item.title), "Workspaces"]);
  });

  it("keeps a restored tab's name while its page is still loading", async () => {
    sessionStorage.setItem(
      "terrakube.workspaceTabs.org-1",
      JSON.stringify({
        tabs: [
          { key: "a", path: wsA, title: "workspace ws-a" },
          { key: "b", path: `${wsB}/loading`, title: "workspace ws-b" },
        ],
        activeKey: "b",
      })
    );

    setup(`${wsB}/loading`);

    expect(await within(visible()).findByText("loading")).toBeInTheDocument();
    expect(tabNames()).toEqual(["workspace ws-a", "workspace ws-b"]);
  });

  it("clears the old workspace's name when the tab moves to a workspace that does not load", async () => {
    const { go } = setup(wsA);
    await screen.findByText(`overview ${wsA}`);
    expect(tabNames()).toEqual(["workspace ws-a"]);

    await go(`${wsB}/loading`);

    expect(await within(visible()).findByText("loading")).toBeInTheDocument();
    expect(tabNames()).toEqual(["Workspaces"]);
  });

  it("does not show the old workspace's name on a tab that opens on another page", async () => {
    sessionStorage.setItem(
      "terrakube.workspaceTabs.org-1",
      JSON.stringify({ tabs: [{ key: "a", path: wsA, title: "workspace ws-a" }], activeKey: "a" })
    );

    setup(`${wsB}/loading`);

    expect(await within(visible()).findByText("loading")).toBeInTheDocument();
    expect(tabNames()).toEqual(["Workspaces"]);
  });
});

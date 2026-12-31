import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { toPng } from "html-to-image";
import { useState } from "react";
import { MemoryRouter } from "react-router-dom";
import { DownloadState } from "../DownloadState";
import { States } from "../States";
import { stateRequestUrl } from "../stateRequestUrl";
import { FlatJobHistory, Workspace } from "../../types";

const apiGet = jest.fn();
const apiPut = jest.fn();
const clientGet = jest.fn();

jest.mock("../../../config/axiosConfig", () => ({
  __esModule: true,
  default: { get: (...args: unknown[]) => apiGet(...args), put: (...args: unknown[]) => apiPut(...args) },
  axiosClient: { get: (...args: unknown[]) => clientGet(...args) },
  getErrorMessage: (error: Error) => error.message,
}));
jest.mock("reactflow", () => ({
  __esModule: true,
  default: () => null,
  Background: () => null,
  Controls: () => null,
  MarkerType: { Arrow: "arrow" },
  applyEdgeChanges: jest.fn(),
  applyNodeChanges: jest.fn(),
}));
jest.mock("reactflow/dist/style.css", () => ({}));
jest.mock("html-to-image", () => ({ toJpeg: jest.fn(), toPng: jest.fn(), toSvg: jest.fn() }));
jest.mock("../ResourceDrawer", () => ({ ResourceDrawer: () => null }));
jest.mock("../NodeResource", () => ({ __esModule: true, default: () => null }));
jest.mock("@/components/display/JsonViewer", () => ({
  __esModule: true,
  default: ({ value }: { value: unknown }) => <pre>{JSON.stringify(value)}</pre>,
}));

const version = (id: string, output: string, createdDate: string): FlatJobHistory =>
  ({
    id,
    title: `Version ${id}`,
    output,
    createdDate,
    relativeDate: "now",
    createdBy: "me",
    jobReference: "1",
  }) as FlatJobHistory;

// The parent owns the details flag; keep it in local state here.
const StatefulStates = ({ history }: { history: FlatJobHistory[] }) => {
  const [visible, setVisible] = useState(false);
  return (
    <MemoryRouter>
      <States
        history={history}
        runLink={(id) => ({ to: `/runs/${id}` })}
        stateDetailsVisible={visible}
        setStateDetailsVisible={setVisible}
        workspace={{ id: "ws-1" } as Workspace}
        onRollback={() => {}}
        manageState
      />
    </MemoryRouter>
  );
};

beforeEach(() => {
  apiGet.mockReset();
  apiPut.mockReset();
  clientGet.mockReset();
});

describe("States", () => {
  it("fetches the raw state and the previous version only from the Terrakube API", async () => {
    const api = "https://terrakube-api.test/tfstate/v1/organization/o/workspace/w/state";
    apiGet.mockImplementation((url: string) =>
      Promise.resolve({ data: url.endsWith(".raw.json") ? { serial: url.includes("/2.") ? 2 : 1 } : { values: {} } })
    );
    render(
      <StatefulStates
        history={[version("1", `${api}/1.json`, "2026-01-01"), version("2", `${api}/2.json?v=1`, "2026-01-02")]}
      />
    );

    fireEvent.click(screen.getByRole("button", { name: "Version 2" }));

    await waitFor(() => expect(apiGet).toHaveBeenCalledWith(`${api}/2.raw.json?v=1`));
    expect(apiGet).toHaveBeenCalledWith(`${api}/1.raw.json`);
    expect(clientGet).not.toHaveBeenCalled();
    expect(screen.queryByText(/not available for this storage/)).not.toBeInTheDocument();
  });

  it("shows raw state and comparison as unavailable for other storage URLs", async () => {
    const storage = "https://bucket.blob.core.windows.net/tfstate";
    clientGet.mockResolvedValue({ data: { values: {} } });
    render(
      <StatefulStates
        history={[
          version("1", `${storage}/1.json?sv=2024&sig=abc.json`, "2026-01-01"),
          version("2", `${storage}/2.json?sv=2024&sig=abc.json`, "2026-01-02"),
        ]}
      />
    );

    fireEvent.click(screen.getByRole("button", { name: "Version 2" }));

    expect(
      await screen.findAllByText("Raw state and version comparison are not available for this storage.")
    ).toHaveLength(1);
    expect(clientGet).toHaveBeenCalledTimes(1);
    expect(clientGet).toHaveBeenCalledWith(`${storage}/2.json?sv=2024&sig=abc.json`);
    expect(apiGet).not.toHaveBeenCalled();
  });

  it("blocks rollback when the state URL is not on the Terrakube API", async () => {
    const storage = "https://bucket.blob.core.windows.net/tfstate";
    clientGet.mockResolvedValue({ data: { values: {} } });
    render(<StatefulStates history={[version("1", `${storage}/1.json`, "2026-01-01")]} />);

    fireEvent.click(screen.getByRole("button", { name: "Version 1" }));
    fireEvent.click(await screen.findByRole("button", { name: /Roll back to this version/ }));
    expect(await screen.findByRole("dialog")).toBeInTheDocument();
    fireEvent.click(await screen.findByRole("button", { name: "Roll back" }));

    expect(apiPut).not.toHaveBeenCalled();
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
  });
});

describe("DownloadState", () => {
  const originalEnv = window._env_;
  const { createObjectURL, revokeObjectURL } = URL;
  const presigned = "https://bucket.s3.amazonaws.com/tfstate/o/w/state.json?X-Amz-Signature=a%2Bb&expires=123";

  afterEach(() => {
    window._env_ = originalEnv;
    URL.createObjectURL = createObjectURL;
    URL.revokeObjectURL = revokeObjectURL;
    jest.restoreAllMocks();
  });

  it.each([
    {
      source: "the current API",
      output: "https://old-api.example.com/tfstate/v1/organization/o/workspace/w/state/1.json?v=1",
      expected: "https://app.example.com/api/tfstate/v1/organization/o/workspace/w/state/1.json?v=1",
      get: apiGet,
      unused: clientGet,
    },
    { source: "presigned storage", output: presigned, expected: presigned, get: clientGet, unused: apiGet },
  ])("downloads JSON from $source", async ({ output, expected, get, unused }) => {
    window._env_ = {
      ...originalEnv,
      REACT_APP_TERRAKUBE_API_URL: "https://app.example.com/api/v1/",
      REACT_APP_TERRAKUBE_PUBLIC_URL: "https://app.example.com",
    };
    const blob = new Blob(["{}"]);
    get.mockResolvedValue({ data: blob });
    URL.createObjectURL = jest.fn().mockReturnValue("blob:state");
    URL.revokeObjectURL = jest.fn();
    const click = jest.spyOn(HTMLAnchorElement.prototype, "click").mockImplementation(() => {});
    render(<DownloadState stateUrl={output} manageState diagramRef={{ current: null }} />);

    fireEvent.click(screen.getByRole("button", { name: "Download" }));

    await waitFor(() => expect(click).toHaveBeenCalledTimes(1));
    expect(get).toHaveBeenCalledWith(expected, { responseType: "blob" });
    expect(unused).not.toHaveBeenCalled();
    expect(URL.createObjectURL).toHaveBeenCalledWith(blob);
    expect(click.mock.contexts[0]).toHaveProperty("download", "terrakube-state.json");
    expect(URL.revokeObjectURL).toHaveBeenCalledWith("blob:state");
  });
});

describe("stateRequestUrl", () => {
  const originalEnv = window._env_;
  const setEnv = (extra: Partial<typeof window._env_>) => {
    window._env_ = { ...originalEnv, ...extra } as typeof window._env_;
  };

  afterEach(() => {
    window._env_ = originalEnv;
  });

  it("leaves split-domain state URLs unchanged", () => {
    setEnv({ REACT_APP_TERRAKUBE_API_URL: "https://api.example.com/api/v1/", REACT_APP_TERRAKUBE_PUBLIC_URL: "" });
    const url = "https://api.example.com/tfstate/v1/organization/o/workspace/w/state/1.json";
    expect(stateRequestUrl(url)).toBe(url);
  });

  it("rebuilds state URLs written with an old API host on the single-domain API", () => {
    setEnv({
      REACT_APP_TERRAKUBE_API_URL: "https://app.example.com/api/v1/",
      REACT_APP_TERRAKUBE_PUBLIC_URL: "https://app.example.com",
    });
    expect(stateRequestUrl("https://old-api.example.com/tfstate/v1/organization/o/workspace/w/state/1.json")).toBe(
      "https://app.example.com/api/tfstate/v1/organization/o/workspace/w/state/1.json"
    );
    expect(stateRequestUrl("https://app.example.com/api/tfstate/v1/archive/a/terraform.tfstate")).toBe(
      "https://app.example.com/api/tfstate/v1/archive/a/terraform.tfstate"
    );
  });

  it("leaves storage URLs alone", () => {
    const presigned = "https://bucket.s3.amazonaws.com/tfstate/o/w/state.json?X-Amz-Signature=x";
    expect(stateRequestUrl(presigned)).toBe(presigned);
  });

  it("downloads the diagram of its own page when another workspace tab has one", async () => {
    jest.mocked(toPng).mockResolvedValue("data:image/png;base64,");
    jest.spyOn(HTMLAnchorElement.prototype, "click").mockImplementation(() => {});
    const hidden = document.createElement("div");
    hidden.innerHTML = '<div class="react-flow__renderer"></div>';
    document.body.prepend(hidden);
    const own = document.createElement("div");
    own.innerHTML = '<div class="react-flow__renderer"></div>';
    render(<DownloadState stateUrl="state" manageState diagramRef={{ current: own }} />);

    fireEvent.mouseEnter(screen.getAllByRole("button")[1]);
    fireEvent.click(await screen.findByText(/PNG/));

    await waitFor(() => expect(toPng).toHaveBeenCalledTimes(1));
    expect(jest.mocked(toPng).mock.calls[0][0]).toBe(own.firstElementChild);
    hidden.remove();
  });
});

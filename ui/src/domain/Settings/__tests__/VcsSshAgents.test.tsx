import { act, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { MemoryRouter, Route, Routes } from "react-router-dom";
import { message } from "antd";
import axiosInstance from "../../../config/axiosConfig";
import { SSHKeysSettings } from "../SSHKeys";
import { AgentSettings } from "../Agents";
import { VCSSettings } from "../VCS";
import { FederatedCredentials } from "../FederatedCredentials";
import { EditFederatedCredential } from "../EditFederatedCredential";
import { getConnectUrl, startVcsConnect } from "../vcsProviders";
import { VcsType } from "../../types";

const mockResourceGet = jest.fn();
const mockVcsConfigGet = jest.fn();

jest.spyOn(crypto, "randomUUID").mockReturnValue("uuid-1" as ReturnType<typeof crypto.randomUUID>);

jest.mock("../../../config/axiosConfig", () => ({
  __esModule: true,
  default: {
    get: jest.fn((url: string, ...args: unknown[]) =>
      url.endsWith("/vcs/v1/config") ? mockVcsConfigGet(url) : mockResourceGet(url, ...args)
    ),
    post: jest.fn().mockResolvedValue({ status: 201, data: { data: { id: "new-1", attributes: {} } } }),
    patch: jest.fn().mockResolvedValue({}),
    delete: jest.fn().mockResolvedValue({}),
  },
  getErrorMessage: (err: any) => err?.message || "Error",
  isPermissionError: () => false,
}));

const renderAt = (path: string, route: string, element: React.ReactElement) =>
  render(
    <MemoryRouter initialEntries={[path]}>
      <Routes>
        <Route path={route} element={element} />
      </Routes>
    </MemoryRouter>
  );

const get = mockResourceGet;

beforeEach(() => {
  jest.clearAllMocks();
  mockVcsConfigGet.mockReset().mockResolvedValue({ data: { oauthBaseUrl: "https://terrakube-api.test" } });
  get.mockResolvedValue({ data: { data: [] } });
});

describe("SSH keys", () => {
  const renderPage = () =>
    renderAt("/organizations/org-1/settings/ssh", "/organizations/:orgid/settings/ssh", <SSHKeysSettings />);

  it("shows an empty state with one action instead of an empty list", async () => {
    renderPage();
    expect(await screen.findByText(/No SSH keys yet/)).toBeInTheDocument();
    expect(screen.getAllByRole("button", { name: /Add an SSH key/ })).toHaveLength(2);
    expect(screen.getAllByRole("button", { name: /Add an SSH key/ })[0]).toHaveClass("ant-btn-primary");
    expect(screen.getAllByRole("button", { name: /Add an SSH key/ })[1]).not.toHaveClass("ant-btn-primary");
  });

  it("deletes a key only after its name is typed", async () => {
    get.mockImplementation((url: string) =>
      Promise.resolve({
        data: {
          data: url.includes("filter[")
            ? []
            : [{ id: "k1", attributes: { name: "deploy", description: "Modules", sshType: "rsa" } }],
        },
      })
    );
    renderPage();

    expect(await screen.findByRole("heading", { name: "SSH keys (1)" })).toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: "Delete SSH key deploy" }));

    const dialog = await screen.findByRole("dialog");
    const confirm = within(dialog).getByRole("button", { name: "Delete SSH key" });
    expect(confirm).toBeDisabled();
    fireEvent.change(within(dialog).getByLabelText("Type the name to confirm"), { target: { value: "deploy" } });
    fireEvent.click(confirm);

    await waitFor(() => expect(axiosInstance.delete).toHaveBeenCalledWith("organization/org-1/ssh/k1"));
  });
});

describe("Agents", () => {
  it("confirms a delete with the consequence and labels the icon action", async () => {
    get.mockImplementation((url: string) =>
      Promise.resolve({
        data: {
          data: url.includes("filter[")
            ? []
            : [{ id: "a1", attributes: { name: "pool-a", description: "Runners", url: "http://agent:8090" } }],
        },
      })
    );
    renderAt("/organizations/org-1/settings/agents", "/organizations/:orgid/settings/agents", <AgentSettings />);

    expect(await screen.findByText("http://agent:8090")).toHaveClass("resource-mono");
    fireEvent.click(screen.getByRole("button", { name: "Delete agent pool pool-a" }));
    const dialog = await screen.findByRole("dialog");
    expect(dialog).toHaveTextContent("can only be deleted when no workspace is assigned to it");
    fireEvent.click(within(dialog).getByRole("button", { name: "Delete agent pool" }));

    await waitFor(() => expect(axiosInstance.delete).toHaveBeenCalledWith("organization/org-1/agent/a1"));
  });
});

describe("delete refusals", () => {
  const confirmDelete = async (button: string, okText: string, name?: string) => {
    fireEvent.click(await screen.findByRole("button", { name: button }));
    const dialog = await screen.findByRole("dialog");
    if (name) fireEvent.change(within(dialog).getByLabelText("Type the name to confirm"), { target: { value: name } });
    fireEvent.click(within(dialog).getByRole("button", { name: okText }));
  };

  it("refuses to delete an agent pool that workspaces still use, with the count", async () => {
    const errorSpy = jest.spyOn(message, "error");
    get.mockImplementation((url: string) =>
      Promise.resolve({
        data: {
          data: url.includes("filter[workspace]=agent.id==a1")
            ? [{ id: "w1" }]
            : [{ id: "a1", attributes: { name: "pool-a" } }],
        },
      })
    );
    renderAt("/organizations/org-1/settings/agents", "/organizations/:orgid/settings/agents", <AgentSettings />);

    await confirmDelete("Delete agent pool pool-a", "Delete agent pool");

    await waitFor(() =>
      expect(errorSpy).toHaveBeenCalledWith("pool-a is used by 1 workspace. Move them to another agent pool first.")
    );
    expect(axiosInstance.delete).not.toHaveBeenCalled();
  });

  it("refuses to delete an SSH key that workspaces or modules still use, with the counts", async () => {
    const errorSpy = jest.spyOn(message, "error");
    get.mockImplementation((url: string) =>
      Promise.resolve({
        data: {
          data: url.includes("filter[workspace]=ssh.id==k1")
            ? [{ id: "w1" }, { id: "w2" }]
            : url.includes("filter[module]=ssh.id==k1")
              ? [{ id: "m1" }]
              : [{ id: "k1", attributes: { name: "deploy" } }],
        },
      })
    );
    renderAt("/organizations/org-1/settings/ssh", "/organizations/:orgid/settings/ssh", <SSHKeysSettings />);

    await confirmDelete("Delete SSH key deploy", "Delete SSH key", "deploy");

    await waitFor(() =>
      expect(errorSpy).toHaveBeenCalledWith(
        "deploy is used by 2 workspaces and 1 module. Move them to another SSH key first."
      )
    );
    expect(axiosInstance.delete).not.toHaveBeenCalled();
  });
});

describe("VCS providers", () => {
  const provider = (attributes: Record<string, unknown>) => ({
    id: "v1",
    attributes: {
      name: "corp-github",
      vcsType: "GITHUB",
      connectionType: "OAUTH",
      status: "PENDING",
      clientId: "abc123",
      callback: "cb-1",
      ...attributes,
    },
  });
  const renderList = (managePermission = true) =>
    renderAt(
      "/organizations/org-1/settings/vcs",
      "/organizations/:orgid/settings/vcs",
      <VCSSettings managePermission={managePermission} />
    );

  it.each([
    ["GITLAB", "OAUTH"],
    ["BITBUCKET", "OAUTH"],
    ["AZURE_DEVOPS", "OAUTH"],
    ["GITHUB", "OAUTH"],
    ["GITLAB", null],
  ])(
    "lets a manager reconnect a completed %s connection (%s) without resetting it",
    async (vcsType, connectionType) => {
      get.mockResolvedValueOnce({ data: { data: [provider({ vcsType, connectionType, status: "COMPLETED" })] } });
      const post = axiosInstance.post as jest.Mock;
      post.mockReturnValueOnce(new Promise(() => {}));
      renderList();

      const reconnect = await screen.findByRole("button", { name: /Reconnect to/ });
      expect(screen.getByText("Configured")).toBeVisible();
      expect(screen.getByText(/Reconnecting replaces the token/)).toBeVisible();
      fireEvent.click(reconnect);
      fireEvent.click(reconnect);
      expect(post).toHaveBeenCalledTimes(1);
      expect(post).toHaveBeenCalledWith("https://terrakube-api.test/vcs/v1/v1/oauth-state");
      expect(axiosInstance.patch).not.toHaveBeenCalled();
    }
  );

  it("hides Reconnect from viewers", async () => {
    get.mockResolvedValueOnce({ data: { data: [provider({ status: "COMPLETED" })] } });
    renderList(false);
    expect(await screen.findByText("Configured")).toBeVisible();
    expect(screen.queryByRole("button", { name: /Reconnect to/ })).not.toBeInTheDocument();
  });

  it("keeps Reconnect disabled without a callback URL", async () => {
    mockVcsConfigGet.mockRejectedValueOnce(new Error("unavailable"));
    get.mockResolvedValueOnce({ data: { data: [provider({ status: "COMPLETED" })] } });
    renderList();
    expect(await screen.findByRole("button", { name: /Reconnect to/ })).toBeDisabled();
  });

  it("does not offer Reconnect for completed non-OAuth connections", async () => {
    get.mockResolvedValueOnce({ data: { data: [provider({ status: "COMPLETED", connectionType: "STANDALONE" })] } });
    renderList();
    expect(await screen.findByRole("heading", { name: "VCS providers (1)" })).toBeVisible();
    expect(screen.queryByRole("button", { name: /Reconnect to/ })).not.toBeInTheDocument();
  });

  it("offers to connect pending OAuth providers but not managed identities", async () => {
    get.mockResolvedValueOnce({
      data: {
        data: [provider({}), { ...provider({ name: "azure-mi", vcsType: "AZURE_SP_MI", callback: "cb-2" }), id: "v2" }],
      },
    });
    renderList();

    expect(await screen.findByRole("heading", { name: "VCS providers (2)" })).toBeInTheDocument();
    expect(screen.getAllByRole("button", { name: /Connect to/ })).toHaveLength(1);
    expect(screen.getByText("Not connected")).toBeInTheDocument();
    expect(screen.getByText("https://terrakube-api.test/callback/v1/vcs/cb-1")).toHaveClass("resource-mono");
  });

  it.each([
    ["BITBUCKET", "OAUTH", "Secret"],
    ["GITLAB", "OAUTH", "Secret"],
    ["BITBUCKET", null, "Secret"],
    ["GITLAB", undefined, "Secret"],
    ["GITHUB", null, "Client secret"],
  ] as const)("lets a manager update an OAuth secret for %s (%s)", async (vcsType, connectionType, label) => {
    get.mockResolvedValueOnce({ data: { data: provider({ vcsType, connectionType, status: "COMPLETED" }) } });
    renderAt(
      "/organizations/org-1/settings/vcs/v1",
      "/organizations/:orgid/settings/vcs/:vcsid",
      <VCSSettings vcsMode="edit" vcsId="v1" />
    );
    await screen.findByDisplayValue("corp-github");
    const secret = screen.getByLabelText(label, { selector: "input" });
    expect(secret).toHaveValue("");
    fireEvent.change(secret, { target: { value: "new-secret" } });
    fireEvent.click(screen.getByRole("button", { name: "Update VCS provider" }));
    await waitFor(() => expect(axiosInstance.patch).toHaveBeenCalledTimes(1));
    const attrs = (axiosInstance.patch as jest.Mock).mock.calls[0][1].data.attributes;
    expect(attrs.clientSecret).toBe("new-secret");
    expect(attrs).not.toHaveProperty("connectionType");
  });

  it("lets a manager repair a hidden legacy API URL without changing the provider default", async () => {
    get.mockResolvedValueOnce({ data: { data: provider({ endpoint: null, apiUrl: "/relative" }) } });
    renderAt(
      "/organizations/org-1/settings/vcs/v1",
      "/organizations/:orgid/settings/vcs/:vcsid",
      <VCSSettings vcsMode="edit" vcsId="v1" />
    );
    const api = await screen.findByDisplayValue("/relative");
    expect(api).toBeVisible();
    expect(screen.getByLabelText("HTTPS URL")).toBeVisible();
    fireEvent.click(screen.getByRole("button", { name: "Update VCS provider" }));
    expect(await screen.findByText(/Use an HTTPS VCS base URL/)).toBeVisible();
    expect(axiosInstance.patch).not.toHaveBeenCalled();
    fireEvent.change(api, { target: { value: "https://api.github.com" } });
    fireEvent.click(screen.getByRole("button", { name: "Update VCS provider" }));
    await waitFor(() => expect(axiosInstance.patch).toHaveBeenCalledTimes(1));
    expect((axiosInstance.patch as jest.Mock).mock.calls[0][1].data.attributes).toMatchObject({
      endpoint: null,
      apiUrl: "https://api.github.com",
    });
  });

  it("warns before replacing a legacy return URL outside the UI origin", async () => {
    get.mockResolvedValueOnce({ data: { data: provider({ redirectUrl: "https://other.example.org/return" }) } });
    renderAt(
      "/organizations/org-1/settings/vcs/v1",
      "/organizations/:orgid/settings/vcs/:vcsid",
      <VCSSettings vcsMode="edit" vcsId="v1" />
    );
    expect(await screen.findByText(/reset the invalid return URL/)).toBeVisible();
    fireEvent.click(screen.getByRole("button", { name: "Update VCS provider" }));
    await waitFor(() => expect(axiosInstance.patch).toHaveBeenCalledTimes(1));
    expect((axiosInstance.patch as jest.Mock).mock.calls[0][1].data.attributes.redirectUrl).toBe(
      "https://terrakube.test/organizations/org-1/settings/vcs"
    );
  });

  it("keeps the saved OAuth secret when renaming a legacy provider", async () => {
    get.mockResolvedValueOnce({
      data: { data: provider({ vcsType: "BITBUCKET", connectionType: null, status: "COMPLETED" }) },
    });
    renderAt(
      "/organizations/org-1/settings/vcs/v1",
      "/organizations/:orgid/settings/vcs/:vcsid",
      <VCSSettings vcsMode="edit" vcsId="v1" />
    );
    fireEvent.change(await screen.findByDisplayValue("corp-github"), { target: { value: "renamed" } });
    fireEvent.click(screen.getByRole("button", { name: "Update VCS provider" }));
    await waitFor(() => expect(axiosInstance.patch).toHaveBeenCalledTimes(1));
    const attrs = (axiosInstance.patch as jest.Mock).mock.calls[0][1].data.attributes;
    expect(attrs.name).toBe("renamed");
    expect(attrs).not.toHaveProperty("clientSecret");
    expect(attrs).not.toHaveProperty("connectionType");
  });

  it("keeps a standalone GitLab connection on an access token", async () => {
    get.mockResolvedValueOnce({
      data: { data: provider({ vcsType: "GITLAB", connectionType: "STANDALONE", status: "COMPLETED" }) },
    });
    renderAt(
      "/organizations/org-1/settings/vcs/v1",
      "/organizations/:orgid/settings/vcs/:vcsid",
      <VCSSettings vcsMode="edit" vcsId="v1" />
    );
    await screen.findByDisplayValue("corp-github");
    fireEvent.change(screen.getByLabelText("Access token"), { target: { value: "test-token" } });
    fireEvent.click(screen.getByRole("button", { name: "Update VCS provider" }));
    await waitFor(() => expect(axiosInstance.patch).toHaveBeenCalledTimes(1));
    const attrs = (axiosInstance.patch as jest.Mock).mock.calls[0][1].data.attributes;
    expect(attrs.accessToken).toBe("test-token");
    expect(attrs).not.toHaveProperty("clientSecret");
  });

  it("shows the configured callback URL in the list and edit form", async () => {
    mockVcsConfigGet.mockResolvedValue({ data: { oauthBaseUrl: "https://oauth.test:8443/prod" } });
    get.mockResolvedValueOnce({ data: { data: [provider({})] } });
    const list = renderList();
    expect(await screen.findByText("https://oauth.test:8443/prod/callback/v1/vcs/cb-1")).toBeVisible();
    list.unmount();

    get.mockResolvedValueOnce({ data: { data: provider({}) } });
    renderAt(
      "/organizations/org-1/settings/vcs/v1",
      "/organizations/:orgid/settings/vcs/:vcsid",
      <VCSSettings vcsMode="edit" vcsId="v1" />
    );
    expect(await screen.findByDisplayValue("https://oauth.test:8443/prod/callback/v1/vcs/cb-1")).toBeVisible();
  });

  it.each(["failed", "pending"])("keeps the provider list and management actions when config is %s", async (state) => {
    if (state === "failed") mockVcsConfigGet.mockRejectedValueOnce(new Error("unavailable"));
    else mockVcsConfigGet.mockReturnValueOnce(new Promise(() => {}));
    get.mockResolvedValueOnce({
      data: { data: [provider({ vcsType: VcsType.GITLAB, apiUrl: "https://gitlab.test/api/v4" })] },
    });
    renderList();

    expect(await screen.findByRole("heading", { name: "VCS providers (1)" })).toBeVisible();
    expect(screen.getByText("https://gitlab.test/api/v4")).toBeVisible();
    expect(screen.getByRole("link", { name: "Edit VCS provider corp-github" })).toBeVisible();
    expect(screen.getByRole("button", { name: "Delete VCS provider corp-github" })).toBeEnabled();
    expect(screen.getByRole("button", { name: "Connect to GitLab" })).toBeDisabled();
    expect(screen.queryByText("https://terrakube-api.test/callback/v1/vcs/cb-1")).not.toBeInTheDocument();
    expect(
      screen.getByText(
        state === "failed" ? "Could not load the VCS callback URL: unavailable" : "Loading callback URL..."
      )
    ).toBeVisible();
  });

  it("keeps editing available when callback configuration fails", async () => {
    mockVcsConfigGet.mockRejectedValueOnce(new Error("unavailable"));
    get.mockResolvedValueOnce({ data: { data: provider({}) } });
    renderAt(
      "/organizations/org-1/settings/vcs/v1",
      "/organizations/:orgid/settings/vcs/:vcsid",
      <VCSSettings vcsMode="edit" vcsId="v1" />
    );

    expect(await screen.findByText("Could not load the VCS callback URL: unavailable")).toBeVisible();
    expect(screen.queryByLabelText("Callback URL")).not.toBeInTheDocument();
    fireEvent.change(await screen.findByLabelText("Name"), { target: { value: "renamed" } });
    fireEvent.click(screen.getByRole("button", { name: "Update VCS provider" }));
    await waitFor(() =>
      expect(axiosInstance.patch).toHaveBeenCalledWith(
        "organization/org-1/vcs/v1",
        expect.objectContaining({
          data: expect.objectContaining({ attributes: expect.objectContaining({ name: "renamed" }) }),
        }),
        expect.anything()
      )
    );
  });

  it.each(["PENDING", "COMPLETED"])("blocks unsafe legacy %s connections before requesting state", async (status) => {
    get.mockResolvedValueOnce({ data: { data: [provider({ status, endpoint: "javascript:void(0)" })] } });
    const errorSpy = jest.spyOn(message, "error");
    renderList();
    const button = await screen.findByRole("button", { name: /connect to/i });
    fireEvent.click(button);
    await waitFor(() => expect(errorSpy).toHaveBeenCalledWith(expect.stringContaining("HTTPS VCS base URL")));
    expect(axiosInstance.post).not.toHaveBeenCalled();
    expect(button).toBeEnabled();
  });

  it("asks the API for a one-time OAuth state when Connect is clicked", async () => {
    get.mockResolvedValueOnce({ data: { data: [provider({})] } });
    const post = axiosInstance.post as jest.Mock;
    post.mockRejectedValueOnce(new Error("forbidden"));
    const errorSpy = jest.spyOn(message, "error");
    renderList();

    fireEvent.click(await screen.findByRole("button", { name: /Connect to/ }));

    await waitFor(() => expect(post).toHaveBeenCalledWith("https://terrakube-api.test/vcs/v1/v1/oauth-state"));
    await waitFor(() => expect(errorSpy).toHaveBeenCalledWith("Could not start the connection: forbidden"));
    // A failed request gives the button back.
    await waitFor(() => expect(screen.getByRole("button", { name: /Connect to/ })).toBeEnabled());
  });

  it("asks for one state per connect, however often Connect is clicked", async () => {
    get.mockResolvedValueOnce({ data: { data: [provider({})] } });
    const post = axiosInstance.post as jest.Mock;
    post.mockClear();
    post.mockReturnValueOnce(new Promise(() => {}));
    renderList();

    const connect = await screen.findByRole("button", { name: /Connect to/ });
    fireEvent.click(connect);
    fireEvent.click(connect);

    await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
  });

  const gitlabToken = () =>
    provider({ name: "corp-gitlab", vcsType: "GITLAB", connectionType: "STANDALONE", clientId: null });

  it("does not offer to connect a GitLab provider with an access token", async () => {
    get.mockResolvedValueOnce({ data: { data: [gitlabToken()] } });
    renderList();

    expect(await screen.findByRole("heading", { name: "VCS providers (1)" })).toBeVisible();
    expect(screen.queryByRole("button", { name: /Connect to/ })).not.toBeInTheDocument();
    expect(screen.queryByText("Not connected")).not.toBeInTheDocument();
  });

  it.each([
    ["keeps", "", undefined],
    ["replaces", "glpat-new", "glpat-new"],
  ])("%s the access token of a GitLab provider when the field is '%s'", async (_, typed, sent) => {
    get.mockResolvedValueOnce({ data: { data: gitlabToken() } });
    renderAt(
      "/organizations/org-1/settings/vcs/v1",
      "/organizations/:orgid/settings/vcs/:vcsid",
      <VCSSettings vcsMode="edit" vcsId="v1" />
    );
    expect(await screen.findByDisplayValue("corp-gitlab")).toBeVisible();
    expect(screen.getByLabelText("Application ID")).not.toBeVisible();
    expect(screen.getByLabelText("Access token")).toHaveAttribute("type", "password");

    fireEvent.change(screen.getByLabelText("Access token"), { target: { value: typed } });
    fireEvent.click(screen.getByRole("button", { name: "Update VCS provider" }));
    await waitFor(() => expect(axiosInstance.patch).toHaveBeenCalledTimes(1));
    expect((axiosInstance.patch as jest.Mock).mock.calls[0][1].data.attributes.accessToken).toBe(sent);
  });

  it("refuses to delete a provider that workspaces still use, with the count", async () => {
    const errorSpy = jest.spyOn(message, "error");
    get.mockResolvedValueOnce({ data: { data: [provider({ status: "COMPLETED" })] } });
    get.mockResolvedValueOnce({ data: { data: provider({}), included: [{ id: "w1" }, { id: "w2" }] } });
    renderList();

    fireEvent.click(await screen.findByRole("button", { name: "Delete VCS provider corp-github" }));
    const dialog = await screen.findByRole("dialog");
    fireEvent.change(within(dialog).getByLabelText("Type the name to confirm"), {
      target: { value: "corp-github" },
    });
    fireEvent.click(within(dialog).getByRole("button", { name: "Delete VCS provider" }));

    await waitFor(() =>
      expect(errorSpy).toHaveBeenCalledWith(
        "corp-github is used by 2 workspaces. Move them to another VCS provider first."
      )
    );
    expect(axiosInstance.delete).not.toHaveBeenCalled();
  });

  it.each([
    ["https://git.example.test", /Changing the HTTPS URL clears the secret\. Save that URL first/],
    [null, /Leave blank to keep the current secret\./],
  ] as const)("explains secret handling when editing the OAuth endpoint %s", async (endpoint, guidance) => {
    get.mockImplementation((url: string) =>
      Promise.resolve({ data: { data: url.endsWith("/vcs/v1") ? provider({ endpoint }) : [] } })
    );
    renderAt(
      "/organizations/org-1/settings/vcs/v1",
      "/organizations/:orgid/settings/vcs/:vcsid",
      <VCSSettings vcsMode="edit" vcsId="v1" />
    );
    expect(await screen.findByDisplayValue("corp-github")).toBeVisible();
    expect(screen.getByText(guidance)).toBeVisible();
  });
});

describe("VCS provider delete", () => {
  it("refuses to delete a provider that modules or policy sets still use", async () => {
    const errorSpy = jest.spyOn(message, "error");
    get.mockImplementation((url: string) =>
      Promise.resolve({
        data: {
          data: url.includes("filter[module]=vcs.id==v1")
            ? [{ id: "m1" }, { id: "m2" }]
            : url.includes("filter[policy_set]=vcs.id==v1")
              ? [{ id: "p1" }]
              : url.includes("include=workspace")
                ? { id: "v1" }
                : [{ id: "v1", attributes: { name: "corp-github", vcsType: "GITHUB", connectionType: "STANDALONE" } }],
        },
      })
    );
    renderAt("/organizations/org-1/settings/vcs", "/organizations/:orgid/settings/vcs", <VCSSettings />);

    fireEvent.click(await screen.findByRole("button", { name: "Delete VCS provider corp-github" }));
    const dialog = await screen.findByRole("dialog");
    fireEvent.change(within(dialog).getByLabelText("Type the name to confirm"), { target: { value: "corp-github" } });
    fireEvent.click(within(dialog).getByRole("button", { name: "Delete VCS provider" }));

    await waitFor(() =>
      expect(errorSpy).toHaveBeenCalledWith(
        "corp-github is used by 2 modules and 1 policy set. Move them to another VCS provider first."
      )
    );
    expect(axiosInstance.delete).not.toHaveBeenCalled();
  });

  it("explains a conflict from a shared repository webhook the usage check can't see", async () => {
    const errorSpy = jest.spyOn(message, "error");
    get.mockImplementation((url: string) =>
      Promise.resolve({
        data: url.includes("include=workspace")
          ? { data: { id: "v1" } }
          : url.includes("filter[")
            ? { data: [] }
            : {
                data: [
                  { id: "v1", attributes: { name: "corp-github", vcsType: "GITHUB", connectionType: "STANDALONE" } },
                ],
              },
      })
    );
    (axiosInstance.delete as jest.Mock).mockRejectedValueOnce({ response: { status: 409 } });
    renderAt("/organizations/org-1/settings/vcs", "/organizations/:orgid/settings/vcs", <VCSSettings />);

    fireEvent.click(await screen.findByRole("button", { name: "Delete VCS provider corp-github" }));
    const dialog = await screen.findByRole("dialog");
    expect(dialog).toHaveTextContent(
      "no workspace, module, policy set or shared repository webhook uses this provider"
    );
    fireEvent.change(within(dialog).getByLabelText("Type the name to confirm"), { target: { value: "corp-github" } });
    fireEvent.click(within(dialog).getByRole("button", { name: "Delete VCS provider" }));

    await waitFor(() => expect(axiosInstance.delete).toHaveBeenCalledWith("organization/org-1/vcs/v1"));
    await waitFor(() =>
      expect(errorSpy).toHaveBeenCalledWith(
        expect.stringMatching(/^Could not delete corp-github: it is still in use\. A shared repository webhook/)
      )
    );
  });
});

describe("Add VCS provider", () => {
  const renderAdd = () =>
    renderAt(
      "/organizations/org-1/settings/vcs/new",
      "/organizations/:orgid/settings/vcs/new",
      <VCSSettings vcsMode="new" />
    );

  it("picks a provider from tiles, then its edition, then shows the setup form", async () => {
    renderAdd();

    expect(screen.getAllByRole("radio")).toHaveLength(4 + 4);
    fireEvent.click(screen.getByRole("radio", { name: "GitLab" }));
    fireEvent.click(screen.getByRole("radio", { name: /GitLab Community Edition/ }));
    fireEvent.click(screen.getByRole("button", { name: "Continue" }));

    expect(
      await screen.findByRole("heading", { name: "Register Terrakube on GitLab Community Edition" })
    ).toBeVisible();
    expect((screen.getByLabelText("Redirect URI") as HTMLInputElement).value).toBe(
      "https://terrakube-api.test/callback/v1/vcs/uuid-1"
    );
    expect(screen.getByRole("button", { name: "Copy Redirect URI" })).toBeInTheDocument();
    // Secrets are typed into a password field.
    expect(screen.getByLabelText("Secret")).toHaveAttribute("type", "password");
    expect(screen.getByRole("button", { name: "Add and connect" })).toHaveClass("ant-btn-primary");
  });

  it("adds a GitLab connection with an access token, without the OAuth flow", async () => {
    renderAdd();
    fireEvent.click(screen.getByRole("radio", { name: "GitLab" }));
    fireEvent.click(screen.getByRole("radio", { name: /GitLab.com with an access token/ }));
    fireEvent.click(screen.getByRole("button", { name: "Continue" }));

    expect(await screen.findByRole("heading", { name: "Create an access token on GitLab" })).toBeVisible();
    expect(screen.getByText(/works until its expiration date or until you revoke it/)).toBeVisible();
    expect(screen.queryByLabelText("Redirect URI")).not.toBeInTheDocument();
    expect(screen.queryByLabelText("Application ID")).not.toBeInTheDocument();
    expect(screen.getByLabelText("Access token")).toHaveAttribute("type", "password");
    fireEvent.change(screen.getByLabelText("Name"), { target: { value: "gitlab" } });
    fireEvent.change(screen.getByLabelText("Access token"), { target: { value: "glpat-1" } });
    fireEvent.click(screen.getByRole("button", { name: "Add VCS provider" }));

    await waitFor(() => expect(axiosInstance.post).toHaveBeenCalledTimes(1));
    expect(axiosInstance.post).toHaveBeenCalledWith(
      "organization/org-1/vcs",
      {
        data: {
          type: "vcs",
          attributes: expect.objectContaining({
            vcsType: "GITLAB",
            connectionType: "STANDALONE",
            accessToken: "glpat-1",
            apiUrl: "https://gitlab.com/api/v4",
          }),
        },
      },
      expect.anything()
    );
  });

  it("waits for callback configuration before adding and connecting an OAuth provider", async () => {
    let resolveConfig!: (response: { data: { oauthBaseUrl: string } }) => void;
    mockVcsConfigGet.mockReturnValueOnce(
      new Promise((resolve) => {
        resolveConfig = resolve;
      })
    );
    renderAdd();
    fireEvent.click(screen.getByRole("radio", { name: "GitLab" }));
    fireEvent.click(screen.getByRole("button", { name: "Continue" }));
    fireEvent.change(await screen.findByLabelText("Name", { selector: "input:not([readonly])" }), {
      target: { value: "gitlab" },
    });
    fireEvent.change(screen.getByLabelText("Application ID"), { target: { value: "client" } });
    fireEvent.change(screen.getByLabelText("Secret"), { target: { value: "secret" } });

    const submit = screen.getByRole("button", { name: "Add and connect" });
    expect(submit).toBeDisabled();
    expect(screen.queryByRole("button", { name: "Add VCS provider" })).not.toBeInTheDocument();
    fireEvent.click(submit);
    await act(async () => {
      fireEvent.submit(submit.closest("form")!);
    });
    expect(axiosInstance.post).not.toHaveBeenCalled();

    await act(async () => {
      resolveConfig({ data: { oauthBaseUrl: "https://oauth.test" } });
    });
    expect(screen.getByRole("button", { name: "Add and connect" })).toBeEnabled();
    expect(screen.getByLabelText("Redirect URI")).toHaveValue("https://oauth.test/callback/v1/vcs/uuid-1");
    (axiosInstance.post as jest.Mock)
      .mockResolvedValueOnce({ status: 201, data: { data: { id: "new-1", attributes: { clientId: "client" } } } })
      .mockRejectedValueOnce(new Error("provider unavailable"));
    fireEvent.click(submit);
    await waitFor(() =>
      expect(axiosInstance.post).toHaveBeenCalledWith("https://terrakube-api.test/vcs/v1/new-1/oauth-state")
    );
  });

  it("uses the API's VCS URL in registration instructions and OAuth authorization", async () => {
    mockVcsConfigGet.mockResolvedValue({ data: { oauthBaseUrl: "https://oauth.test:8443/prod" } });
    renderAdd();
    fireEvent.click(screen.getByRole("radio", { name: "GitLab" }));
    fireEvent.click(screen.getByRole("button", { name: "Continue" }));

    const input = await screen.findByLabelText("Redirect URI");
    expect(input).toHaveValue("https://oauth.test:8443/prod/callback/v1/vcs/uuid-1");
    expect(mockVcsConfigGet).toHaveBeenCalledWith("https://terrakube-api.test/vcs/v1/config");
    expect(mockVcsConfigGet).toHaveBeenCalledTimes(1);
    (axiosInstance.post as jest.Mock).mockResolvedValueOnce({ data: { state: "one-time-state" } });
    const url = await startVcsConnect("v1", VcsType.GITLAB, "client", (input as HTMLInputElement).value);
    expect(new URL(url).searchParams.get("redirect_uri")).toBe("https://oauth.test:8443/prod/callback/v1/vcs/uuid-1");
    expect(new URL(url).searchParams.get("state")).toBe("one-time-state");
  });

  it("does not offer a private callback URL when VCS configuration cannot be loaded", async () => {
    mockVcsConfigGet.mockRejectedValueOnce(new Error("unavailable"));
    renderAdd();
    fireEvent.click(screen.getByRole("radio", { name: "GitLab" }));
    fireEvent.click(screen.getByRole("button", { name: "Continue" }));
    expect(await screen.findByText("Could not load the VCS callback URL: unavailable")).toBeVisible();
    expect(screen.queryByLabelText("Redirect URI")).not.toBeInTheDocument();
    fireEvent.change(screen.getByLabelText("Name", { selector: "input:not([readonly])" }), {
      target: { value: "gitlab" },
    });
    fireEvent.change(screen.getByLabelText("Application ID"), { target: { value: "client" } });
    fireEvent.change(screen.getByLabelText("Secret"), { target: { value: "secret" } });
    (axiosInstance.post as jest.Mock).mockResolvedValueOnce({
      status: 201,
      data: { data: { id: "new-1", attributes: {} } },
    });
    fireEvent.click(screen.getByRole("button", { name: "Add VCS provider" }));
    await waitFor(() => expect(axiosInstance.post).toHaveBeenCalledTimes(1));
    expect(axiosInstance.post).toHaveBeenCalledWith("organization/org-1/vcs", expect.anything(), expect.anything());
  });

  it.each([VcsType.GITLAB, VcsType.AZURE_DEVOPS])("encodes the callback URL for %s", (type) => {
    const callback = "https://app.test/api/callback/v1/vcs/id";
    expect(new URL(getConnectUrl(type, "client", callback)).searchParams.get("redirect_uri")).toBe(callback);
  });

  it.each(["loaded", "failed", "pending"])("creates a GitHub App without OAuth when config is %s", async (state) => {
    if (state === "failed") mockVcsConfigGet.mockRejectedValueOnce(new Error("unavailable"));
    else if (state === "pending") mockVcsConfigGet.mockReturnValueOnce(new Promise(() => {}));
    renderAdd();
    fireEvent.click(screen.getByRole("button", { name: "Continue" }));

    fireEvent.change(await screen.findByLabelText("Name"), { target: { value: "gh-app" } });
    expect(screen.queryByLabelText("Authorization callback URL")).not.toBeInTheDocument();
    expect(screen.queryByText("Could not load the VCS callback URL: unavailable")).not.toBeInTheDocument();
    fireEvent.change(screen.getByLabelText("App ID"), { target: { value: "970081" } });
    fireEvent.change(screen.getByLabelText("Private key (PKCS#8)"), {
      target: { value: "-----BEGIN PRIVATE KEY-----\nabc\n-----END PRIVATE KEY-----" },
    });
    fireEvent.click(screen.getByRole("button", { name: "Add VCS provider" }));

    await waitFor(() => expect(axiosInstance.post).toHaveBeenCalled());
    const [url, body] = (axiosInstance.post as jest.Mock).mock.calls[0];
    expect(url).toBe("organization/org-1/vcs");
    expect(body.data.attributes).toMatchObject({
      name: "gh-app",
      vcsType: "GITHUB",
      connectionType: "STANDALONE",
      clientId: "970081",
      endpoint: "https://github.com",
      apiUrl: "https://api.github.com",
    });
  });

  it("creates an Azure managed identity provider when callback configuration fails", async () => {
    mockVcsConfigGet.mockRejectedValueOnce(new Error("unavailable"));
    renderAdd();
    fireEvent.click(screen.getByRole("radio", { name: "Azure DevOps" }));
    fireEvent.click(screen.getByRole("button", { name: "Continue" }));
    fireEvent.change(await screen.findByLabelText("Name"), { target: { value: "azure-mi" } });
    fireEvent.change(screen.getByLabelText("Managed identity app ID"), { target: { value: "app-id" } });
    fireEvent.click(screen.getByRole("button", { name: "Add VCS provider" }));
    await waitFor(() => expect(axiosInstance.post).toHaveBeenCalledTimes(1));
    expect(axiosInstance.post).toHaveBeenCalledWith(
      "organization/org-1/vcs",
      expect.objectContaining({
        data: expect.objectContaining({ attributes: expect.objectContaining({ vcsType: "AZURE_SP_MI" }) }),
      }),
      expect.anything()
    );
  });

  it("sends self-managed GitLab editions to GitLab's OAuth page", () => {
    expect(getConnectUrl(VcsType.GITLAB, "id", "cb", "https://git.example.com")).toMatch(
      /^https:\/\/git\.example\.com\/oauth\/authorize\?client_id=id/
    );
  });

  it("uses the provider default when no endpoint is configured", () => {
    expect(getConnectUrl(VcsType.GITHUB, "id", "cb", "   ")).toMatch(
      /^https:\/\/github\.com\/login\/oauth\/authorize\?client_id=id/
    );
  });

  it.each([
    "javascript:void(0)",
    "data:text/plain,test",
    "file:///tmp/provider",
    "/relative/provider",
    "https://user:pass@git.example.com",
    "https://@git.example.com",
    "https://:@git.example.com",
    "http://git.example.com",
    "http://localhost:8080",
    "http://127.0.0.1",
    "http://[::1]:8080",
    "https://git.example.com?x=1",
    "https://git.example.com#fragment",
    "https:provider",
    "//git.example.com",
  ])("refuses an invalid stored endpoint before requesting OAuth state: %s", async (endpoint) => {
    const calls = (axiosInstance.post as jest.Mock).mock.calls.length;
    expect(() => getConnectUrl(VcsType.GITHUB, "id", "cb", endpoint)).toThrow("HTTPS VCS base URL");
    await expect(startVcsConnect("v1", VcsType.GITHUB, "id", "cb", endpoint)).rejects.toThrow("HTTPS VCS base URL");
    expect((axiosInstance.post as jest.Mock).mock.calls).toHaveLength(calls);
  });

  it.each([
    [VcsType.GITHUB, "/login/oauth/authorize"],
    [VcsType.GITLAB, "/oauth/authorize"],
    [VcsType.BITBUCKET, "/site/oauth2/authorize"],
    [VcsType.AZURE_DEVOPS, "/oauth2/authorize"],
  ] as const)("preserves self-hosted %s base paths and encoded parameters", (type, path) => {
    const url = new URL(
      getConnectUrl(type, "id&key", "https://app.example.com/cb", "https://git.example.com:8443/org/", "state&value")
    );
    expect(url.origin).toBe("https://git.example.com:8443");
    expect(url.pathname).toBe("/org" + path);
    expect(url.searchParams.get("client_id")).toBe("id&key");
    expect(url.searchParams.get("state")).toBe("state&value");
    expect(url.search).not.toContain("&&");
    if (type === VcsType.BITBUCKET) expect(url.searchParams.getAll("response_type")).toEqual(["code"]);
  });

  it("permits only explicit loopback addresses in development when enabled", () => {
    const original = window._env_;
    window._env_ = { ...original, REACT_APP_VCS_ALLOW_HTTP_LOOPBACK: "true" };
    try {
      for (const host of ["localhost", "127.0.0.1", "[::1]"]) {
        const origin = `http://${host}:8080`;
        expect(new URL(getConnectUrl(VcsType.GITLAB, "id", "cb", origin)).origin).toBe(origin);
      }
      for (const host of ["git.example.com", "127.1", "localhost.example.com", "localhost@localhost"]) {
        expect(() => getConnectUrl(VcsType.GITLAB, "id", "cb", `http://${host}`)).toThrow("HTTPS VCS base URL");
      }
    } finally {
      window._env_ = original;
    }
  });

  it("ignores the loopback development setting in a production build", () => {
    const original = window._env_;
    const environment = jest.replaceProperty(process, "env", { ...process.env, NODE_ENV: "production" });
    window._env_ = { ...original, REACT_APP_VCS_ALLOW_HTTP_LOOPBACK: "true" };
    try {
      expect(() => getConnectUrl(VcsType.GITHUB, "id", "cb", "http://localhost:8080")).toThrow("HTTPS VCS base URL");
    } finally {
      environment.restore();
      window._env_ = original;
    }
  });

  it("starts every OAuth connection with a one-time state from the API", async () => {
    (axiosInstance.post as jest.Mock).mockResolvedValueOnce({ data: { state: "one time/state" } });

    const url = await startVcsConnect("v1", VcsType.GITHUB, "client", "cb", null);

    expect(axiosInstance.post).toHaveBeenCalledWith("https://terrakube-api.test/vcs/v1/v1/oauth-state");
    expect(url).toBe(
      "https://github.com/login/oauth/authorize?client_id=client&allow_signup=false&scope=repo&state=one%20time%2Fstate"
    );
  });

  it("refuses to start a connection without a state", async () => {
    (axiosInstance.post as jest.Mock).mockResolvedValueOnce({ data: {} });

    await expect(startVcsConnect("v1", VcsType.GITHUB, "client", "cb", null)).rejects.toThrow(
      "Terrakube did not return a connection state"
    );
  });
});

describe("Federated credentials", () => {
  it("lists issuer and audience in monospace and confirms deletes by name", async () => {
    get.mockImplementation((url: string) =>
      Promise.resolve({
        data: {
          data: url.endsWith("/claims")
            ? []
            : [{ id: "f1", attributes: { name: "CI_TEAM", issuerUrl: "https://issuer.test", audience: "tk" } }],
        },
      })
    );
    renderAt(
      "/organizations/org-1/settings/federated-credentials",
      "/organizations/:orgid/settings/federated-credentials",
      <FederatedCredentials />
    );

    expect(await screen.findByText("https://issuer.test")).toHaveClass("resource-mono");
    expect(await screen.findByText("No claim conditions")).toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: "Delete federated credential CI_TEAM" }));
    const dialog = await screen.findByRole("dialog");
    expect(within(dialog).getByRole("button", { name: "Delete federated credential" })).toBeDisabled();
  });

  it("adds a claim condition with Enter without submitting, then saves it", async () => {
    const setMode = jest.fn();
    render(<EditFederatedCredential mode="create" setMode={setMode} loadFederated={jest.fn()} />);

    fireEvent.change(screen.getByLabelText("Team name"), { target: { value: "CI_TEAM" } });
    fireEvent.change(screen.getByLabelText("Issuer URL"), { target: { value: "https://issuer.test" } });
    fireEvent.change(screen.getByLabelText("Audience"), { target: { value: "tk" } });
    fireEvent.change(screen.getByLabelText("Claim key"), { target: { value: "repository_owner" } });
    fireEvent.change(screen.getByLabelText("Value"), { target: { value: "acme" } });
    fireEvent.keyDown(screen.getByLabelText("Value"), { key: "Enter", code: "Enter", keyCode: 13 });

    expect(await within(screen.getByRole("table")).findByText("repository_owner")).toBeInTheDocument();
    expect(axiosInstance.post).not.toHaveBeenCalled();

    fireEvent.click(screen.getByRole("button", { name: "Add federated credential" }));
    await waitFor(() => expect(setMode).toHaveBeenCalledWith("list"));
    expect((axiosInstance.post as jest.Mock).mock.calls.map((call) => call[0])).toEqual([
      "federated",
      "federated/new-1/claims",
    ]);
  });
});

describe("Pull agent settings", () => {
  it("sends capacity without a push URL when pull is available", async () => {
    mockResourceGet.mockImplementation(async (url: string) =>
      url.endsWith("/agents/v1/capabilities") ? { data: { pull: true } } : { data: { data: [] } }
    );
    renderAt("/organizations/org-1/settings/agents", "/organizations/:orgid/settings/agents", <AgentSettings />);
    fireEvent.click((await screen.findAllByRole("button", { name: /Add an agent pool/ }))[0]);
    const dialog = within(await screen.findByRole("dialog"));
    fireEvent.change(dialog.getByLabelText("Name"), { target: { value: "Outbound" } });
    fireEvent.change(dialog.getByLabelText("Description"), { target: { value: "Private network" } });
    fireEvent.click(await dialog.findByText("Pull"));
    fireEvent.change(await dialog.findByRole("spinbutton"), { target: { value: "3" } });
    expect(dialog.queryByLabelText("URL")).toBeNull();
    fireEvent.click(dialog.getByRole("button", { name: "Add agent pool" }));
    await waitFor(() =>
      expect(axiosInstance.post).toHaveBeenCalledWith(
        "organization/org-1/agent",
        {
          data: {
            type: "agent",
            attributes: { name: "Outbound", description: "Private network", dispatchMode: "PULL", maxConcurrency: 3 },
          },
        },
        expect.anything()
      )
    );
  });
});

it("keeps the one-time enrollment response when a runner drains during rotation", async () => {
  mockResourceGet.mockImplementation(async (url: string) => {
    if (url.endsWith("/runners")) return { data: [{ id: "runner", state: "ACTIVE", lastSeen: Date.now() }] };
    if (url.endsWith("/capabilities")) return { data: { pull: true } };
    return { data: { data: [{ id: "agent", attributes: { name: "pool", dispatchMode: "PULL", maxConcurrency: 1 } }] } };
  });
  let finish!: () => void;
  const rotation = new Promise<void>((resolve) => {
    finish = resolve;
  });
  jest.mocked(axiosInstance.post).mockImplementationOnce(async () => {
    await rotation;
    return { data: { token: "one-time-example" } };
  });
  renderAt("/organizations/org-1/settings/agents", "/organizations/:orgid/settings/agents", <AgentSettings />);
  fireEvent.click(await screen.findByRole("button", { name: "Manage runners" }));
  fireEvent.click(await screen.findByRole("button", { name: "Generate enrollment token" }));
  fireEvent.click(await screen.findByRole("button", { name: "OK" }));
  fireEvent.click(await screen.findByRole("button", { name: "Drain" }));
  await act(async () => finish());
  expect(await screen.findByText("one-time-example")).toBeInTheDocument();
});

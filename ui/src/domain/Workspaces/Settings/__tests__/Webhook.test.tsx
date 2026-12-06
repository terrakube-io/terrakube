import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { MemoryRouter } from "react-router-dom";
import { WorkspaceWebhook } from "../Webhook";
import axiosInstance from "../../../../config/axiosConfig";
import { VcsType } from "../../../types";

jest.mock("../../../../config/axiosConfig", () => ({
  __esModule: true,
  default: { get: jest.fn(), post: jest.fn(), patch: jest.fn(), delete: jest.fn() },
  getErrorMessage: (err: any) => err?.message || "Error",
}));
jest.mock("../../Workspaces", () => ({ atomicHeader: {} }));
let uuidCount = 0;
jest
  .spyOn(crypto, "randomUUID")
  .mockImplementation(() => `uuid-${++uuidCount}` as ReturnType<typeof crypto.randomUUID>);

const workspace = (relationships: Record<string, unknown> = {}) =>
  ({
    id: "ws-1",
    attributes: { name: "prod" },
    relationships: { organization: { data: { id: "org-1" } }, ...relationships },
  }) as any;

const withVcs = workspace({
  vcs: { data: { type: "vcs", id: "vcs-1" } },
  webhook: { data: { type: "webhook", id: "hook-1" } },
});

const templates = [{ id: "tpl-1", type: "template", attributes: { name: "Plan and apply" } }] as any;

const renderWebhook = (ws = withVcs) =>
  render(
    <MemoryRouter>
      <WorkspaceWebhook workspace={ws} vcsProvider={VcsType.GITHUB} orgTemplates={templates} manageWorkspace />
    </MemoryRouter>
  );

beforeEach(() => {
  jest.clearAllMocks();
  (axiosInstance.get as jest.Mock).mockImplementation((url: string) =>
    Promise.resolve(
      url.endsWith("/events")
        ? {
            data: {
              data: [
                {
                  id: "ev-1",
                  attributes: {
                    priority: 1,
                    event: "PUSH",
                    branch: "main",
                    path: "terraform/*",
                    pathType: "PATTERN",
                    templateId: "tpl-1",
                  },
                },
              ],
            },
          }
        : { data: { data: { attributes: { remoteHookId: "4242", migratedV2: false } } } }
    )
  );
  (axiosInstance.post as jest.Mock).mockResolvedValue({ status: 200 });
  (axiosInstance.delete as jest.Mock).mockResolvedValue({ status: 204 });
});

describe("WorkspaceWebhook", () => {
  it("explains that webhooks need a VCS connection instead of offering the switch", () => {
    renderWebhook(workspace());

    expect(screen.getByText(/Webhooks need a VCS connection/)).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Choose a VCS provider in General settings" })).toHaveAttribute(
      "href",
      "/organizations/org-1/workspaces/ws-1/settings/general"
    );
    expect(screen.queryByRole("switch")).not.toBeInTheDocument();
    expect(axiosInstance.get).not.toHaveBeenCalled();
  });

  it("summarizes each trigger in one row and labels every control", async () => {
    renderWebhook();

    expect(screen.getByRole("switch", { name: "Enable webhook" })).toBeChecked();
    expect(await screen.findByText("Triggers (1)")).toBeInTheDocument();
    expect(screen.getByLabelText("Webhook ID")).toHaveValue("hook-1");
    expect(screen.getByLabelText("Repository webhook ID")).toHaveValue("4242");
    const row = screen.getByRole("listitem");
    expect(row).toHaveTextContent("Push · main · terraform/* → Plan and apply");

    const edit = within(row).getByRole("button", { name: "Edit trigger 1" });
    expect(edit).toHaveAttribute("aria-expanded", "false");
    fireEvent.click(edit);
    expect(edit).toHaveAttribute("aria-expanded", "true");

    for (const label of ["Event", "Branches", "Paths", "Template"]) {
      expect(screen.getByLabelText(label)).toBeVisible();
    }
    expect(screen.getByRole("radio", { name: /^Wildcards/ })).toBeChecked();
    expect(screen.getByRole("radio", { name: /^Regex/ })).toBeInTheDocument();
    expect(screen.getByRole("radio", { name: /^Any file/ })).toBeInTheDocument();
  });

  it("confirms a delete and sends it only when the webhook is saved", async () => {
    renderWebhook();
    await screen.findByText("Triggers (1)");

    fireEvent.click(screen.getByRole("button", { name: "Delete trigger 1" }));
    const dialog = await screen.findByRole("dialog");
    expect(within(dialog).getByText("Delete trigger")).toBeInTheDocument();
    fireEvent.click(within(dialog).getByRole("button", { name: "Delete" }));

    await waitFor(() => expect(screen.queryByRole("listitem")).not.toBeInTheDocument());
    expect(axiosInstance.delete).not.toHaveBeenCalled();

    // An empty list is not saveable: the error is shown inline.
    fireEvent.click(screen.getByRole("button", { name: "Save webhook" }));
    expect(await screen.findByText("Add at least one trigger.")).toBeInTheDocument();
    expect(axiosInstance.delete).not.toHaveBeenCalled();
  });

  it("deletes removed triggers and saves the rest in one atomic request", async () => {
    (axiosInstance.get as jest.Mock).mockImplementation((url: string) =>
      Promise.resolve(
        url.endsWith("/events")
          ? {
              data: {
                data: ["ev-1", "ev-2"].map((id, i) => ({
                  id,
                  attributes: {
                    priority: i + 1,
                    event: "PUSH",
                    branch: `b${i}`,
                    path: "x/*",
                    pathType: "PATTERN",
                    templateId: "tpl-1",
                  },
                })),
              },
            }
          : { data: { data: { attributes: { remoteHookId: "4242" } } } }
      )
    );
    renderWebhook();
    await screen.findByText("Triggers (2)");

    fireEvent.click(screen.getByRole("button", { name: "Delete trigger 1" }));
    fireEvent.click(within(await screen.findByRole("dialog")).getByRole("button", { name: "Delete" }));
    fireEvent.click(screen.getByRole("button", { name: "Save webhook" }));

    await waitFor(() => expect(axiosInstance.post).toHaveBeenCalledTimes(1));
    expect(axiosInstance.delete).not.toHaveBeenCalled();
    const ops = (axiosInstance.post as jest.Mock).mock.calls[0][1]["atomic:operations"];
    expect(ops[0]).toEqual({ op: "remove", href: "/organization/org-1/workspace/ws-1/webhook/hook-1/events/ev-1" });
    expect(ops[1].relationships.events.data).toEqual([{ type: "webhook_event", id: "ev-2" }]);
    expect(ops.slice(2).map((op: any) => [op.op, op.data.id])).toEqual([["update", "ev-2"]]);
  });

  it("keeps a deletion pending when the save fails, so the next save sends it again", async () => {
    (axiosInstance.get as jest.Mock).mockImplementation((url: string) =>
      Promise.resolve(
        url.endsWith("/events")
          ? {
              data: {
                data: ["ev-1", "ev-2"].map((id, i) => ({
                  id,
                  attributes: {
                    priority: i + 1,
                    event: "PUSH",
                    branch: `b${i}`,
                    path: "x/*",
                    pathType: "PATTERN",
                    templateId: "tpl-1",
                  },
                })),
              },
            }
          : { data: { data: { attributes: { remoteHookId: "4242" } } } }
      )
    );
    (axiosInstance.post as jest.Mock).mockRejectedValueOnce(new Error("Invalid value"));
    renderWebhook();
    await screen.findByText("Triggers (2)");

    fireEvent.click(screen.getByRole("button", { name: "Delete trigger 1" }));
    fireEvent.click(within(await screen.findByRole("dialog")).getByRole("button", { name: "Delete" }));
    fireEvent.click(screen.getByRole("button", { name: "Save webhook" }));
    expect(await screen.findByText("Couldn't save the webhook: Invalid value")).toBeInTheDocument();
    expect(axiosInstance.delete).not.toHaveBeenCalled();

    fireEvent.click(screen.getByRole("button", { name: "Save webhook" }));
    await waitFor(() => expect(axiosInstance.post).toHaveBeenCalledTimes(2));
    const ops = (axiosInstance.post as jest.Mock).mock.calls[1][1]["atomic:operations"];
    expect(ops[0]).toEqual({ op: "remove", href: "/organization/org-1/workspace/ws-1/webhook/hook-1/events/ev-1" });
  });

  it("shows required-field errors inline on a new trigger", async () => {
    renderWebhook(workspace({ vcs: { data: { type: "vcs", id: "vcs-1" } } }));

    const toggle = screen.getByRole("switch", { name: "Enable webhook" });
    expect(toggle).not.toBeChecked();
    fireEvent.click(toggle);
    fireEvent.click(screen.getByRole("button", { name: "Save webhook" }));

    expect(await screen.findByText("Choose an event.")).toBeInTheDocument();
    expect(screen.getByText("Enter at least one branch regex.")).toBeInTheDocument();
    expect(screen.getByText("Choose a template.")).toBeInTheDocument();
    expect(axiosInstance.post).not.toHaveBeenCalled();
  });

  describe("shared webhook", () => {
    const patch = () => axiosInstance.patch as jest.Mock;
    const mockWebhook = (attributes: Record<string, unknown>) =>
      (axiosInstance.get as jest.Mock).mockImplementation((url: string) =>
        Promise.resolve(
          url.endsWith("/events")
            ? { data: { data: [] } }
            : { data: { data: { attributes: { remoteHookId: "4242", ...attributes } } } }
        )
      );

    it("migrates a dedicated webhook to a shared one", async () => {
      patch().mockResolvedValue({ status: 200 });
      renderWebhook();
      await screen.findByText("Triggers (1)");

      fireEvent.click(screen.getByRole("button", { name: "Migrate to shared webhook" }));
      fireEvent.click(await screen.findByRole("button", { name: "Migrate" }));

      await waitFor(() => expect(patch()).toHaveBeenCalledTimes(1));
      expect(patch().mock.calls[0][1].data.attributes).toEqual({ migratedV2: true });
      expect(await screen.findByText("Shared with every workspace on this repository.")).toBeInTheDocument();
      expect(screen.queryByLabelText("Repository webhook ID")).not.toBeInTheDocument();
    });

    it("does not allow switching a shared v2 webhook back to v1", async () => {
      mockWebhook({ migratedV2: true, remoteHookId: null });
      renderWebhook();

      expect(await screen.findByText("Shared with every workspace on this repository.")).toBeInTheDocument();
      expect(screen.queryByRole("button", { name: /Switch to a webhook for this workspace/i })).not.toBeInTheDocument();
      expect(screen.queryByRole("button", { name: /Migrate to shared webhook/i })).not.toBeInTheDocument();
    });

    it.each([
      [{ migratedV2: true, remoteHookId: null, syncError: "The VCS connection does not have permission." }],
      [{ migratedV2: false, remoteHookId: "1", syncError: "Migration failed" }],
    ])("says why the repository webhook could not be synced (%p)", async (attributes) => {
      mockWebhook(attributes);
      renderWebhook();

      expect(await screen.findByText("The repository webhook is not working")).toBeInTheDocument();
      expect(screen.getByText(new RegExp(String(attributes.syncError)))).toBeInTheDocument();
    });

    it("shows an info notice while the shared webhook is pending initial setup", async () => {
      mockWebhook({ migratedV2: true, remoteHookId: null, syncError: "Pending shared repository webhook sync." });
      renderWebhook();

      expect(await screen.findByText("Setting up the shared webhook…")).toBeInTheDocument();
      expect(screen.queryByText("The repository webhook is not working")).not.toBeInTheDocument();
    });

    it.each([
      [{ migratedV2: true, remoteHookId: null, syncError: null }],
      [{ migratedV2: false, remoteHookId: "1", syncError: null }],
    ])("shows no sync problem when syncError is absent (%p)", async (attributes) => {
      mockWebhook(attributes);
      renderWebhook();

      await screen.findByLabelText("Webhook ID");
      expect(screen.queryByText("The repository webhook is not working")).not.toBeInTheDocument();
    });

    it("always creates a new webhook as a shared v2 webhook", async () => {
      renderWebhook(workspace({ vcs: { data: { type: "vcs", id: "vcs-1" } } }));
      fireEvent.click(screen.getByRole("switch", { name: "Enable webhook" }));

      expect(
        screen.queryByRole("checkbox", { name: "Share one webhook across this repository" })
      ).not.toBeInTheDocument();

      fireEvent.click(await screen.findByLabelText("Any branch"));
      fireEvent.mouseDown(screen.getByLabelText("Event"));
      fireEvent.click(await screen.findByTitle("Push"));
      fireEvent.mouseDown(screen.getByLabelText("Template"));
      fireEvent.click(await screen.findByTitle("Plan and apply"));
      fireEvent.click(screen.getByRole("button", { name: "Save webhook" }));

      await waitFor(() => expect(axiosInstance.post).toHaveBeenCalledTimes(1));
      const ops = (axiosInstance.post as jest.Mock).mock.calls[0][1]["atomic:operations"];
      expect(ops[0]).toMatchObject({ op: "add", data: { type: "webhook", attributes: { migratedV2: true } } });
    });

    it("offers shared webhook for Bitbucket", async () => {
      render(
        <MemoryRouter>
          <WorkspaceWebhook
            workspace={withVcs}
            vcsProvider={VcsType.BITBUCKET}
            orgTemplates={templates}
            manageWorkspace
          />
        </MemoryRouter>
      );
      await screen.findByText("Triggers (1)");

      expect(screen.getByRole("button", { name: /Migrate to shared webhook/i })).toBeInTheDocument();
    });

    it("offers no shared webhook for a provider that can't share one", async () => {
      render(
        <MemoryRouter>
          <WorkspaceWebhook workspace={withVcs} vcsProvider={VcsType.PUBLIC} orgTemplates={templates} manageWorkspace />
        </MemoryRouter>
      );
      await screen.findByText("Triggers (1)");

      expect(screen.queryByRole("button", { name: /shared webhook/i })).not.toBeInTheDocument();
    });
  });

  describe("triggers", () => {
    const loadEvents = (events: Record<string, unknown>[]) =>
      (axiosInstance.get as jest.Mock).mockImplementation((url: string) =>
        Promise.resolve(
          url.endsWith("/events")
            ? { data: { data: events.map((attributes, i) => ({ id: `ev-${i + 1}`, attributes })) } }
            : { data: { data: { attributes: { remoteHookId: "4242" } } } }
        )
      );
    const base = { event: "PUSH", templateId: "tpl-1", pathType: "REGEX", prWorkflowEnabled: false };
    const savedOps = () => (axiosInstance.post as jest.Mock).mock.calls[0][1]["atomic:operations"];

    it("shows each regex as its own chip and sends them back comma-separated", async () => {
      loadEvents([{ ...base, priority: 0, branch: "master", path: "^environments/.*$,^modules/.*$" }]);
      renderWebhook();
      await screen.findByText("Triggers (1)");

      fireEvent.click(screen.getByRole("button", { name: "Edit trigger 1" }));
      expect(screen.getByText("^environments/.*$")).toBeInTheDocument();
      expect(screen.getByText("^modules/.*$")).toBeInTheDocument();
      expect(screen.getByRole("radio", { name: /^Regex/ })).toBeChecked();

      fireEvent.click(screen.getByRole("button", { name: "Save webhook" }));
      await waitFor(() => expect(axiosInstance.post).toHaveBeenCalledTimes(1));
      expect(savedOps()[1].data.attributes).toMatchObject({
        priority: 1,
        branch: "master",
        path: "^environments/.*$,^modules/.*$",
        pathType: "REGEX",
      });
    });

    it("loads and saves the approved pull request requirement of apply by comment", async () => {
      loadEvents([
        {
          ...base,
          event: "PULL_REQUEST",
          priority: 0,
          branch: "main",
          path: "**",
          pathType: "PATTERN",
          prWorkflowEnabled: true,
          prApplyEnabled: true,
          prApplyRequirement: "APPROVED",
        },
      ]);
      renderWebhook();
      await screen.findByText("Triggers (1)");
      expect(screen.getByText(/Apply by comment once approved/)).toBeInTheDocument();

      fireEvent.click(screen.getByRole("button", { name: "Edit trigger 1" }));
      const requireApproval = screen.getByRole("checkbox", { name: /Require an approved pull request/ });
      expect(requireApproval).toBeChecked();
      fireEvent.click(requireApproval);

      fireEvent.click(screen.getByRole("button", { name: "Save webhook" }));
      await waitFor(() => expect(axiosInstance.post).toHaveBeenCalledTimes(1));
      expect(savedOps()[1].data.attributes).toMatchObject({ prApplyEnabled: true, prApplyRequirement: "WRITE" });
    });

    it("shows the approved pull request requirement as required when the organization asks for it", async () => {
      const event = {
        ...base,
        event: "PULL_REQUEST",
        priority: 0,
        branch: "main",
        path: "**",
        pathType: "PATTERN",
        prWorkflowEnabled: true,
        prApplyEnabled: true,
        prApplyRequirement: "WRITE",
      };
      (axiosInstance.get as jest.Mock).mockImplementation((url: string) =>
        Promise.resolve(
          url.endsWith("/events")
            ? { data: { data: [{ id: "ev-1", attributes: event }] } }
            : url.startsWith("organization/org-1?")
              ? { data: { data: { attributes: { prApplyMinRequirement: "APPROVED" } } } }
              : { data: { data: { attributes: { remoteHookId: "4242" } } } }
        )
      );
      renderWebhook();
      await screen.findByText(/Apply by comment once approved/);

      fireEvent.click(screen.getByRole("button", { name: "Edit trigger 1" }));
      const requireApproval = screen.getByRole("checkbox", { name: /Require an approved pull request/ });
      expect(requireApproval).toBeChecked();
      expect(requireApproval).toBeDisabled();
      expect(screen.getByText(/Required by the organization settings/)).toBeInTheDocument();

      // The trigger keeps its own setting; the organization minimum is applied by the API.
      fireEvent.click(screen.getByRole("button", { name: "Save webhook" }));
      await waitFor(() => expect(axiosInstance.post).toHaveBeenCalledTimes(1));
      expect(savedOps()[1].data.attributes).toMatchObject({ prApplyRequirement: "WRITE" });
    });

    it("says so when the organization setting cannot be read", async () => {
      (axiosInstance.get as jest.Mock).mockImplementation((url: string) =>
        url.startsWith("organization/org-1?")
          ? Promise.reject(new Error("forbidden"))
          : Promise.resolve(
              url.endsWith("/events")
                ? {
                    data: {
                      data: [
                        {
                          id: "ev-1",
                          attributes: {
                            ...base,
                            event: "PULL_REQUEST",
                            priority: 0,
                            branch: "main",
                            path: "**",
                            pathType: "PATTERN",
                            prWorkflowEnabled: true,
                            prApplyEnabled: true,
                          },
                        },
                      ],
                    },
                  }
                : { data: { data: { attributes: { remoteHookId: "4242" } } } }
            )
      );
      renderWebhook();
      await screen.findByText("Triggers (1)");

      fireEvent.click(screen.getByRole("button", { name: "Edit trigger 1" }));
      expect(await screen.findByText(/Couldn't read the organization setting/)).toBeInTheDocument();
      expect(screen.getByRole("checkbox", { name: /Require an approved pull request/ })).toBeEnabled();
    });

    it("shows every apply trigger as needing approval when one of them requires it", async () => {
      const prTrigger = {
        ...base,
        event: "PULL_REQUEST",
        path: "**",
        pathType: "PATTERN",
        prWorkflowEnabled: true,
        prApplyEnabled: true,
      };
      loadEvents([
        { ...prTrigger, priority: 0, branch: "main", prApplyRequirement: "APPROVED" },
        { ...prTrigger, priority: 1, branch: "release/.*", prApplyRequirement: "WRITE" },
      ]);
      renderWebhook();
      await screen.findByText("Triggers (2)");

      expect(screen.getAllByText(/Apply by comment once approved/)).toHaveLength(2);
      fireEvent.click(screen.getByRole("button", { name: "Edit trigger 2" }));
      expect(screen.getByText(/Another pull request trigger of this workspace requires it/)).toBeInTheDocument();

      // A trigger that cannot start an apply is not covered, so it does not get the note.
      fireEvent.click(screen.getByRole("checkbox", { name: /Allow apply from a pull request comment/ }));
      await waitFor(() =>
        expect(screen.queryByText(/Another pull request trigger of this workspace requires it/)).not.toBeInTheDocument()
      );
    });

    it("keeps the approved pull request requirement when apply by comment is turned off", async () => {
      loadEvents([
        {
          ...base,
          event: "PULL_REQUEST",
          priority: 0,
          branch: "main",
          path: "**",
          pathType: "PATTERN",
          prWorkflowEnabled: true,
          prApplyEnabled: true,
          prApplyRequirement: "APPROVED",
        },
      ]);
      renderWebhook();
      await screen.findByText("Triggers (1)");

      fireEvent.click(screen.getByRole("button", { name: "Edit trigger 1" }));
      fireEvent.click(screen.getByRole("checkbox", { name: /Allow apply from a pull request comment/ }));
      // A security setting is not downgraded as a side effect: the API ignores it while apply is off.
      await waitFor(() =>
        expect(screen.getByRole("checkbox", { name: /Allow apply from a pull request comment/ })).not.toBeChecked()
      );
      const requireApproval = screen.getByRole("checkbox", { name: /Require an approved pull request/ });
      expect(requireApproval).toBeChecked();
      await waitFor(() => expect(requireApproval).toBeDisabled());

      fireEvent.click(screen.getByRole("button", { name: "Save webhook" }));
      await waitFor(() => expect(axiosInstance.post).toHaveBeenCalledTimes(1));
      expect(savedOps()[1].data.attributes).toMatchObject({ prApplyEnabled: false, prApplyRequirement: "APPROVED" });
    });

    it("says apply works from the UI only when the VCS provider's approvals cannot be checked", async () => {
      loadEvents([
        {
          ...base,
          event: "PULL_REQUEST",
          priority: 0,
          branch: "main",
          path: "**",
          pathType: "PATTERN",
          prWorkflowEnabled: true,
          prApplyEnabled: true,
          prApplyRequirement: "APPROVED",
        },
      ]);
      render(
        <MemoryRouter>
          <WorkspaceWebhook
            workspace={withVcs}
            vcsProvider={VcsType.BITBUCKET}
            orgTemplates={templates}
            manageWorkspace
          />
        </MemoryRouter>
      );

      expect(await screen.findByText(/Apply from the UI only: approvals cannot be checked/)).toBeInTheDocument();
      expect(screen.queryByText(/Apply by comment once approved/)).not.toBeInTheDocument();
    });

    it("only offers the approved pull request requirement when apply by comment is on", async () => {
      loadEvents([{ ...base, event: "PULL_REQUEST", priority: 0, branch: "main", path: "*", prWorkflowEnabled: true }]);
      renderWebhook();
      await screen.findByText("Triggers (1)");

      fireEvent.click(screen.getByRole("button", { name: "Edit trigger 1" }));
      expect(screen.getByRole("checkbox", { name: /Require an approved pull request/ })).toBeDisabled();
    });

    it("rejects an invalid regex and says which one", async () => {
      loadEvents([{ ...base, priority: 0, branch: "main", path: "terraform/(" }]);
      renderWebhook();
      await screen.findByText("Triggers (1)");

      fireEvent.click(screen.getByRole("button", { name: "Save webhook" }));

      expect(await screen.findByText('"terraform/(" is not a valid regex.')).toBeInTheDocument();
      expect(axiosInstance.post).not.toHaveBeenCalled();
    });

    it("tests a sample against the whole value", async () => {
      loadEvents([{ ...base, priority: 0, branch: "release/.*", path: "modules/.*" }]);
      renderWebhook();
      await screen.findByText("Triggers (1)");
      fireEvent.click(screen.getByRole("button", { name: "Edit trigger 1" }));
      fireEvent.click(screen.getByText("Test patterns"));

      fireEvent.change(screen.getByLabelText("Try a branch name"), { target: { value: "release/1.2" } });
      expect(screen.getByText("Matches release/.*")).toBeInTheDocument();
      fireEvent.change(screen.getByLabelText("Try a file path"), { target: { value: "docs/modules/a.tf" } });
      expect(screen.getByText("No pattern matches.")).toBeInTheDocument();
    });

    it("warns, without blocking, when a wildcard is typed into a regex", async () => {
      loadEvents([{ ...base, priority: 0, branch: "main", path: "environments/*" }]);
      renderWebhook();
      await screen.findByText("Triggers (1)");

      fireEvent.click(screen.getByRole("button", { name: "Save webhook" }));

      expect(await screen.findByText(/means a slash repeated, not any file/)).toBeInTheDocument();
      expect(screen.getByText(/Use "environments\/\.\*"/)).toBeInTheDocument();
      await waitFor(() => expect(axiosInstance.post).toHaveBeenCalledTimes(1));
    });

    it("saves 'any branch' and 'any file' as catch-all patterns and loads them back", async () => {
      loadEvents([{ ...base, priority: 0, branch: ".*", path: "**", pathType: "PATTERN" }]);
      renderWebhook();
      await screen.findByText("Triggers (1)");

      expect(screen.getByRole("listitem")).toHaveTextContent("Push · any branch · any file → Plan and apply");
      fireEvent.click(screen.getByRole("button", { name: "Save webhook" }));
      await waitFor(() => expect(axiosInstance.post).toHaveBeenCalledTimes(1));
      expect(savedOps()[1].data.attributes).toMatchObject({ branch: ".*", path: "**", pathType: "PATTERN" });
    });

    it("hides the path filter for a release", async () => {
      loadEvents([{ ...base, event: "RELEASE", priority: 0, branch: "v.*", path: "**", pathType: "PATTERN" }]);
      renderWebhook();
      await screen.findByText("Triggers (1)");
      fireEvent.click(screen.getByRole("button", { name: "Edit trigger 1" }));

      expect(screen.getByLabelText("Release tags")).toBeInTheDocument();
      expect(screen.queryByText("Changed files")).not.toBeInTheDocument();
    });

    it("saves the list order as the priority", async () => {
      loadEvents([
        { ...base, priority: 5, branch: "first", path: "a/*", pathType: "PATTERN" },
        { ...base, priority: 9, branch: "second", path: "b/*", pathType: "PATTERN" },
      ]);
      renderWebhook();
      await screen.findByText("Triggers (2)");

      fireEvent.click(screen.getByRole("button", { name: "Check trigger 2 earlier" }));
      fireEvent.click(screen.getByRole("button", { name: "Save webhook" }));

      await waitFor(() => expect(axiosInstance.post).toHaveBeenCalledTimes(1));
      expect(
        savedOps()
          .slice(1)
          .map((op: any) => [op.data.id, op.data.attributes.priority])
      ).toEqual([
        ["ev-2", 1],
        ["ev-1", 2],
      ]);
    });

    it("duplicates a trigger as a new unsaved one", async () => {
      loadEvents([{ ...base, priority: 0, branch: "main", path: "a/*", pathType: "PATTERN" }]);
      renderWebhook();
      await screen.findByText("Triggers (1)");

      fireEvent.click(screen.getByRole("button", { name: "Duplicate trigger 1" }));

      expect(await screen.findByText("Triggers (2)")).toBeInTheDocument();
      expect(screen.getAllByRole("listitem")[1]).toHaveTextContent("Not saved");
    });
  });

  describe("on a workspace that restricts apply to its configured branch", () => {
    const restricted = (branch = "main") => {
      const ws = JSON.parse(JSON.stringify(withVcs));
      ws.attributes = { name: "prod", branch, restrictApplyToConfiguredBranch: true };
      return ws;
    };
    const mockEvent = (attributes: Record<string, unknown>) =>
      (axiosInstance.get as jest.Mock).mockImplementation((url: string) =>
        Promise.resolve(
          url.endsWith("/events")
            ? {
                data: {
                  data: [{ id: "ev-1", attributes: { priority: 1, path: "*", templateId: "tpl-1", ...attributes } }],
                },
              }
            : { data: { data: { attributes: { remoteHookId: "4242", migratedV2: false } } } }
        )
      );
    const openTrigger = async () => {
      fireEvent.click(await screen.findByRole("button", { name: "Edit trigger 1" }));
    };

    it("warns that a pull request trigger with a template that applies starts no run, and turns off apply by comment", async () => {
      mockEvent({ event: "PULL_REQUEST", branch: "main", prWorkflowEnabled: true, prApplyEnabled: true });
      renderWebhook(restricted());
      await openTrigger();

      expect(screen.getByText(/a pull request can only run a plan-only template/)).toBeInTheDocument();
      expect(screen.getByRole("checkbox", { name: /Allow apply from a pull request comment/ })).toBeDisabled();
    });

    it("warns about a push trigger that matches other branches than the workspace branch", async () => {
      mockEvent({ event: "PUSH", branch: "main,develop" });
      renderWebhook(restricted());
      await openTrigger();

      expect(
        screen.getByText(/A push to any other branch this trigger matches will not start a run/)
      ).toBeInTheDocument();
    });

    it("says nothing for a push trigger on the workspace branch only", async () => {
      mockEvent({ event: "PUSH", branch: "main" });
      renderWebhook(restricted());
      await openTrigger();

      expect(screen.queryByText(/will not start a run/)).not.toBeInTheDocument();
    });

    it("says nothing for a release trigger", async () => {
      mockEvent({ event: "RELEASE", branch: "*" });
      renderWebhook(restricted());
      await openTrigger();

      expect(screen.queryByText(/will not start a run/)).not.toBeInTheDocument();
    });

    it("mentions PR source branch name in branch helper text for pull request trigger", async () => {
      mockEvent({ event: "PULL_REQUEST", branch: "main" });
      renderWebhook();
      await openTrigger();

      expect(screen.getByText(/Regexes matching the whole PR source branch name/)).toBeInTheDocument();
    });
  });
});

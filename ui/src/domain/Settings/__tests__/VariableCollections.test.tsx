import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { MemoryRouter, Route, Routes } from "react-router-dom";
import axiosInstance from "../../../config/axiosConfig";
import { VariableCollectionsSettings } from "../VariableCollections";
import { CreateEditCollection } from "../CreateEditCollection";

jest.mock("../../../config/axiosConfig", () => ({
  __esModule: true,
  default: { get: jest.fn(), post: jest.fn(), patch: jest.fn(), delete: jest.fn() },
  getErrorMessage: (err: any) => err?.message || "Error",
}));

const collection = { id: "col-1", attributes: { name: "aws-credentials", description: "AWS settings", priority: 20 } };
const variable = {
  id: "item-1",
  attributes: { key: "AWS_REGION", value: "eu-west-1", category: "ENV", hcl: false, sensitive: false },
};

const mockGet = (collections: unknown[], items: unknown[] = []) =>
  (axiosInstance.get as jest.Mock).mockImplementation((url: string) => {
    if (url.endsWith("/item")) return Promise.resolve({ data: { data: items } });
    if (url.endsWith("/reference")) return Promise.resolve({ data: { data: [] } });
    if (url.endsWith("/workspace?fields[workspace]=name")) return Promise.resolve({ data: { data: [] } });
    if (/\/collection\/col-\d+$/.test(url)) return Promise.resolve({ data: { data: collection } });
    return Promise.resolve({ data: { data: collections } });
  });

const renderAt = (path: string) =>
  render(
    <MemoryRouter initialEntries={[path]}>
      <Routes>
        <Route path="/organizations/:orgid/settings/collection" element={<VariableCollectionsSettings />} />
        <Route path="/organizations/:orgid/settings/collection/new" element={<CreateEditCollection mode="create" />} />
        <Route
          path="/organizations/:orgid/settings/collection/edit/:collectionid"
          element={<CreateEditCollection mode="edit" />}
        />
      </Routes>
    </MemoryRouter>
  );

describe("VariableCollectionsSettings", () => {
  beforeEach(() => jest.clearAllMocks());

  it("shows an empty state with one create action", async () => {
    mockGet([]);
    renderAt("/organizations/org-1/settings/collection");

    expect(await screen.findByText(/no variable collections in this organization/)).toBeInTheDocument();
    expect(screen.getAllByRole("link", { name: /Create variable collection/ })).toHaveLength(1);
  });

  it("lists collections with a count and confirms deletion", async () => {
    mockGet([collection]);
    (axiosInstance.delete as jest.Mock).mockResolvedValue({});
    renderAt("/organizations/org-1/settings/collection");

    expect(await screen.findByRole("heading", { name: "Collections (1)" })).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "aws-credentials" })).toHaveAttribute(
      "href",
      "/organizations/org-1/settings/collection/edit/col-1"
    );

    fireEvent.click(screen.getByRole("button", { name: "Delete variable collection aws-credentials" }));
    expect(axiosInstance.delete).not.toHaveBeenCalled();
    fireEvent.click(await screen.findByRole("button", { name: "Delete variable collection" }));

    await waitFor(() => expect(axiosInstance.delete).toHaveBeenCalledWith("organization/org-1/collection/col-1"));
  });
});

describe("CreateEditCollection", () => {
  beforeEach(() => jest.clearAllMocks());

  it.each([
    ["create", "/organizations/org-1/settings/collection/new"],
    ["edit", "/organizations/org-1/settings/collection/edit/col-1"],
  ])("asks only for workspace names for the picker in %s mode", async (_mode, path) => {
    mockGet([collection]);
    renderAt(path);

    await waitFor(() =>
      expect(axiosInstance.get).toHaveBeenCalledWith("organization/org-1/workspace?fields[workspace]=name")
    );
    expect(axiosInstance.get).not.toHaveBeenCalledWith("organization/org-1/workspace");
  });

  it("explains which variable sources and collection scopes take precedence", async () => {
    mockGet([]);
    renderAt("/organizations/org-1/settings/collection/new");

    const priority = await screen.findByLabelText("Priority");
    expect(priority).toHaveAccessibleDescription(
      /for the same category and key, workspace variables override organization globals\. Both override collections/i
    );
    expect(priority).toHaveAccessibleDescription(/workspace, then project, then organization/i);
    expect(priority).toHaveAccessibleDescription(/higher priority wins within the same scope/i);
    expect(priority).toHaveAccessibleDescription(/if priorities tie, the lowest collection ID wins/i);
    expect(screen.getByLabelText("Workspaces")).toHaveAccessibleDescription(/through their project or organization/i);
  });

  it("opens the new collection after creating it", async () => {
    mockGet([]);
    (axiosInstance.post as jest.Mock).mockResolvedValue({ data: { data: { id: "col-9" } } });
    renderAt("/organizations/org-1/settings/collection/new");

    fireEvent.change(await screen.findByLabelText("Name"), { target: { value: "datadog" } });
    fireEvent.click(screen.getByRole("button", { name: "Create variable collection" }));

    await waitFor(() =>
      expect(axiosInstance.post).toHaveBeenCalledWith(
        "organization/org-1/collection",
        { data: { type: "collection", attributes: { name: "datadog", description: "", priority: 10 } } },
        expect.anything()
      )
    );
    expect(await screen.findByRole("heading", { name: "Edit variable collection" })).toBeInTheDocument();
  });

  it("does not submit a description longer than the API accepts", async () => {
    mockGet([]);
    renderAt("/organizations/org-1/settings/collection/new");

    fireEvent.change(await screen.findByLabelText("Name"), { target: { value: "collection" } });
    fireEvent.change(screen.getByLabelText("Description"), { target: { value: "x".repeat(513) } });
    fireEvent.click(screen.getByRole("button", { name: "Create variable collection" }));

    expect(await screen.findByText(/512 characters/)).toBeInTheDocument();
    expect(axiosInstance.post).not.toHaveBeenCalled();
  });

  it("confirms before deleting a variable", async () => {
    mockGet([collection], [variable]);
    (axiosInstance.delete as jest.Mock).mockResolvedValue({});
    renderAt("/organizations/org-1/settings/collection/edit/col-1");

    expect(await screen.findByRole("heading", { name: "Variables (1)" })).toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: "Delete variable AWS_REGION" }));
    expect(axiosInstance.delete).not.toHaveBeenCalled();

    const dialog = await screen.findByRole("dialog");
    fireEvent.click(within(dialog).getByRole("button", { name: "Delete variable" }));
    await waitFor(() =>
      expect(axiosInstance.delete).toHaveBeenCalledWith("organization/org-1/collection/col-1/item/item-1")
    );
  });

  it("deletes the collection from the edit page after the name is typed, then returns to the list", async () => {
    mockGet([collection], [variable]);
    (axiosInstance.delete as jest.Mock).mockResolvedValue({});
    renderAt("/organizations/org-1/settings/collection/edit/col-1");

    fireEvent.click(await screen.findByRole("button", { name: "Delete this variable collection" }));
    const dialog = await screen.findByRole("dialog");
    expect(dialog).toHaveTextContent("its workspaces stop receiving these variables");
    const confirm = within(dialog).getByRole("button", { name: "Delete this variable collection" });
    expect(confirm).toBeDisabled();
    fireEvent.change(within(dialog).getByLabelText("Type the name to confirm"), {
      target: { value: "aws-credentials" },
    });
    fireEvent.click(confirm);

    expect(await screen.findByRole("heading", { name: "Variable collections" })).toBeInTheDocument();
    expect((axiosInstance.delete as jest.Mock).mock.calls.map(([url]) => url)).toEqual([
      "organization/org-1/collection/col-1/item/item-1",
      "organization/org-1/collection/col-1",
    ]);
  });

  it("disables the collection delete without the manage collections permission", async () => {
    mockGet([collection]);
    render(
      <MemoryRouter initialEntries={["/organizations/org-1/settings/collection/edit/col-1"]}>
        <Routes>
          <Route
            path="/organizations/:orgid/settings/collection/edit/:collectionid"
            element={<CreateEditCollection mode="edit" managePermission={false} />}
          />
        </Routes>
      </MemoryRouter>
    );

    expect(await screen.findByRole("button", { name: "Delete this variable collection" })).toBeDisabled();
  });
  describe("applying a collection to the whole organization", () => {
    const withReferences = (references: unknown[]) =>
      (axiosInstance.get as jest.Mock).mockImplementation((url: string) => {
        if (url.endsWith("/item")) return Promise.resolve({ data: { data: [] } });
        if (url.endsWith("/reference")) return Promise.resolve({ data: { data: references } });
        if (url.endsWith("/workspace?fields[workspace]=name")) return Promise.resolve({ data: { data: [] } });
        return Promise.resolve({ data: { data: collection } });
      });

    it("asks first, then attaches it with the organization scope", async () => {
      withReferences([]);
      (axiosInstance.post as jest.Mock).mockResolvedValue({ data: { data: { id: "ref-9" } } });
      renderAt("/organizations/org-1/settings/collection/edit/col-1");

      const toggle = await screen.findByRole("switch", { name: "Whole organization" });
      fireEvent.click(toggle);
      expect(axiosInstance.post).not.toHaveBeenCalled();
      fireEvent.click(await screen.findByRole("button", { name: "Apply to organization" }));

      await waitFor(() =>
        expect(axiosInstance.post).toHaveBeenCalledWith(
          "organization/org-1/collection/col-1/reference",
          expect.objectContaining({
            data: expect.objectContaining({ attributes: expect.objectContaining({ scope: "ORGANIZATION" }) }),
          }),
          expect.anything()
        )
      );
      await waitFor(() => expect(toggle).toBeChecked());
    });

    it("asks first, then removes the organization reference and no other", async () => {
      withReferences([
        { id: "ref-ws", attributes: { scope: "WORKSPACE" }, relationships: { workspace: { data: { id: "w1" } } } },
        { id: "ref-org", attributes: { scope: "ORGANIZATION" } },
      ]);
      (axiosInstance.delete as jest.Mock).mockResolvedValue({});
      renderAt("/organizations/org-1/settings/collection/edit/col-1");

      const toggle = await screen.findByRole("switch", { name: "Whole organization" });
      await waitFor(() => expect(toggle).toBeChecked());
      fireEvent.click(toggle);
      expect(axiosInstance.delete).not.toHaveBeenCalled();
      fireEvent.click(await screen.findByRole("button", { name: "Stop applying" }));

      await waitFor(() =>
        expect(axiosInstance.delete).toHaveBeenCalledWith("organization/org-1/collection/col-1/reference/ref-org")
      );
      expect(axiosInstance.delete).toHaveBeenCalledTimes(1);
    });
  });
});

import { act, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { axe, toHaveNoViolations } from "jest-axe";
import { Link, MemoryRouter, Route, Routes } from "react-router-dom";
import { ModuleDetails } from "../Details";

expect.extend(toHaveNoViolations);

const first = "11111111-1111-4111-8111-111111111111";
const second = "22222222-2222-4222-8222-222222222222";
const revision = "a".repeat(40);
const stable = {
  id: "v1",
  type: "module_version",
  attributes: { version: "1.0.0", gitTag: "v1.0.0", commit: revision, status: "active" },
};
const mockRead = jest.fn();
const mockAux = jest.fn();
const mockPost = jest.fn();
const mockWrite = jest.fn();
let mockManager = true;
let mockLoading = false;

jest.mock("@/modules/permissions/useOrgPermissions", () => ({
  useOrgPermissions: () => ({ permissions: { manageModule: mockManager }, loading: mockLoading }),
}));
jest.mock("@/config/axiosConfig", () => ({
  __esModule: true,
  default: {
    get: (...args: unknown[]) => mockRead(...args),
    patch: (...args: unknown[]) => mockWrite(...args),
    delete: (...args: unknown[]) => mockWrite(...args),
  },
  axiosAuxiliary: {
    get: (...args: unknown[]) => mockAux(...args),
    post: (...args: unknown[]) => mockPost(...args),
    delete: (...args: unknown[]) => mockWrite(...args),
  },
  getErrorMessage: (error: Error) => error.message,
}));

beforeEach(() => {
  jest.resetAllMocks();
  mockManager = true;
  mockLoading = false;
  mockRead.mockImplementation((url: string) =>
    Promise.resolve({
      data: {
        data: {
          id: "m1",
          type: "module",
          attributes: {
            name: "network",
            provider: "aws",
            registryPath: url.includes(second) ? "other/network/aws" : "acme/network/aws",
            latestVersion: "1.0.0",
          },
        },
        included: [stable],
      },
    })
  );
  mockAux.mockImplementation((url: string) => {
    if (url.includes("/details"))
      return Promise.resolve({ data: { submodules: [], readme: null, resources: [], variables: [], outputs: [] } });
    if (url.includes("fields[module]"))
      return Promise.resolve({ data: { data: { attributes: { refreshRevision: 0 } } } });
    return Promise.resolve({ data: { data: [], meta: { page: { totalRecords: 0 } } } });
  });
});

function page() {
  return (
    <MemoryRouter initialEntries={[`/organizations/${first}/registry/m1`]}>
      <Link to={`/organizations/${second}/registry/m1`}>Switch organization</Link>
      <Routes>
        <Route path="/organizations/:orgid/registry/:id" element={<ModuleDetails organizationName="acme" />} />
      </Routes>
    </MemoryRouter>
  );
}

async function openAction(action: RegExp) {
  fireEvent.click(await screen.findByRole("button", { name: /Manage module/ }));
  fireEvent.click(await screen.findByRole("menuitem", { name: action }));
  return screen.findByRole("dialog");
}

it("withholds every management control while organization permissions are loading", async () => {
  mockLoading = true;
  const view = render(page());
  fireEvent.click(await screen.findByRole("button", { name: /Manage module/ }));
  const menu = within(await screen.findByRole("menu"));
  expect(menu.queryAllByRole("menuitem")).toHaveLength(1);
  expect(menu.getByRole("menuitem", { name: /Delete module/ })).toHaveAttribute("aria-disabled", "true");
  expect(screen.queryByRole("button", { name: "Check for new versions" })).not.toBeInTheDocument();
  mockLoading = false;
  await act(async () => {
    view.rerender(page());
  });
  expect(menu.getAllByRole("menuitem")).toHaveLength(4);
  expect(screen.getByRole("button", { name: "Check for new versions" })).toBeEnabled();
});

it.each([/Publish preview/, /Share module/, /Change status/, /Delete module/])(
  "closes %s when membership changes and does not reopen it on return",
  async (action) => {
    const view = render(page());
    await openAction(action);
    mockManager = false;
    await act(async () => {
      view.rerender(page());
    });
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    mockManager = true;
    await act(async () => {
      view.rerender(page());
    });
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    expect(mockPost).not.toHaveBeenCalled();
    expect(mockWrite).not.toHaveBeenCalled();
  }
);

it("discards metadata belonging to another module", async () => {
  mockRead.mockResolvedValueOnce({
    data: { data: { id: "old", attributes: { name: "old", registryPath: "private/old/aws" } }, included: [stable] },
  });
  render(page());
  expect(await screen.findByText("The module response does not match this page.")).toBeInTheDocument();
  expect(screen.queryByRole("button", { name: /Manage module/ })).not.toBeInTheDocument();
  expect(mockAux).not.toHaveBeenCalled();
});

it("does not carry a reviewed branch to the same module ID in another organization", async () => {
  render(page());
  await openAction(/Publish preview/);
  fireEvent.change(screen.getByLabelText("Branch"), { target: { value: "private/branch" } });
  fireEvent.click(screen.getByText("Switch organization"));
  expect(await screen.findByRole("region", { name: "Usage" })).toHaveTextContent("other/network/aws");
  expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
  await openAction(/Publish preview/);
  expect(screen.getByLabelText("Branch")).toHaveValue("");
  expect(mockPost).not.toHaveBeenCalled();
});

it("aborts a pending version check when a manager loses access", async () => {
  let complete!: () => void;
  mockPost.mockImplementationOnce(
    () =>
      new Promise<void>((resolve) => {
        complete = resolve;
      })
  );
  const view = render(page());
  fireEvent.click(await screen.findByRole("button", { name: "Check for new versions" }));
  await waitFor(() => expect(mockPost).toHaveBeenCalledTimes(1));
  const signal = mockPost.mock.calls[0][2].signal;
  expect(screen.getByRole("status")).toHaveTextContent("Checking for new module versions.");
  mockManager = false;
  await act(async () => {
    view.rerender(page());
  });
  expect(signal.aborted).toBe(true);
  await act(async () => complete());
  expect(screen.queryByRole("button", { name: /versions/ })).not.toBeInTheDocument();
  expect(mockRead).toHaveBeenCalledTimes(1);
});

it("opens module management from the keyboard and makes the publisher form accessible", async () => {
  const { container } = render(page());
  await screen.findByText("This module has no README.");
  await act(async () => {
    expect(await axe(container)).toHaveNoViolations();
  });
  const manage = screen.getByRole("button", { name: "Manage module" });
  expect(manage).toHaveAttribute("aria-expanded", "false");
  act(() => manage.focus());
  await userEvent.keyboard("{Enter}");
  const preview = await screen.findByRole("menuitem", { name: /Publish preview/ });
  await waitFor(() => expect(preview).toHaveFocus());
  expect(manage).toHaveAttribute("aria-expanded", "true");
  // rc-menu dispatches its Enter action from KeyboardEvent.which.
  const allowDefault = fireEvent.keyDown(preview, { key: "Enter", code: "Enter", which: 13, keyCode: 13 });
  expect(allowDefault).toBe(false);
  const dialog = await screen.findByRole("dialog");
  expect(manage).toHaveAttribute("aria-expanded", "false");
  await act(async () => {
    expect(await axe(dialog)).toHaveNoViolations();
  });
  fireEvent.click(within(dialog).getByRole("button", { name: "Cancel" }));
  expect(manage).toHaveFocus();
  await userEvent.keyboard("{ArrowDown}");
  await waitFor(() => expect(screen.getByRole("menuitem", { name: /Publish preview/ })).toHaveFocus());
  fireEvent.keyDown(window, { key: "Escape", code: "Escape", which: 27, keyCode: 27 });
  expect(manage).toHaveFocus();
}, 20_000);

it("labels the sharing drawer and confirmation for keyboard and screen reader users", async () => {
  render(page());
  const drawer = await openAction(/Share module/);
  const target = await screen.findByLabelText("Organization ID");
  await act(async () => {
    expect(await axe(drawer)).toHaveNoViolations();
  });
  fireEvent.change(target, { target: { value: second } });
  act(() => target.focus());
  await userEvent.keyboard("{Enter}");
  const confirmation = await screen.findByText("Share this module?");
  expect(confirmation).toBeInTheDocument();
  await act(async () => {
    expect(await axe(confirmation.closest('[role="dialog"]') as HTMLElement)).toHaveNoViolations();
  });
  expect(mockPost).not.toHaveBeenCalled();
}, 20_000);

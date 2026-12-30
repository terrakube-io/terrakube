import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import SavedViews from "../SavedViews";
import { addView, loadViews, removeView } from "../viewStore";

const mockProfile = { iss: "https://id.example.test", sub: "alice" };
jest.mock("@/config/authConfig", () => ({
  useAuth: () => ({ isAuthenticated: true, user: { profile: mockProfile } }),
}));

describe("SavedViews", () => {
  beforeEach(() => {
    mockProfile.iss = "https://id.example.test";
    mockProfile.sub = "alice";
    localStorage.clear();
  });

  const openMenu = () => fireEvent.click(screen.getByRole("button", { name: /View/ }));

  it("cannot save while nothing is filtered, and says what to do first", async () => {
    render(<SavedViews orgid="org" currentQuery="" onApply={jest.fn()} />);

    openMenu();

    const item = await screen.findByRole("menuitem", { name: /Save current view/ });
    expect(item).toHaveAttribute("aria-disabled", "true");
    expect(item.closest("[title]")).toHaveAttribute("title", "Filter or sort the list first");
  });

  const saveAs = async (name: string) => {
    openMenu();
    fireEvent.click(await screen.findByRole("menuitem", { name: "Save current view…" }));
    fireEvent.change(await screen.findByLabelText("View name"), { target: { value: name } });
    fireEvent.click(screen.getByRole("button", { name: "Save view" }));
  };

  it("saves the current view and applies it from the menu", async () => {
    const onApply = jest.fn();
    render(<SavedViews orgid="org" currentQuery="chip=attention" onApply={onApply} />);

    await saveAs("Failing");
    openMenu();
    fireEvent.click(await screen.findByText("Failing"));

    expect(onApply).toHaveBeenCalledWith("chip=attention");
  });

  it("explains a duplicate name instead of saving it twice", async () => {
    render(<SavedViews orgid="org" currentQuery="chip=attention" onApply={jest.fn()} />);

    await saveAs("Failing");
    await saveAs("failing");

    expect(await screen.findByText("A view with this name exists.")).toBeInTheDocument();
  });

  it("leaves a view open to retry if this browser cannot save it", async () => {
    render(<SavedViews orgid="org" currentQuery="q=orders" onApply={jest.fn()} />);
    const storage = jest.spyOn(Storage.prototype, "setItem").mockImplementationOnce(() => {
      throw new DOMException("No space", "QuotaExceededError");
    });
    try {
      await saveAs("Orders");
      expect(await screen.findByText("This browser could not save the change.")).toBeInTheDocument();
      expect(screen.getByLabelText("View name")).toHaveValue("Orders");
      fireEvent.click(screen.getByRole("button", { name: "Save view" }));
      expect(screen.getByRole("button", { name: "View: Orders" })).toBeInTheDocument();
    } finally {
      storage.mockRestore();
    }
  });

  it("deletes a view without applying it", async () => {
    const onApply = jest.fn();
    render(<SavedViews orgid="org" currentQuery="chip=attention" onApply={onApply} />);

    await saveAs("Failing");
    openMenu();
    fireEvent.click(await screen.findByRole("menuitem", { name: /Delete a view/ }));
    fireEvent.click(await screen.findByRole("button", { name: "Delete view Failing" }));

    expect(onApply).not.toHaveBeenCalled();
    await waitFor(() => expect(screen.getByRole("button", { name: /View/ })).not.toHaveTextContent("(1)"));
  });

  it("brings a deleted view back with Undo", async () => {
    render(<SavedViews orgid="org" currentQuery="chip=attention" onApply={jest.fn()} />);

    await saveAs("Failing");
    openMenu();
    fireEvent.click(await screen.findByRole("menuitem", { name: /Delete a view/ }));
    fireEvent.click(await screen.findByRole("button", { name: "Delete view Failing" }));
    fireEvent.click(await screen.findByRole("button", { name: "Undo" }));

    // The restored view is the one the list is showing, so the button names it.
    await waitFor(() => expect(screen.getByRole("button", { name: /View/ })).toHaveTextContent("View: Failing"));
  });

  it("keeps focus on Undo inside the dialog and offers it until the dialog closes", async () => {
    render(<SavedViews orgid="org" currentQuery="q=orders" onApply={jest.fn()} />);
    await saveAs("Orders");
    openMenu();
    fireEvent.click(await screen.findByRole("menuitem", { name: /Delete a view/ }));
    const remove = await screen.findByRole("button", { name: "Delete view Orders" });
    const dialog = within(screen.getByRole("dialog"));
    expect(dialog.getByText("Delete a saved view")).toBeInTheDocument();
    remove.focus();
    fireEvent.click(remove);
    const undo = dialog.getByRole("button", { name: "Undo" });
    expect(undo).toHaveFocus();
    fireEvent.click(undo);
    expect(dialog.getByRole("button", { name: "Delete view Orders" })).toHaveFocus();
    fireEvent.click(remove);
    fireEvent.click(dialog.getByText("Close"));
    await waitFor(() => expect(screen.queryByRole("button", { name: "Undo" })).not.toBeInTheDocument());
  });

  it("does not overwrite a filter saved with the same name in another tab", async () => {
    const scope = { orgid: "org", account: JSON.stringify([mockProfile.iss, mockProfile.sub]) };
    render(<SavedViews orgid={scope.orgid} currentQuery="q=orders" onApply={jest.fn()} />);
    await saveAs("Orders");
    openMenu();
    fireEvent.click(await screen.findByRole("menuitem", { name: /Delete a view/ }));
    fireEvent.click(await screen.findByRole("button", { name: "Delete view Orders" }));

    addView(scope, "orders", "q=ledger");
    const undo = screen.getByRole("button", { name: "Undo" });
    fireEvent.click(undo);
    expect(await screen.findByText(/Could not restore Orders/)).toBeInTheDocument();
    expect(loadViews(scope)).toEqual([{ name: "orders", query: "q=ledger" }]);

    removeView(scope, "orders");
    fireEvent.click(undo);
    expect(loadViews(scope)).toEqual([{ name: "Orders", query: "q=orders" }]);
    expect(screen.queryByText(/Could not restore Orders/)).not.toBeInTheDocument();
  });

  const openTwoViews = async () => {
    const scope = { orgid: "org", account: JSON.stringify([mockProfile.iss, mockProfile.sub]) };
    addView(scope, "Orders", "q=old");
    addView(scope, "Payments", "q=card");
    render(<SavedViews orgid={scope.orgid} currentQuery="" onApply={jest.fn()} />);
    openMenu();
    fireEvent.click(await screen.findByRole("menuitem", { name: /Delete a view/ }));
    await screen.findByRole("button", { name: "Delete view Orders" });
    return scope;
  };

  it("keeps Undo on a deleted row when a different deletion picks up a reused name", async () => {
    const scope = await openTwoViews();
    const orders = screen.getByRole("button", { name: "Delete view Orders" });
    fireEvent.click(orders);
    addView(scope, "Orders", "q=new");
    fireEvent.click(screen.getByRole("button", { name: "Delete view Payments" }));

    expect(orders).toHaveAccessibleName("Undo");
    fireEvent.click(orders);
    expect(await screen.findByText(/Could not restore Orders/)).toBeInTheDocument();
    expect(orders).toHaveAccessibleName("Undo");
    expect(loadViews(scope)).toEqual([{ name: "Orders", query: "q=new" }]);
  });

  it("restores the query that was deleted even if it changed while the dialog was open", async () => {
    const scope = await openTwoViews();
    removeView(scope, "Orders");
    addView(scope, "Orders", "q=new");
    fireEvent.click(screen.getByRole("button", { name: "Delete view Payments" }));
    const orders = screen.getByRole("button", { name: "Delete view Orders" });
    fireEvent.click(orders);

    expect(loadViews(scope)).toEqual([]);
    fireEvent.click(orders);
    expect(loadViews(scope)).toEqual([{ name: "Orders", query: "q=new" }]);
    expect(screen.getByRole("button", { name: "Undo" })).toHaveAccessibleDescription("Deleted Payments");
  });

  it("does not offer to restore a view already removed in another tab", async () => {
    const scope = await openTwoViews();
    removeView(scope, "Orders");
    fireEvent.click(screen.getByRole("button", { name: "Delete view Orders" }));

    expect(screen.queryByRole("button", { name: "Undo" })).not.toBeInTheDocument();
    expect(await screen.findByText(/Could not delete Orders/)).toBeInTheDocument();
    expect(loadViews(scope)).toEqual([{ name: "Payments", query: "q=card" }]);
  });

  it("keeps the same action after failed storage writes and allows a retry", async () => {
    const scope = await openTwoViews();
    const orders = screen.getByRole("button", { name: "Delete view Orders" });
    const storage = jest.spyOn(Storage.prototype, "setItem");
    const full = () => {
      throw new DOMException("No space", "QuotaExceededError");
    };
    try {
      storage.mockImplementationOnce(full);
      fireEvent.click(orders);
      expect(screen.getByText(/Could not delete Orders/)).toBeInTheDocument();
      expect(orders).toHaveAccessibleName("Delete view Orders");
      expect(loadViews(scope)).toHaveLength(2);
      fireEvent.click(orders);

      storage.mockImplementationOnce(full);
      fireEvent.click(orders);
      expect(screen.getByText(/Could not restore Orders/)).toBeInTheDocument();
      expect(orders).toHaveAccessibleName("Undo");
      expect(loadViews(scope)).toHaveLength(1);
      fireEvent.click(orders);
      expect(orders).toHaveAccessibleName("Delete view Orders");
      expect(loadViews(scope)).toContainEqual({ name: "Orders", query: "q=old" });
    } finally {
      storage.mockRestore();
    }
  });

  it("names the applied view on the button, and goes back to the count once the list differs from it", async () => {
    const { rerender } = render(<SavedViews orgid="org" currentQuery="chip=attention" onApply={jest.fn()} />);
    await saveAs("Failing");
    expect(screen.getByRole("button", { name: /View/ })).toHaveTextContent("View: Failing");

    rerender(<SavedViews orgid="org" currentQuery="chip=attention&sort=name" onApply={jest.fn()} />);

    expect(screen.getByRole("button", { name: /View/ })).toHaveTextContent("Views (1)");
  });

  it("shows the views of the organization it is now in, not the one it was in", async () => {
    const { rerender } = render(<SavedViews orgid="a" currentQuery="chip=attention" onApply={jest.fn()} />);
    await saveAs("Failing");

    rerender(<SavedViews orgid="b" currentQuery="chip=attention" onApply={jest.fn()} />);
    openMenu();
    expect(await screen.findByText("No saved views yet")).toBeInTheDocument();
    expect(screen.queryByText("Failing")).not.toBeInTheDocument();

    rerender(<SavedViews orgid="a" currentQuery="chip=attention" onApply={jest.fn()} />);
    openMenu();
    expect(await screen.findByText("Failing")).toBeInTheDocument();
  });

  it("removes every Undo action when the organization changes, so none can write into the new one", async () => {
    const { rerender } = render(<SavedViews orgid="a" currentQuery="chip=attention" onApply={jest.fn()} />);
    await saveAs("First");
    await saveAs("Second");
    openMenu();
    fireEvent.click(await screen.findByRole("menuitem", { name: /Delete a view/ }));
    for (const name of ["First", "Second"]) {
      fireEvent.click(await screen.findByRole("button", { name: `Delete view ${name}` }));
    }
    expect(await screen.findAllByRole("button", { name: "Undo" })).toHaveLength(2);

    rerender(<SavedViews orgid="b" currentQuery="chip=attention" onApply={jest.fn()} />);

    await waitFor(() => expect(screen.queryAllByRole("button", { name: "Undo" })).toHaveLength(0));
    openMenu();
    expect(await screen.findByText("No saved views yet")).toBeInTheDocument();
  });

  it("keeps filters separate on account and issuer changes in the same organization", async () => {
    const props = { orgid: "org", currentQuery: "q=orders", onApply: jest.fn() };
    const { rerender } = render(<SavedViews {...props} />);
    await saveAs("Alice's orders");

    mockProfile.sub = "bob";
    rerender(<SavedViews {...props} />);
    openMenu();
    expect(await screen.findByText("No saved views yet")).toBeInTheDocument();
    expect(screen.queryByText("Alice's orders")).not.toBeInTheDocument();
    mockProfile.sub = "alice";
    mockProfile.iss = "https://elsewhere.example.test";
    rerender(<SavedViews {...props} />);
    openMenu();
    expect(await screen.findByText("No saved views yet")).toBeInTheDocument();

    mockProfile.iss = "https://id.example.test";
    rerender(<SavedViews {...props} />);
    openMenu();
    fireEvent.click(await screen.findByText("Alice's orders"));
    expect(props.onApply).toHaveBeenCalledWith("q=orders");
  });

  it("leaves browser-wide views unassigned and starts with an empty menu", async () => {
    const oldKey = "terrakube-saved-views:projects:org";
    const previous = JSON.stringify([{ name: "Unassigned filter", query: "q=orders" }]);
    localStorage.setItem(oldKey, previous);
    render(<SavedViews orgid="org" currentQuery="q=ledger" onApply={jest.fn()} />);
    openMenu();
    expect(await screen.findByText("No saved views yet")).toBeInTheDocument();
    expect(localStorage.getItem(oldKey)).toBe(previous);
  });

  it("closes an unfinished view when the account changes and waits for an identity", async () => {
    const props = { orgid: "org", currentQuery: "q=orders", onApply: jest.fn() };
    const { rerender } = render(<SavedViews {...props} />);
    openMenu();
    fireEvent.click(await screen.findByRole("menuitem", { name: "Save current view…" }));
    fireEvent.change(await screen.findByLabelText("View name"), { target: { value: "Draft" } });
    mockProfile.sub = "";
    rerender(<SavedViews {...props} />);
    expect(screen.queryByDisplayValue("Draft")).not.toBeInTheDocument();
    expect(screen.queryByRole("button", { name: /Views/ })).not.toBeInTheDocument();
    expect(localStorage.length).toBe(0);
  });

  it("limits the name field to the length the store accepts", async () => {
    render(<SavedViews orgid="org" currentQuery="chip=attention" onApply={jest.fn()} />);

    openMenu();
    fireEvent.click(await screen.findByRole("menuitem", { name: "Save current view…" }));

    expect(await screen.findByLabelText("View name")).toHaveAttribute("maxlength", "40");
    expect(screen.getByText(/stay in this browser/)).toBeInTheDocument();
  });
});

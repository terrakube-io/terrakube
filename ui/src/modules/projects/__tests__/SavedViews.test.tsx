import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import SavedViews from "../SavedViews";

describe("SavedViews", () => {
  beforeEach(() => localStorage.clear());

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

  it("removes every Undo toast when the organization changes, so none can write into the new one", async () => {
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

  it("limits the name field to the length the store accepts", async () => {
    render(<SavedViews orgid="org" currentQuery="chip=attention" onApply={jest.fn()} />);

    openMenu();
    fireEvent.click(await screen.findByRole("menuitem", { name: "Save current view…" }));

    expect(await screen.findByLabelText("View name")).toHaveAttribute("maxlength", "40");
    expect(screen.getByText(/stay in this browser/)).toBeInTheDocument();
  });
});

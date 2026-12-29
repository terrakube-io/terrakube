import { createRef } from "react";
import { act, fireEvent, render } from "@testing-library/react";
import { ResourceRowViewport, ResourceRowViewportHandle, ResourceRowViewportProps } from "../ResourceRowViewport";

// jsdom provides no real layout (clientHeight/getBoundingClientRect always report 0) and the
// global ResizeObserver stub (jest.setup.ts) never actually invokes its callback, so in this
// environment the component always falls back to the estimated row height for every row - it
// behaves as a deterministic fixed-height virtualizer here. That's enough to verify windowing,
// overscan and scroll-driven recomputation; real-height correction only runs in a real browser.
describe("ResourceRowViewport", () => {
  const makeRows = (count: number) => Array.from({ length: count }, (_, i) => `row-${i}`);

  const renderViewport = (rowCount: number, overrides: Partial<ResourceRowViewportProps<string>> = {}) => {
    const rows = makeRows(rowCount);
    const utils = render(
      <ResourceRowViewport
        rows={rows}
        getKey={(row) => row}
        renderRow={(row) => <span data-testid={row}>{row}</span>}
        estimatedRowHeight={40}
        overscan={5}
        {...overrides}
      />
    );
    return { rows, ...utils };
  };

  it("renders only a bounded window of rows for a large list, not all of them", () => {
    const { container } = renderViewport(10_000);

    const rendered = container.querySelectorAll("[data-testid]");
    expect(rendered.length).toBeGreaterThan(0);
    expect(rendered.length).toBeLessThan(200);
  });

  it("renders every row of a small list, matching pre-virtualization behavior", () => {
    const { container, rows } = renderViewport(3);

    const rendered = container.querySelectorAll("[data-testid]");
    expect(rendered.length).toBe(rows.length);
  });

  it("sizes the spacer to the full estimated height of every row", () => {
    const { container } = renderViewport(1_000, { estimatedRowHeight: 40 });

    const spacer = container.querySelector(".resource-row-viewport-spacer") as HTMLElement;
    expect(spacer.style.height).toBe("40000px");
  });

  it("renders a different window of rows after scrolling", () => {
    const { container } = renderViewport(10_000, { estimatedRowHeight: 40, overscan: 2 });
    const viewport = container.querySelector(".resource-row-viewport") as HTMLElement;

    const initialIds = Array.from(container.querySelectorAll("[data-testid]")).map((el) =>
      el.getAttribute("data-testid")
    );
    expect(initialIds).toContain("row-0");

    // The viewport never scrolls itself; the page does, which moves the viewport up the window.
    viewport.getBoundingClientRect = () => ({ top: -40_000 }) as DOMRect;
    fireEvent.scroll(document);

    const scrolledIds = Array.from(container.querySelectorAll("[data-testid]")).map((el) =>
      el.getAttribute("data-testid")
    );
    expect(scrolledIds).not.toContain("row-0");
    expect(scrolledIds).toContain("row-1000");
  });

  it("windows against an overflow ancestor that scrolls, not the viewport itself", () => {
    const rows = makeRows(10_000);
    const { container } = render(
      <div data-testid="scroller" style={{ overflowY: "auto" }}>
        <ResourceRowViewport
          rows={rows}
          getKey={(row) => row}
          renderRow={(row) => <span data-testid={row}>{row}</span>}
          estimatedRowHeight={40}
          overscan={2}
        />
      </div>
    );
    const scroller = container.querySelector("[data-testid=scroller]") as HTMLElement;
    const viewport = container.querySelector(".resource-row-viewport") as HTMLElement;
    scroller.getBoundingClientRect = () => ({ top: 100 }) as DOMRect;
    Object.defineProperty(scroller, "clientHeight", { value: 400 });
    viewport.getBoundingClientRect = () => ({ top: 100 - 80_000 }) as DOMRect;
    fireEvent.scroll(scroller);

    const ids = Array.from(container.querySelectorAll("span[data-testid]")).map((el) => el.getAttribute("data-testid"));
    expect(ids).toContain("row-2000");
    expect(ids).toContain("row-2009");
    expect(ids).not.toContain("row-1990");
    expect(ids).not.toContain("row-2020");
  });

  it("scrolls the page to a row outside the window and mounts it", () => {
    const handle = createRef<ResourceRowViewportHandle>();
    const { container } = renderViewport(10_000, { handleRef: handle });
    const viewport = container.querySelector(".resource-row-viewport") as HTMLElement;
    const scrollTo = jest.spyOn(window, "scrollTo").mockImplementation(((options: ScrollToOptions) => {
      viewport.getBoundingClientRect = () => ({ top: -(options.top ?? 0) }) as DOMRect;
    }) as typeof window.scrollTo);

    let found = false;
    act(() => {
      found = handle.current!.scrollToKey("row-9000");
    });

    expect(found).toBe(true);
    expect(scrollTo).toHaveBeenCalledWith({ top: 9000 * 40 });
    expect(container.querySelector("[data-testid=row-9000]")).not.toBeNull();
    expect(handle.current!.scrollToKey("missing")).toBe(false);
    scrollTo.mockRestore();
  });

  it("positions each rendered row at its cumulative offset", () => {
    const { container } = renderViewport(5, { estimatedRowHeight: 40 });

    const rowEls = container.querySelectorAll(".resource-row-viewport-row");
    expect(rowEls.length).toBe(5);
    rowEls.forEach((el, index) => {
      expect((el as HTMLElement).style.top).toBe(`${index * 40}px`);
    });
  });
});

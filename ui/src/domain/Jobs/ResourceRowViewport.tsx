import {
  ReactNode,
  Ref,
  useCallback,
  useImperativeHandle,
  useLayoutEffect,
  useMemo,
  useReducer,
  useRef,
  useState,
} from "react";
import clsx from "classnames";
import "./ResourceRowViewport.css";

export type ResourceRowViewportHandle = {
  /**
   * Scrolls whichever element actually scrolls the list so the row with this key is in view, and
   * mounts it. Returns false when no row has that key. The row is mounted by the next render, so a
   * caller that needs its DOM node should look it up on a following animation frame.
   */
  scrollToKey: (key: string, options?: { block?: "start" | "center" }) => boolean;
};

export type ResourceRowViewportProps<T> = {
  rows: T[];
  getKey: (row: T) => string;
  renderRow: (row: T, index: number) => ReactNode;
  estimatedRowHeight?: number;
  overscan?: number;
  className?: string;
  handleRef?: Ref<ResourceRowViewportHandle>;
};

const DEFAULT_ESTIMATED_ROW_HEIGHT = 40;
const DEFAULT_OVERSCAN = 10;

const clipsVertically = (el: Element) => {
  const overflowY = window.getComputedStyle(el).overflowY;
  return overflowY === "auto" || overflowY === "scroll" || overflowY === "hidden" || overflowY === "overlay";
};

const canScroll = (el: Element) => {
  const overflowY = window.getComputedStyle(el).overflowY;
  return (
    (overflowY === "auto" || overflowY === "scroll" || overflowY === "overlay") && el.scrollHeight > el.clientHeight
  );
};

/**
 * Windowed renderer for resource rows whose height is usually a known estimate (the collapsed
 * header) but can grow once a row is expanded. Confirmed live: StructuredPlanOutput's unvirtualized
 * row list cost ~0.25ms per row, linearly, regardless of content - 21,652 real resources took 5.5s
 * to render. Only rows in (or near) the visible area are mounted, so a plan with tens of thousands
 * of resources renders a bounded number of DOM nodes.
 *
 * The viewport itself does not scroll: it grows to the full list height and the page, or some
 * overflow ancestor, scrolls it. The visible slice is therefore computed from where the viewport
 * sits relative to the browser window and every clipping ancestor, and recomputed on any scroll in
 * the document (captured, since scroll events don't bubble) and on resize.
 *
 * A row's real height is measured after it mounts (ResizeObserver) and cached by key, so an
 * estimate only matters for a row that hasn't rendered yet. Expanding or collapsing a row changes
 * its rendered height, which the same measurement picks up and propagates to every row after it.
 */
export function ResourceRowViewport<T>({
  rows,
  getKey,
  renderRow,
  estimatedRowHeight = DEFAULT_ESTIMATED_ROW_HEIGHT,
  overscan = DEFAULT_OVERSCAN,
  className,
  handleRef,
}: ResourceRowViewportProps<T>) {
  const containerRef = useRef<HTMLDivElement>(null);
  const heightsRef = useRef<Map<string, number>>(new Map());
  // Visible range in viewport coordinates (px from the top of the list).
  const [visibleTop, setVisibleTop] = useState(0);
  const [visibleBottom, setVisibleBottom] = useState(0);
  // Bumped whenever a measured height actually changes, so the memoized offsets below recompute -
  // mutating the ref alone would not trigger React to recompute a useMemo.
  const [heightVersion, bumpHeightVersion] = useReducer((count: number) => count + 1, 0);

  const keys = useMemo(() => rows.map(getKey), [rows, getKey]);

  const recordHeight = useCallback((key: string, height: number) => {
    const rounded = Math.round(height);
    if (rounded <= 0 || heightsRef.current.get(key) === rounded) {
      return;
    }
    heightsRef.current.set(key, rounded);
    bumpHeightVersion();
  }, []);

  // Cumulative offsets: offsets[i] is where row i starts, offsets[rows.length] is the total height.
  const offsets = useMemo(() => {
    const result = new Array<number>(keys.length + 1);
    result[0] = 0;
    for (let i = 0; i < keys.length; i++) {
      const height = heightsRef.current.get(keys[i]) ?? estimatedRowHeight;
      result[i + 1] = result[i] + height;
    }
    return result;
  }, [keys, estimatedRowHeight, heightVersion]);

  const measure = useCallback(() => {
    const el = containerRef.current;
    if (!el) {
      return;
    }
    let top = 0;
    let bottom = window.innerHeight;
    for (let node = el.parentElement; node && node !== document.documentElement; node = node.parentElement) {
      if (node === document.body || !clipsVertically(node)) {
        continue;
      }
      const rect = node.getBoundingClientRect();
      const clipTop = rect.top + node.clientTop;
      top = Math.max(top, clipTop);
      bottom = Math.min(bottom, clipTop + node.clientHeight);
    }
    const listTop = el.getBoundingClientRect().top;
    const relTop = top - listTop;
    setVisibleTop(relTop);
    setVisibleBottom(Math.max(relTop, bottom - listTop));
  }, []);

  useLayoutEffect(() => {
    measure();
  }, [measure, rows, heightVersion]);

  useLayoutEffect(() => {
    document.addEventListener("scroll", measure, { capture: true, passive: true });
    window.addEventListener("resize", measure, { passive: true });
    let observer: ResizeObserver | undefined;
    const el = containerRef.current;
    if (el && typeof ResizeObserver !== "undefined") {
      observer = new ResizeObserver(measure);
      for (let node = el.parentElement; node; node = node.parentElement) {
        if (clipsVertically(node)) {
          observer.observe(node);
        }
      }
    }
    return () => {
      document.removeEventListener("scroll", measure, { capture: true });
      window.removeEventListener("resize", measure);
      observer?.disconnect();
    };
  }, [measure]);

  // First index whose offset is >= target, i.e. the first row that starts at or after target.
  const findIndexAtOrAfter = useCallback(
    (target: number) => {
      let low = 0;
      let high = keys.length;
      while (low < high) {
        const mid = (low + high) >>> 1;
        if (offsets[mid] < target) {
          low = mid + 1;
        } else {
          high = mid;
        }
      }
      return low;
    },
    [offsets, keys.length]
  );

  const latest = useRef({ keys, offsets });
  latest.current = { keys, offsets };

  useImperativeHandle(
    handleRef,
    () => ({
      scrollToKey: (key, options) => {
        const el = containerRef.current;
        const index = latest.current.keys.indexOf(key);
        if (!el || index < 0) {
          return false;
        }
        const rowTop = latest.current.offsets[index];
        const rowHeight = latest.current.offsets[index + 1] - rowTop;
        let scroller: Element | null = el.parentElement;
        while (
          scroller &&
          scroller !== document.body &&
          scroller !== document.documentElement &&
          !canScroll(scroller)
        ) {
          scroller = scroller.parentElement;
        }
        const listTop = el.getBoundingClientRect().top;
        if (scroller && scroller !== document.body && scroller !== document.documentElement) {
          const viewTop = scroller.getBoundingClientRect().top + scroller.clientTop;
          const pad = options?.block === "center" ? Math.max(0, (scroller.clientHeight - rowHeight) / 2) : 0;
          scroller.scrollTop += listTop + rowTop - viewTop - pad;
        } else {
          const pad = options?.block === "center" ? Math.max(0, (window.innerHeight - rowHeight) / 2) : 0;
          window.scrollTo({ top: window.scrollY + listTop + rowTop - pad });
        }
        measure();
        return true;
      },
    }),
    [measure]
  );

  const start = Math.max(0, findIndexAtOrAfter(Math.max(0, visibleTop)) - 1 - overscan);
  const end = Math.min(rows.length, findIndexAtOrAfter(Math.max(0, visibleBottom)) + overscan);
  const totalHeight = offsets[rows.length] ?? 0;

  return (
    <div ref={containerRef} className={clsx("resource-row-viewport", className)}>
      <div className="resource-row-viewport-spacer" style={{ height: totalHeight }}>
        {rows.slice(start, end).map((row, i) => {
          const index = start + i;
          const key = keys[index];
          return (
            <MeasuredRow key={key} rowKey={key} top={offsets[index]} onHeight={recordHeight}>
              {renderRow(row, index)}
            </MeasuredRow>
          );
        })}
      </div>
    </div>
  );
}

type MeasuredRowProps = {
  rowKey: string;
  top: number;
  onHeight: (key: string, height: number) => void;
  children: ReactNode;
};

function MeasuredRow({ rowKey, top, onHeight, children }: MeasuredRowProps) {
  const ref = useRef<HTMLDivElement>(null);

  // Runs after every render (no dependency array), synchronously before the browser paints.
  // A row's content most commonly changes height when it expands/collapses - without this, only
  // the mount-time measurement below and the async ResizeObserver callback would catch that, and
  // the callback fires after paint, so expanding a row visibly overlapped the rows after it for a
  // frame before the observer corrected their position (confirmed live, screenshot showed exactly
  // this). Measuring on every render keeps the correction in the same paint as the content change.
  useLayoutEffect(() => {
    const el = ref.current;
    if (el) {
      onHeight(rowKey, el.getBoundingClientRect().height);
    }
  });

  // Still needed for a height change that isn't driven by a React re-render of this row, such as
  // the window resizing and reflowing wrapped text, or a web font finishing its late load.
  useLayoutEffect(() => {
    const el = ref.current;
    if (!el || typeof ResizeObserver === "undefined") {
      return;
    }
    const observer = new ResizeObserver((entries) => {
      const entry = entries[0];
      if (entry) {
        onHeight(rowKey, entry.contentRect.height);
      }
    });
    observer.observe(el);
    return () => observer.disconnect();
  }, [rowKey, onHeight]);

  return (
    <div ref={ref} className="resource-row-viewport-row" style={{ top }}>
      {children}
    </div>
  );
}

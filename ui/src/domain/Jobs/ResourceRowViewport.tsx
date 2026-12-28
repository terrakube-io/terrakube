import { ReactNode, useCallback, useLayoutEffect, useMemo, useReducer, useRef, useState } from "react";
import clsx from "classnames";
import "./ResourceRowViewport.css";

export type ResourceRowViewportProps<T> = {
  rows: T[];
  getKey: (row: T) => string;
  renderRow: (row: T, index: number) => ReactNode;
  estimatedRowHeight?: number;
  overscan?: number;
  className?: string;
};

const DEFAULT_ESTIMATED_ROW_HEIGHT = 40;
const DEFAULT_OVERSCAN = 10;
// jsdom (tests) never reports a real clientHeight, and a very small fixture (a handful of rows)
// must still render in full the way it did before virtualization, rather than being clipped to an
// arbitrary small window - this floor keeps both cases correct without a special test-only branch.
const MIN_VIEWPORT_HEIGHT = 800;

/**
 * Windowed renderer for resource rows whose height is usually a known estimate (the collapsed
 * header) but can grow once a row is expanded. Confirmed live: StructuredPlanOutput's unvirtualized
 * row list cost ~0.25ms per row, linearly, regardless of content - 21,652 real resources took 5.5s
 * to render. Only rows in (or near) the viewport are mounted, so a plan with tens of thousands of
 * resources renders a bounded number of DOM nodes.
 *
 * A row's real height is measured after it mounts (ResizeObserver) and cached by key, so an
 * estimate only matters for a row that hasn't rendered yet; once it has, subsequent rows use its
 * real height for positioning. Expanding or collapsing a row changes its rendered height, which
 * the same observer picks up and propagates to every row after it - no special-casing of expansion
 * is needed, the mechanism is generic to any reason a row's height changes.
 */
export function ResourceRowViewport<T>({
  rows,
  getKey,
  renderRow,
  estimatedRowHeight = DEFAULT_ESTIMATED_ROW_HEIGHT,
  overscan = DEFAULT_OVERSCAN,
  className,
}: ResourceRowViewportProps<T>) {
  const containerRef = useRef<HTMLDivElement>(null);
  const heightsRef = useRef<Map<string, number>>(new Map());
  const [scrollTop, setScrollTop] = useState(0);
  const [viewportHeight, setViewportHeight] = useState(0);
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
    if (el) {
      setViewportHeight(el.clientHeight);
      setScrollTop(el.scrollTop);
    }
  }, []);

  useLayoutEffect(() => {
    measure();
  }, [measure, rows]);

  useLayoutEffect(() => {
    const el = containerRef.current;
    if (!el || typeof ResizeObserver === "undefined") {
      return;
    }
    const observer = new ResizeObserver(measure);
    observer.observe(el);
    return () => observer.disconnect();
  }, [measure]);

  const handleScroll = useCallback(() => {
    const el = containerRef.current;
    if (!el) {
      return;
    }
    setScrollTop(el.scrollTop);
  }, []);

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

  const effectiveViewportHeight = Math.max(viewportHeight, MIN_VIEWPORT_HEIGHT);
  const rawStart = findIndexAtOrAfter(scrollTop) - 1;
  const start = Math.max(0, rawStart - overscan);
  const rawEnd = findIndexAtOrAfter(scrollTop + effectiveViewportHeight);
  const end = Math.min(rows.length, rawEnd + overscan);
  const totalHeight = offsets[rows.length] ?? 0;

  return (
    <div ref={containerRef} className={clsx("resource-row-viewport", className)} onScroll={handleScroll}>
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

import { useCallback, useEffect, useMemo, useRef, useState, type ReactNode } from "react";
import { AnnouncementContext } from "./AnnouncementStore";
import { fetchAnnouncementsForBanner } from "./announcementService";
import {
  getNextScheduleBoundaryMs,
  isAnnouncementCurrentlyActive,
  MAX_TIMEOUT_MS,
  SCHEDULE_BOUNDARY_SLACK_MS,
  sortAnnouncements,
} from "./announcementUtils";
import {
  dismissAnnouncement,
  getDismissedMap,
  isAnnouncementDismissed,
  type DismissedAnnouncementMap,
} from "./dismissalStorage";
import type { AnnouncementItem } from "./types";

const POLL_INTERVAL_MS = 60_000;

export function AnnouncementProvider({ orgId, children }: { orgId: string | null; children: ReactNode }) {
  const [announcements, setAnnouncements] = useState<AnnouncementItem[]>([]);
  const [clockOffsetMs, setClockOffsetMs] = useState<number>(0);
  const [serverNowMs, setServerNowMs] = useState<number>(() => Date.now());
  const [tick, setTick] = useState<number>(0);
  const [loading, setLoading] = useState<boolean>(true);
  const [dismissedMap, setDismissedMap] = useState<DismissedAnnouncementMap>(() => getDismissedMap());
  const requestSeq = useRef(0);

  const refreshAnnouncements = useCallback(async () => {
    const currentSeq = ++requestSeq.current;
    try {
      const { announcements: fetched, serverTimeMs } = await fetchAnnouncementsForBanner(orgId);
      if (currentSeq !== requestSeq.current) {
        return;
      }
      setAnnouncements(fetched);
      setClockOffsetMs(serverTimeMs - Date.now());
      setServerNowMs(serverTimeMs);
      setTick((t) => t + 1);
    } catch {
      // Auxiliary request fails silently so banner outages never block workspace views
    } finally {
      if (currentSeq === requestSeq.current) {
        setLoading(false);
      }
    }
  }, [orgId]);

  useEffect(() => {
    void refreshAnnouncements();
  }, [refreshAnnouncements]);

  useEffect(() => {
    const intervalId = window.setInterval(() => {
      if (!document.hidden) {
        void refreshAnnouncements();
      }
    }, POLL_INTERVAL_MS);

    const handleVisibilityChange = () => {
      if (!document.hidden) {
        void refreshAnnouncements();
      }
    };
    document.addEventListener("visibilitychange", handleVisibilityChange);

    return () => {
      window.clearInterval(intervalId);
      document.removeEventListener("visibilitychange", handleVisibilityChange);
    };
  }, [refreshAnnouncements]);

  useEffect(() => {
    const nowMs = Date.now() + clockOffsetMs;
    const nextBoundaryMs = getNextScheduleBoundaryMs(announcements, nowMs);
    if (nextBoundaryMs === null) {
      return;
    }
    const timeoutDelay = Math.min(nextBoundaryMs + SCHEDULE_BOUNDARY_SLACK_MS, MAX_TIMEOUT_MS);
    const timeoutId = window.setTimeout(() => {
      setServerNowMs(Date.now() + clockOffsetMs);
      setTick((t) => t + 1);
      void refreshAnnouncements();
    }, timeoutDelay);
    return () => window.clearTimeout(timeoutId);
  }, [announcements, clockOffsetMs, refreshAnnouncements, tick]);

  const visibleAnnouncements = useMemo(() => {
    const currentServerNow = Date.now() + clockOffsetMs;
    const active = announcements.filter(
      (item) => isAnnouncementCurrentlyActive(item, currentServerNow) && !isAnnouncementDismissed(item, dismissedMap)
    );
    return sortAnnouncements(active);
  }, [announcements, clockOffsetMs, dismissedMap, tick]);

  const dismiss = useCallback((item: AnnouncementItem) => {
    if (!item.dismissible) {
      return;
    }
    const nextMap = dismissAnnouncement(item);
    setDismissedMap(nextMap);
  }, []);

  const value = useMemo(
    () => ({
      visibleAnnouncements,
      serverNowMs,
      loading,
      dismiss,
      refreshAnnouncements,
    }),
    [visibleAnnouncements, serverNowMs, loading, dismiss, refreshAnnouncements]
  );

  return <AnnouncementContext.Provider value={value}>{children}</AnnouncementContext.Provider>;
}

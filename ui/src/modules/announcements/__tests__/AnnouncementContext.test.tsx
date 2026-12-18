import { act, render, waitFor } from "@testing-library/react";
import axios from "axios";
import { useContext } from "react";
import { AnnouncementProvider } from "../AnnouncementContext";
import { AnnouncementContext } from "../AnnouncementStore";
import { fetchAnnouncementsForBanner, fetchPublicLoginAnnouncements } from "../announcementService";
import { axiosAuxiliary } from "@/config/axiosConfig";

jest.mock("axios", () => ({
  __esModule: true,
  default: { get: jest.fn() },
}));
jest.mock("@/config/axiosConfig", () => ({
  __esModule: true,
  default: { get: jest.fn(), post: jest.fn(), patch: jest.fn(), delete: jest.fn() },
  axiosAuxiliary: { get: jest.fn() },
}));

const mockAxiosGet = axios.get as jest.Mock;
const mockAuxGet = axiosAuxiliary.get as jest.Mock;

describe("fetchAnnouncementsForBanner", () => {
  beforeEach(() => {
    jest.clearAllMocks();
  });

  it("sends Elide RSQL filter scoped to active global and org announcements when orgId is provided", async () => {
    mockAuxGet.mockResolvedValueOnce({ data: { data: [] }, headers: {} });

    await fetchAnnouncementsForBanner("org-123");

    expect(mockAuxGet).toHaveBeenCalledWith("announcement", {
      auxClass: "announcements",
      params: {
        include: "organization",
        "filter[announcement]": "active==true;(scope==GLOBAL,organization.id==org-123)",
      },
    });
  });

  it("sends Elide RSQL filter scoped to active global announcements when orgId is null", async () => {
    mockAuxGet.mockResolvedValueOnce({ data: { data: [] }, headers: {} });

    await fetchAnnouncementsForBanner(null);

    expect(mockAuxGet).toHaveBeenCalledWith("announcement", {
      auxClass: "announcements",
      params: {
        include: "organization",
        "filter[announcement]": "active==true;scope==GLOBAL",
      },
    });
  });

  it("falls back to body serverTime when x-server-time header is unparseable", async () => {
    mockAxiosGet.mockResolvedValueOnce({
      data: {
        serverTime: "2026-05-01T12:00:00Z",
        announcements: [],
      },
      headers: { "x-server-time": "2026-05-01T12:00:00Z, 2026-05-01T12:00:00Z" },
    });

    const result = await fetchPublicLoginAnnouncements();
    expect(result.serverTimeMs).toBe(Date.parse("2026-05-01T12:00:00Z"));
  });
});

function TestConsumer() {
  const ctx = useContext(AnnouncementContext);
  return <div data-testid="count">{ctx?.visibleAnnouncements.length ?? 0}</div>;
}

describe("AnnouncementProvider polling and visibility", () => {
  beforeEach(() => {
    jest.useFakeTimers();
    jest.clearAllMocks();
    mockAuxGet.mockResolvedValue({ data: { data: [] }, headers: {} });
    Object.defineProperty(document, "hidden", { configurable: true, get: () => false });
  });

  afterEach(() => {
    jest.useRealTimers();
    Object.defineProperty(document, "hidden", { configurable: true, get: () => false });
  });

  it("pauses 60s polling while tab is hidden and refreshes when tab becomes visible", async () => {
    render(
      <AnnouncementProvider orgId="org-1">
        <TestConsumer />
      </AnnouncementProvider>
    );

    await waitFor(() => expect(mockAuxGet).toHaveBeenCalledTimes(1));

    // Hide tab — 60s poll tick should skip network request
    Object.defineProperty(document, "hidden", { configurable: true, get: () => true });
    await act(async () => {
      jest.advanceTimersByTime(60_000);
    });
    expect(mockAuxGet).toHaveBeenCalledTimes(1);

    // Become visible again — visibilitychange triggers immediate refresh
    Object.defineProperty(document, "hidden", { configurable: true, get: () => false });
    await act(async () => {
      document.dispatchEvent(new Event("visibilitychange"));
    });
    await waitFor(() => expect(mockAuxGet).toHaveBeenCalledTimes(2));

    // Next 60s poll tick runs while visible
    await act(async () => {
      jest.advanceTimersByTime(60_000);
    });
    await waitFor(() => expect(mockAuxGet).toHaveBeenCalledTimes(3));
  });

  it("does not enter a tight refetch loop when an active announcement ends in the far future", async () => {
    mockAuxGet.mockResolvedValue({
      data: {
        data: [
          {
            id: "far-future-ann",
            type: "announcement",
            attributes: {
              title: "Long-lived Maintenance Window",
              message: "Active through 2030",
              severity: "WARNING",
              scope: "GLOBAL",
              scheduleType: "SCHEDULED",
              startsAt: "2025-01-01T00:00:00Z",
              endsAt: "2030-12-31T23:59:59Z",
              active: true,
              dismissible: true,
              displayOnLogin: false,
            },
          },
        ],
      },
      headers: { "x-server-time": "2026-05-01T12:00:00Z" },
    });

    render(
      <AnnouncementProvider orgId="org-1">
        <TestConsumer />
      </AnnouncementProvider>
    );

    await waitFor(() => expect(mockAuxGet).toHaveBeenCalledTimes(1));

    await act(async () => {
      jest.advanceTimersByTime(10_000);
    });

    expect(mockAuxGet).toHaveBeenCalledTimes(1);
  });
});

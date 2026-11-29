import { act, render, waitFor } from "@testing-library/react";
import { useContext } from "react";
import { AnnouncementProvider } from "../AnnouncementContext";
import { AnnouncementContext } from "../AnnouncementStore";
import { fetchAnnouncementsForBanner } from "../announcementService";
import { axiosAuxiliary } from "@/config/axiosConfig";

jest.mock("@/config/axiosConfig", () => ({
  __esModule: true,
  default: { get: jest.fn(), post: jest.fn(), patch: jest.fn(), delete: jest.fn() },
  axiosAuxiliary: { get: jest.fn() },
}));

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
});

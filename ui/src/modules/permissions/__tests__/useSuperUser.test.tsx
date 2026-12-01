import { renderHook, waitFor } from "@testing-library/react";
import getUserFromStorage from "@/config/authUser";
import { axiosAuxiliary } from "@/config/axiosConfig";
import { resetSuperUserCache, useSuperUser } from "../useSuperUser";

jest.mock("@/config/authUser", () => ({ __esModule: true, default: jest.fn() }));
jest.mock("@/config/axiosConfig", () => ({
  axiosAuxiliary: { get: jest.fn() },
}));
jest.mock("@/config/apiUrls", () => ({
  apiUrl: (path: string) => `https://api.example.com${path}`,
}));

const mockGetUser = getUserFromStorage as jest.Mock;
const mockAuxGet = axiosAuxiliary.get as jest.Mock;

describe("useSuperUser", () => {
  beforeEach(() => {
    jest.clearAllMocks();
    resetSuperUserCache();
  });

  it("caches positive superuser result for the same access token", async () => {
    mockGetUser.mockReturnValue({ access_token: "token-1" });
    mockAuxGet.mockResolvedValueOnce({ data: { superUser: true } });

    const first = renderHook(() => useSuperUser());
    await waitFor(() => expect(first.result.current.loading).toBe(false));
    expect(first.result.current.isSuperUser).toBe(true);
    expect(mockAuxGet).toHaveBeenCalledTimes(1);
    expect(mockAuxGet).toHaveBeenCalledWith("https://api.example.com/access-token/v1/teams/current-teams", {
      auxClass: "permissions",
    });

    const second = renderHook(() => useSuperUser());
    expect(second.result.current.loading).toBe(false);
    expect(second.result.current.isSuperUser).toBe(true);
    expect(mockAuxGet).toHaveBeenCalledTimes(1);
  });

  it("does not cache false on transient errors so subsequent mounts retry", async () => {
    mockGetUser.mockReturnValue({ access_token: "token-1" });
    mockAuxGet.mockRejectedValueOnce(new Error("503 Service Unavailable"));

    const first = renderHook(() => useSuperUser());
    await waitFor(() => expect(first.result.current.loading).toBe(false));
    expect(first.result.current.isSuperUser).toBe(false);
    expect(mockAuxGet).toHaveBeenCalledTimes(1);

    mockAuxGet.mockResolvedValueOnce({ data: { superUser: true } });
    const second = renderHook(() => useSuperUser());
    await waitFor(() => expect(second.result.current.loading).toBe(false));
    expect(second.result.current.isSuperUser).toBe(true);
    expect(mockAuxGet).toHaveBeenCalledTimes(2);
  });

  it("re-queries when the access token changes", async () => {
    mockGetUser.mockReturnValue({ access_token: "token-a" });
    mockAuxGet.mockResolvedValueOnce({ data: { superUser: false } });

    const first = renderHook(() => useSuperUser());
    await waitFor(() => expect(first.result.current.loading).toBe(false));
    expect(first.result.current.isSuperUser).toBe(false);

    mockGetUser.mockReturnValue({ access_token: "token-b" });
    mockAuxGet.mockResolvedValueOnce({ data: { superUser: true } });

    const second = renderHook(() => useSuperUser());
    await waitFor(() => expect(second.result.current.loading).toBe(false));
    expect(second.result.current.isSuperUser).toBe(true);
    expect(mockAuxGet).toHaveBeenCalledTimes(2);
  });
});

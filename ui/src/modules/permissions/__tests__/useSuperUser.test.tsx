import { act, renderHook } from "@testing-library/react";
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

// Tests settle the request inside act, so React has applied the result before they assert, however slow the runner.
const deferred = <T,>() => {
  let resolve!: (value: T) => void;
  let reject!: (reason: unknown) => void;
  const promise = new Promise<T>((res, rej) => {
    resolve = res;
    reject = rej;
  });
  return { promise, resolve, reject };
};

describe("useSuperUser", () => {
  beforeEach(() => {
    jest.clearAllMocks();
    resetSuperUserCache();
  });

  it("caches positive superuser result for the same access token", async () => {
    mockGetUser.mockReturnValue({ access_token: "token-1" });
    const request = deferred<object>();
    mockAuxGet.mockReturnValueOnce(request.promise);

    const first = renderHook(() => useSuperUser());
    expect(first.result.current.loading).toBe(true);
    await act(async () => request.resolve({ data: { superUser: true } }));
    expect(first.result.current.loading).toBe(false);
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
    const failing = deferred<object>();
    mockAuxGet.mockReturnValueOnce(failing.promise);

    const first = renderHook(() => useSuperUser());
    expect(first.result.current.loading).toBe(true);
    await act(async () => failing.reject(new Error("503 Service Unavailable")));
    expect(first.result.current.loading).toBe(false);
    expect(first.result.current.isSuperUser).toBe(false);
    expect(mockAuxGet).toHaveBeenCalledTimes(1);

    const retry = deferred<object>();
    mockAuxGet.mockReturnValueOnce(retry.promise);
    const second = renderHook(() => useSuperUser());
    expect(second.result.current.loading).toBe(true);
    await act(async () => retry.resolve({ data: { superUser: true } }));
    expect(second.result.current.loading).toBe(false);
    expect(second.result.current.isSuperUser).toBe(true);
    expect(mockAuxGet).toHaveBeenCalledTimes(2);
  });

  it("re-queries when the access token changes", async () => {
    mockGetUser.mockReturnValue({ access_token: "token-a" });
    const firstRequest = deferred<object>();
    mockAuxGet.mockReturnValueOnce(firstRequest.promise);

    const first = renderHook(() => useSuperUser());
    await act(async () => firstRequest.resolve({ data: { superUser: false } }));
    expect(first.result.current.loading).toBe(false);
    expect(first.result.current.isSuperUser).toBe(false);

    mockGetUser.mockReturnValue({ access_token: "token-b" });
    const secondRequest = deferred<object>();
    mockAuxGet.mockReturnValueOnce(secondRequest.promise);

    const second = renderHook(() => useSuperUser());
    expect(second.result.current.loading).toBe(true);
    await act(async () => secondRequest.resolve({ data: { superUser: true } }));
    expect(second.result.current.loading).toBe(false);
    expect(second.result.current.isSuperUser).toBe(true);
    expect(mockAuxGet).toHaveBeenCalledTimes(2);
  });
});

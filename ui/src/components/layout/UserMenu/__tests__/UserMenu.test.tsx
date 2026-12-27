import { webcrypto } from "node:crypto";
import { act, render, waitFor } from "@testing-library/react";
import { MemoryRouter } from "react-router-dom";
import getUserFromStorage from "@/config/authUser";
import * as gravatarModule from "@/modules/utils/gravatar";
import { UserMenu } from "../UserMenu";

jest.mock("@/config/authConfig", () => ({
  useAuth: () => ({ removeUser: jest.fn() }),
}));

jest.mock("@/config/authUser", () => ({
  __esModule: true,
  default: jest.fn(),
}));

const mockedGetUserFromStorage = getUserFromStorage as jest.MockedFunction<typeof getUserFromStorage>;

describe("UserMenu Gravatar integration", () => {
  const originalEnv = window._env_;

  beforeAll(() => {
    if (!globalThis.crypto?.subtle) {
      Object.defineProperty(globalThis, "crypto", {
        value: webcrypto,
        configurable: true,
      });
    }
  });

  beforeEach(() => {
    window._env_ = { ...originalEnv };
    delete window._env_.REACT_APP_ENABLE_GRAVATAR;
    mockedGetUserFromStorage.mockReturnValue({
      profile: { name: "Jane Doe", email: "user@example.com" },
    } as ReturnType<typeof getUserFromStorage>);
  });

  afterEach(() => {
    window._env_ = originalEnv;
    jest.restoreAllMocks();
    jest.clearAllMocks();
  });

  it("renders a Gravatar avatar image when REACT_APP_ENABLE_GRAVATAR is unset", async () => {
    const { container } = render(
      <MemoryRouter>
        <UserMenu />
      </MemoryRouter>
    );

    await waitFor(() => {
      const img = container.querySelector("img");
      expect(img).toHaveAttribute(
        "src",
        "https://www.gravatar.com/avatar/b4c9a289323b21a01c3e940f150eb9b8c542587f1abfd8f0e1cc1ffc5e475514?d=404"
      );
    });
  });

  it("does not render a Gravatar image when REACT_APP_ENABLE_GRAVATAR is 'false'", async () => {
    window._env_.REACT_APP_ENABLE_GRAVATAR = "false";
    const gravatarSpy = jest.spyOn(gravatarModule, "default");
    const digestSpy = jest.spyOn(crypto.subtle, "digest");

    const { container } = render(
      <MemoryRouter>
        <UserMenu />
      </MemoryRouter>
    );

    await waitFor(() => {
      expect(gravatarSpy).toHaveBeenCalledWith("user@example.com");
    });
    await act(async () => {
      await gravatarSpy.mock.results[0].value;
    });

    expect(digestSpy).not.toHaveBeenCalled();
    expect(container.querySelector(".user-menu-avatar")).toBeInTheDocument();
    expect(container.querySelector("img")).toBeNull();
  });
});

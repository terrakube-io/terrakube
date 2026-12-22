import { webcrypto } from "node:crypto";
import { getGravatarUrl, isGravatarEnabled } from "../gravatar";

// SHA-256("user@example.com")
const USER_EXAMPLE_SHA256 = "b4c9a289323b21a01c3e940f150eb9b8c542587f1abfd8f0e1cc1ffc5e475514";
const EXPECTED_URL = `https://www.gravatar.com/avatar/${USER_EXAMPLE_SHA256}?d=404`;

describe("gravatar utils", () => {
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
  });

  afterEach(() => {
    window._env_ = originalEnv;
    jest.restoreAllMocks();
  });

  describe("isGravatarEnabled", () => {
    it("defaults to true when REACT_APP_ENABLE_GRAVATAR is unset", () => {
      expect(isGravatarEnabled()).toBe(true);
    });

    it("defaults to true when window._env_ is undefined", () => {
      (window as unknown as { _env_?: Window["_env_"] })._env_ = undefined;
      expect(isGravatarEnabled()).toBe(true);
    });

    it.each(["true", "TRUE", " true ", "", "   ", "1", "yes"])(
      "returns true when REACT_APP_ENABLE_GRAVATAR is %j",
      (value) => {
        window._env_.REACT_APP_ENABLE_GRAVATAR = value;
        expect(isGravatarEnabled()).toBe(true);
      }
    );

    it.each(["false", "FALSE", "False", " false ", "\tFALSE\n"])(
      "returns false when REACT_APP_ENABLE_GRAVATAR is %j",
      (value) => {
        window._env_.REACT_APP_ENABLE_GRAVATAR = value;
        expect(isGravatarEnabled()).toBe(false);
      }
    );

    it("handles unquoted boolean false and true in window._env_ without throwing", () => {
      (window._env_ as Record<string, unknown>).REACT_APP_ENABLE_GRAVATAR = false;
      expect(isGravatarEnabled()).toBe(false);

      (window._env_ as Record<string, unknown>).REACT_APP_ENABLE_GRAVATAR = true;
      expect(isGravatarEnabled()).toBe(true);
    });
  });

  describe("getGravatarUrl", () => {
    it("returns the Gravatar SHA-256 URL by default when flag is unset", async () => {
      await expect(getGravatarUrl("user@example.com")).resolves.toBe(EXPECTED_URL);
    });

    it("normalizes email by trimming whitespace and lowercasing before hashing", async () => {
      await expect(getGravatarUrl("  User@Example.COM \t")).resolves.toBe(EXPECTED_URL);
    });

    it("returns the Gravatar URL when REACT_APP_ENABLE_GRAVATAR is explicitly 'true'", async () => {
      window._env_.REACT_APP_ENABLE_GRAVATAR = "true";
      await expect(getGravatarUrl("user@example.com")).resolves.toBe(EXPECTED_URL);
    });

    it.each(["false", "FALSE", " false "])(
      "returns undefined without hashing when REACT_APP_ENABLE_GRAVATAR is %j",
      async (value) => {
        window._env_.REACT_APP_ENABLE_GRAVATAR = value;
        const digestSpy = jest.spyOn(crypto.subtle, "digest");

        await expect(getGravatarUrl("user@example.com")).resolves.toBeUndefined();
        expect(digestSpy).not.toHaveBeenCalled();
      }
    );

    it.each(["", "   ", "\t\n"])(
      "returns undefined without hashing for empty or whitespace email %j",
      async (email) => {
        const digestSpy = jest.spyOn(crypto.subtle, "digest");

        await expect(getGravatarUrl(email)).resolves.toBeUndefined();
        expect(digestSpy).not.toHaveBeenCalled();
      }
    );

    it("returns undefined when crypto.subtle is unavailable", async () => {
      const originalDescriptor = Object.getOwnPropertyDescriptor(globalThis, "crypto");
      Object.defineProperty(globalThis, "crypto", {
        value: { subtle: undefined },
        configurable: true,
      });

      try {
        await expect(getGravatarUrl("user@example.com")).resolves.toBeUndefined();
      } finally {
        if (originalDescriptor) {
          Object.defineProperty(globalThis, "crypto", originalDescriptor);
        }
      }
    });
  });
});

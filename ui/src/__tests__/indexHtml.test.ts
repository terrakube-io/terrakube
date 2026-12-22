import { readFileSync } from "node:fs";
import { resolve } from "node:path";

describe("index.html", () => {
  const indexHtmlPath = resolve(__dirname, "../../index.html");
  const html = readFileSync(indexHtmlPath, "utf8");
  const doc = new DOMParser().parseFromString(html, "text/html");

  it("includes a single manifest link pointing to /manifest.json with crossorigin='use-credentials'", () => {
    const manifestLinks = Array.from(doc.head.querySelectorAll('link[rel="manifest"]'));

    expect(manifestLinks).toHaveLength(1);
    expect(manifestLinks[0].getAttribute("href")).toBe("/manifest.json");
    expect(manifestLinks[0].getAttribute("crossorigin")).toBe("use-credentials");
  });
});

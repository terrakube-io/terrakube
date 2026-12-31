import { isPreviewBaseVersion, isPreviewCommit, isPreviewLabel, previewVersion } from "@/modules/utils/previewVersion";
import { isPreviewBranch } from "../previewBranch";

const commit = "7a153feccad51b5bac133b354046959aa0644d98";

describe("preview versions", () => {
  it("pins an exact prerelease to the first twelve characters of a reviewed commit", () => {
    expect(previewVersion("0.12.3", "pr42", commit)).toBe("0.12.3-preview.pr42.g7a153feccad5");
    expect(previewVersion("0.12.3", "pr42", commit.slice(0, 12))).toBeUndefined();
    expect(previewVersion("1.2.03", "pr42", commit)).toBeUndefined();
    expect(previewVersion("1.2.3", "PR42", commit)).toBeUndefined();
  });

  it("limits the complete version to 64 characters without truncating the label", () => {
    const longestBase = "999999999.999999999.999999999";
    expect(previewVersion(longestBase, "a".repeat(12), commit)).toHaveLength(64);
    expect(previewVersion(longestBase, "a".repeat(13), commit)).toBeUndefined();
  });

  it("requires three canonical numeric components of up to nine digits each", () => {
    for (const valid of ["0.0.0", "1.2.3", "123456789.987654321.0"]) expect(isPreviewBaseVersion(valid)).toBe(true);
    for (const invalid of [
      "",
      "1.2",
      "1.2.3.4",
      "v1.2.3",
      "1.2.3-beta",
      "1.2.3+build",
      "01.2.3",
      "1.00.3",
      "1.2.03",
      "1.2.1234567890",
      " 1.2.3",
      "1.2.3\n",
    ]) {
      expect(isPreviewBaseVersion(invalid)).toBe(false);
    }
  });

  it("accepts a short lowercase label beginning with a letter", () => {
    for (const valid of ["a", "a".repeat(24), "pr42", "fix-cache-1"]) expect(isPreviewLabel(valid)).toBe(true);
    for (const invalid of [
      "",
      "a".repeat(25),
      "42",
      "pr-",
      "-pr",
      "PR42",
      "pr.42",
      "pr_42",
      "pr/42",
      "pr 42",
      "pr42\n",
    ]) {
      expect(isPreviewLabel(invalid)).toBe(false);
    }
  });

  it("requires the full lowercase Git commit without trimming", () => {
    expect(isPreviewCommit(commit)).toBe(true);
    for (const invalid of ["", commit.slice(1), commit + "0", commit.toUpperCase(), "g".repeat(40), commit + "\n"]) {
      expect(isPreviewCommit(invalid)).toBe(false);
    }
  });

  it("accepts plain branch names and rejects ambiguous refs and path components", () => {
    for (const valid of ["main", "feature/network-4", "bugfix/UI_5.2", "0", "a".repeat(128)])
      expect(isPreviewBranch(valid)).toBe(true);
    for (const invalid of [
      "",
      "a".repeat(129),
      "refs/heads/foo",
      "refs/tags/bar",
      "@",
      "foo@bar",
      "-foo",
      ".foo",
      "foo..bar",
      "foo//bar",
      "foo/.hidden",
      "test.lock",
      "test.lock/work",
      "test/",
      "test.",
      "test bar",
      "foo~2",
      "main\n",
    ]) {
      expect(isPreviewBranch(invalid)).toBe(false);
    }
  });
});

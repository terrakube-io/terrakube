import DOMPurify from "dompurify";

// Markup from job context (terrakubeUI) and importer responses is written by job code and other
// services, so it is treated as untrusted. Plain HTML layout (div, table, span, class, style) is kept;
// anything that can run script, load a document, submit data, or overlay the host UI is removed.
const FORBIDDEN_TAGS = ["script", "style", "iframe", "frame", "object", "embed", "form", "meta", "base", "link"];
const FORBIDDEN_ATTRIBUTES = ["srcdoc", "formaction", "action"];

DOMPurify.addHook("afterSanitizeAttributes", (node) => {
  if (node instanceof Element) {
    if ("style" in node && node.hasAttribute("style")) {
      (node as HTMLElement).style.removeProperty("position");
      if (!node.getAttribute("style")?.trim()) {
        node.removeAttribute("style");
      }
    }

    if (node.tagName === "A" && node.hasAttribute("href")) {
      node.setAttribute("rel", "noopener noreferrer");
    }
  }
});

export function sanitizeHtml(html: string): string {
  return DOMPurify.sanitize(html, {
    USE_PROFILES: { html: true },
    FORBID_TAGS: FORBIDDEN_TAGS,
    FORBID_ATTR: FORBIDDEN_ATTRIBUTES,
  });
}

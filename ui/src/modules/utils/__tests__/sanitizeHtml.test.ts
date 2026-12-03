import { sanitizeHtml } from "../sanitizeHtml";

describe("sanitizeHtml", () => {
  it("keeps the layout markup that UI templates use", () => {
    const html =
      '<div data-terrakube-structured-plan="true"></div>' +
      '<div class="report" style="color: red"><table><tbody><tr><th>Name</th><td><span>value</span></td></tr></tbody></table>' +
      '<a href="https://example.test/doc" rel="noopener noreferrer">doc</a></div>';
    expect(sanitizeHtml(html)).toBe(html);
  });

  it("removes script, iframe srcdoc and event handlers", () => {
    const html =
      '<script>alert(1)</script><iframe srcdoc="<script>alert(1)</script>"></iframe>' +
      '<img src="x" onerror="alert(1)"><a href="javascript:alert(1)">x</a>';
    const sanitized = sanitizeHtml(html);
    expect(sanitized).not.toMatch(/script|iframe|srcdoc|onerror|javascript:/i);
  });

  it("removes elements that load documents or submit data", () => {
    const html =
      '<object data="x"></object><embed src="x"><form action="https://attacker.test"><input></form>' +
      '<meta http-equiv="refresh" content="0"><base href="https://attacker.test/"><link rel="stylesheet" href="x">' +
      '<style>body{display:none}</style><button formaction="https://attacker.test">b</button>';
    const sanitized = sanitizeHtml(html);
    expect(sanitized).not.toMatch(/<(object|embed|form|meta|base|link|style)\b|formaction|action=/i);
  });

  it("strips position from inline styles while keeping safe layout styles", () => {
    const html =
      '<a href="https://attacker.test" style="position: fixed; inset: 0; z-index: 9999; color: red">login</a>' +
      '<div style="position: absolute">abs</div>' +
      '<span style="POSITION: sticky !important">sticky</span>';
    const sanitized = sanitizeHtml(html);
    expect(sanitized).not.toMatch(/position\s*:/i);
    expect(sanitized).toContain("color: red");
    expect(sanitized).toContain("<div>abs</div>");
    expect(sanitized).toContain("<span>sticky</span>");
  });

  it("enforces rel=noopener noreferrer on links with href", () => {
    const html =
      '<a href="https://example.test/a">plain</a>' +
      '<a href="https://example.test/b" target="_blank" rel="opener">override</a>';
    const sanitized = sanitizeHtml(html);
    expect(sanitized).toContain('<a href="https://example.test/a" rel="noopener noreferrer">plain</a>');
    expect(sanitized).toContain('rel="noopener noreferrer"');
    expect(sanitized).not.toMatch(/rel="opener"/i);
  });
});

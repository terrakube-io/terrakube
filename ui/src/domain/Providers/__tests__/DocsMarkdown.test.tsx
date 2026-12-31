import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { MemoryRouter } from "react-router-dom";
import DocsMarkdown from "../docs/DocsMarkdown";
import { copyValue } from "@/modules/utils/clipboard";
import { DocsNavEntry } from "../types";

jest.mock("@/modules/utils/clipboard", () => ({ copyValue: jest.fn(() => Promise.resolve()) }));

const navigation: DocsNavEntry[] = [
  { kind: "overview", slug: "index", title: "Internal Provider" },
  { kind: "resource", slug: "widget", title: "internal_widget" },
  { kind: "data_source", slug: "widget", title: "internal_widget" },
];

const renderMarkdown = (content: string) =>
  render(
    <MemoryRouter>
      <DocsMarkdown
        content={content}
        navigation={navigation}
        orgId="org-1"
        providerId="p1"
        version="1.0.0"
        kind="resource"
        providerName="internal"
      />
    </MemoryRouter>
  );

const page = `# internal_widget

Manages a widget.

## Example Usage

\`\`\`terraform
resource "internal_widget" "example" {
  name = "example"
}
\`\`\`

## Argument Reference

* \`name\` - (Required) The name.
* \`size\` - (Optional) The size.

| Attribute | Description |
|-----------|-------------|
| \`id\` | The id. |

-> **Note** Widgets are free.

~> **Caution** Widgets cannot be renamed.

!> **Warning** Deleting a widget deletes its data.
`;

describe("DocsMarkdown", () => {
  beforeEach(() => jest.clearAllMocks());

  it("renders headings, lists, tables, and code blocks with a copy button", async () => {
    renderMarkdown(page);
    expect(await screen.findByRole("heading", { level: 1, name: "internal_widget" })).toBeInTheDocument();
    expect(screen.getByRole("heading", { level: 2, name: "Argument Reference" })).toBeInTheDocument();
    expect(screen.getAllByRole("listitem")).toHaveLength(2);
    expect(screen.getByRole("table")).toBeInTheDocument();
    expect(screen.getByRole("cell", { name: "The id." })).toBeInTheDocument();

    fireEvent.click(screen.getByRole("button", { name: "Copy code" }));
    expect(await screen.findByText("Code copied")).toBeVisible();
    await waitFor(() => expect(copyValue).toHaveBeenCalledWith(expect.stringContaining('resource "internal_widget"')));
    expect((copyValue as jest.Mock).mock.calls[0][0]).not.toMatch(/\n$/);
  });

  it("renders ->, ~>, and !> paragraphs as note, caution, and warning", async () => {
    renderMarkdown(page);
    const notes = await screen.findAllByRole("note");
    expect(notes).toHaveLength(3);
    expect(notes[0]).toHaveClass("docs-callout-note");
    expect(notes[0]).toHaveTextContent(/^Note Widgets are free\.$/);
    expect(notes[1]).toHaveClass("docs-callout-caution");
    expect(notes[2]).toHaveClass("docs-callout-warning");
    expect(notes[2]).not.toHaveTextContent("!>");
  });

  it("turns an in-set link into an in-app link for the same version", async () => {
    renderMarkdown("See [the data source](../data-sources/widget.md) and [a missing page](missing.md).");
    const link = await screen.findByRole("link", { name: "the data source" });
    expect(link).toHaveAttribute("href", "/organizations/org-1/registry/providers/p1/docs/1.0.0/data_source/widget");
    expect(link).not.toHaveAttribute("target");
    expect(screen.getByRole("link", { name: "a missing page" })).toHaveAttribute(
      "href",
      "/organizations/org-1/registry/providers/p1/docs/1.0.0/resource/missing"
    );
  });

  it("opens external links in a new tab", async () => {
    renderMarkdown("[Terraform](https://developer.hashicorp.com/terraform) or [mail us](mailto:team@example.com).");
    const link = await screen.findByRole("link", { name: "Terraform" });
    expect(link).toHaveAttribute("target", "_blank");
    expect(link).toHaveAttribute("rel", "noopener noreferrer");
    expect(screen.getByRole("link", { name: "mail us" })).toHaveAttribute("href", "mailto:team@example.com");
  });

  it("removes javascript: links", async () => {
    renderMarkdown('[click](javascript:alert(1)) and <a href="javascript:alert(2)">raw</a>');
    expect(await screen.findByText("click")).toBeInTheDocument();
    expect(screen.queryByRole("link")).not.toBeInTheDocument();
    expect(document.body.innerHTML).not.toContain("javascript:");
  });

  it("keeps scripts, event handlers, and iframes out of the DOM", async () => {
    renderMarkdown(
      [
        "Safe text.",
        "",
        "<script>window.pwned = true</script>",
        "",
        '<img src="https://example.com/x.png" alt="pic" onerror="window.pwned = true">',
        "",
        '<iframe src="https://example.com"></iframe>',
        "",
        '<div onclick="window.pwned = true">Click me</div>',
      ].join("\n")
    );
    expect(await screen.findByText("Safe text.")).toBeInTheDocument();
    expect(screen.getByText("Click me")).toBeInTheDocument();
    const html = document.body.innerHTML;
    expect(html).not.toMatch(/<script/i);
    expect(html).not.toMatch(/<iframe/i);
    expect(html).not.toMatch(/onerror|onclick/i);
    expect((window as unknown as { pwned?: boolean }).pwned).toBeUndefined();
  });

  it("shows the alternative text of an image with a relative source", async () => {
    renderMarkdown("Before ![Architecture diagram](../images/diagram.png) after.");
    const alt = await screen.findByText("Architecture diagram");
    expect(within(alt.parentElement!).queryByRole("img")).not.toBeInTheDocument();
    expect(document.body.innerHTML).not.toContain("diagram.png");
  });
});

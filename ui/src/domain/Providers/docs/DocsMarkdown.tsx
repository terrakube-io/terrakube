import { CopyOutlined } from "@ant-design/icons";
import { Button, message } from "antd";
import { lazy, Suspense, type ReactNode } from "react";
import type { Components } from "react-markdown";
import { Link } from "react-router-dom";
import LoadingFallback from "@/components/feedback/LoadingFallback";
import { copyValue } from "@/modules/utils/clipboard";
import { DocsKind, DocsNavEntry } from "../types";
import { buildDocsPath, resolveDocsLink } from "./docsNav";
import "./ProviderDocs.css";

type Props = {
  content: string;
  navigation: DocsNavEntry[];
  orgId: string;
  providerId: string;
  version: string;
  kind: DocsKind | string;
  providerName?: string;
};

type HastNode = { type: string; value?: string; children?: HastNode[] };

const hastText = (node?: HastNode): string =>
  node ? (node.value ?? "") + (node.children ?? []).map(hastText).join("") : "";

const SAFE_SCHEMES = /^(https?:|mailto:)/i;
const CALLOUTS: Record<string, { className: string; label: string }> = {
  "->": { className: "docs-callout-note", label: "Note" },
  "~>": { className: "docs-callout-caution", label: "Caution" },
  "!>": { className: "docs-callout-warning", label: "Warning" },
};
const CALLOUT_MARKER = /^\s*(->|~>|!>)\s?/;

function CodeBlock({ code, children }: { code: string; children: ReactNode }) {
  const copy = () =>
    copyValue(code).then(
      () => message.success("Code copied"),
      () => message.error("Could not copy the code")
    );
  return (
    <div className="docs-code">
      <Button
        className="docs-code-copy"
        size="small"
        type="text"
        icon={<CopyOutlined />}
        aria-label="Copy code"
        onClick={copy}
      />
      <pre>{children}</pre>
    </div>
  );
}

// The Markdown pipeline is loaded on demand, like module READMEs (Modules/Details.tsx).
const Markdown = lazy(async () => {
  const [{ default: ReactMarkdown }, { default: remarkGfm }, { default: rehypeRaw }, { default: rehypeSanitize }] =
    await Promise.all([
      import("react-markdown"),
      import("remark-gfm"),
      import("rehype-raw"),
      import("rehype-sanitize"),
    ]);

  const MarkdownWithPlugins = ({ content, components }: { content: string; components: Components }) => (
    // Pages come from uploaded archives: keep their HTML, but sanitize it so it cannot run script (FR-037).
    <ReactMarkdown remarkPlugins={[remarkGfm]} rehypePlugins={[rehypeRaw, rehypeSanitize]} components={components}>
      {content}
    </ReactMarkdown>
  );
  return { default: MarkdownWithPlugins };
});

/** One documentation page, rendered by the rules of contracts/json-api-resources.md. */
export default function DocsMarkdown({ content, navigation, orgId, providerId, version, kind, providerName }: Props) {
  const components: Components = {
    a: ({ href, children, node: _node, ...rest }) => {
      const target = href ? resolveDocsLink(href, navigation, { currentKind: kind, providerName }) : null;
      if (target) {
        const path = buildDocsPath(orgId, providerId, version, target.kind, target.slug);
        return <Link to={target.hash ? `${path}#${target.hash}` : path}>{children}</Link>;
      }
      const trimmed = href?.trim() ?? "";
      if (trimmed.startsWith("#")) return <a href={trimmed}>{children}</a>;
      if (!SAFE_SCHEMES.test(trimmed)) return <span>{children}</span>;
      return /^https?:/i.test(trimmed) ? (
        <a {...rest} href={trimmed} target="_blank" rel="noopener noreferrer">
          {children}
        </a>
      ) : (
        <a {...rest} href={trimmed}>
          {children}
        </a>
      );
    },
    // Images stored next to the documentation are not served; show what they depict instead.
    img: ({ src, alt, node: _node, ...rest }) =>
      typeof src === "string" && /^https:\/\//i.test(src) ? (
        <img {...rest} src={src} alt={alt ?? ""} loading="lazy" referrerPolicy="no-referrer" />
      ) : (
        <span className="docs-image-alt">{alt}</span>
      ),
    pre: ({ node, children }) => (
      <CodeBlock code={hastText(node as HastNode | undefined).replace(/\n$/, "")}>{children}</CodeBlock>
    ),
    p: ({ children, node: _node, ...rest }) => {
      const parts = Array.isArray(children) ? [...children] : [children];
      const marker = typeof parts[0] === "string" ? CALLOUT_MARKER.exec(parts[0]) : null;
      if (!marker) return <p {...rest}>{children}</p>;
      const callout = CALLOUTS[marker[1]];
      parts[0] = (parts[0] as string).slice(marker[0].length);
      return (
        <div role="note" aria-label={callout.label} className={`docs-callout ${callout.className}`}>
          {parts}
        </div>
      );
    },
    table: ({ node: _node, ...rest }) => (
      <div className="docs-table">
        <table {...rest} />
      </div>
    ),
  };

  return (
    <div className="provider-docs-markdown">
      <Suspense fallback={<LoadingFallback />}>
        <Markdown content={content} components={components} />
      </Suspense>
    </div>
  );
}

import { decodeHTML } from "entities";
import type { Token, Tokens } from "marked";
import type { ComponentChildren } from "preact";
import { useLayoutEffect, useMemo, useRef, useState } from "preact/hooks";
import type { ChatMessage } from "../gateway/model";
import { Icon } from "./icons";
import { CodeBlock } from "./rich/CodeBlock";
import { CopyButton } from "./rich/CopyButton";
import { LinkCards, RemoteImage } from "./rich/LinkCards";
import { isHtmlFence, parseMessage, safeHref } from "./rich/parse";
import { labels } from "./rich/strings";
import "./rich/rich.css";

function MathText({ text, display }: { text: string; display: boolean }) {
  const ref = useRef<HTMLSpanElement>(null);
  useLayoutEffect(() => {
    const el = ref.current!;
    el.textContent = text;
    let active = true;
    if (text.length <= 4096) {
      Promise.all([import("katex"), import("katex/dist/katex.min.css")]).then(([{ default: katex }]) => {
        if (active) katex.render(text, el, { displayMode: display, trust: false, maxExpand: 500, maxSize: 20, throwOnError: false });
      }).catch(() => {}); // Leave the formula readable even offline.
    }
    return () => { active = false; };
  }, [text, display]);
  return <span ref={ref} class={display ? "md-formula" : undefined} />;
}

function Section({ open, summary, children }: { open: boolean; summary: string; children: ComponentChildren }) {
  const [visible, setVisible] = useState(open);
  return (
    <div class="md-section">
      <button type="button" aria-expanded={visible} onClick={() => setVisible(!visible)}>
        <Icon name="chevron" size={14} />{summary || labels.section}
      </button>
      {visible && children}
    </div>
  );
}

function Task({ checked, name }: { checked: boolean; name: string }) {
  const [done, setDone] = useState(checked);
  return <input type="checkbox" aria-label={labels.localTask + " · " + name} checked={done} onChange={() => setDone(!done)} />;
}

// Marked tokenizes GFM. Only known tokens become Preact elements. Raw tags,
// incomplete markup and unsupported extensions always stay text.
function renderTokens(tokens: Token[], agent: boolean, final: boolean, topLevel = true): ComponentChildren {
  const children = (list?: Token[]): ComponentChildren => list && renderTokens(list, agent, final, false);
  let autoRendered = false;
  function cells(row: Tokens.TableCell[]) {
    return row.map((cell, i) => {
      const Cell = cell.header ? "th" : "td";
      return <Cell key={i} style={{ textAlign: cell.align || "left" }}>{children(cell.tokens)}</Cell>;
    });
  }
  return tokens.map((token, i) => {
    switch (token.type) {
      case "space": case "def": return null;
      case "text": return token.tokens ? children(token.tokens) : decodeHTML(token.text);
      case "escape": return token.text;
      case "paragraph": return <p>{children(token.tokens)}</p>;
      case "br": return <br />;
      case "hr": return <hr />;
      case "em": return <em>{children(token.tokens)}</em>;
      case "strong": return <strong>{children(token.tokens)}</strong>;
      case "del": return <del>{children(token.tokens)}</del>;
      case "blockquote": return <blockquote>{children(token.tokens)}</blockquote>;
      case "heading": {
        const Heading = (["h1", "h2", "h3", "h4", "h5", "h6"] as const)[token.depth - 1];
        return <Heading>{children(token.tokens)}</Heading>;
      }
      case "codespan": return <code>{token.text}</code>;
      case "code": {
        const preview = topLevel && final && isHtmlFence(token.raw);
        const auto = preview && agent && !autoRendered && /^html-preview\b/i.test(token.lang ?? "");
        if (auto) autoRendered = true;
        return <CodeBlock key={i} text={token.text} lang={token.lang} auto={auto} preview={preview} final={final} />;
      }
      case "list": return token.ordered
        ? <ol start={Number(token.start)}>{children(token.items)}</ol>
        : <ul>{children(token.items)}</ul>;
      case "list_item": return (
        <li class={token.task ? "md-task" : undefined}>
          {token.task && <Task key={token.raw} checked={!!token.checked} name={token.text} />}
          {children(token.tokens)}
        </li>
      );
      case "table": return (
        <table>
          <thead><tr>{cells(token.header)}</tr></thead>
          <tbody>{token.rows.map((row: Tokens.TableCell[], j: number) => <tr key={j}>{cells(row)}</tr>)}</tbody>
        </table>
      );
      case "link": {
        const href = safeHref(token.href);
        if (!final || !href) return children(token.tokens);
        if (token.tokens?.some((t) => t.type === "image")) return <>{children(token.tokens)} <a href={href} target="_blank" rel="noopener noreferrer">{href}</a></>;
        return <a href={href} title={href} target="_blank" rel="noopener noreferrer">{children(token.tokens)}</a>;
      }
      case "image": {
        const href = safeHref(token.href);
        return final && href?.startsWith("http")
          ? <RemoteImage key={href} href={href} alt={token.text} />
          : token.text || token.raw;
      }
      case "math": case "mathBlock": return final
        ? <MathText text={token.text} display={token.type === "mathBlock" || token.display} /> : token.raw;
      case "section": return <Section key={i} summary={token.summary} open={token.open}>{children(token.tokens)}</Section>;
      default: return token.raw;
    }
  });
}

export function Markdown({ message }: { message: ChatMessage }) {
  const { text, final, key, role, livePreview } = message;
  const { tokens, links } = useMemo(() => parseMessage(text), [text]);
  const body = useMemo(() => renderTokens(tokens, role === "agent", final), [tokens, role, final]);
  return (
    <>
      <div class="md">{body}</div>
      {final && !!links.length && <LinkCards links={links} owner={key} auto={!!livePreview} />}
      {final && <CopyButton text={text} original />}
    </>
  );
}

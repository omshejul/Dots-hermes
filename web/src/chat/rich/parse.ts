import { decodeHTMLStrict } from "entities";
import { Marked, type Token } from "marked";

const markdown = new Marked({
  gfm: true,
  breaks: true,
  extensions: [
    {
      name: "section", level: "block",
      tokenizer(src) {
        const match = /^<details(?:\s+(open))?\s*>\s*(?:<summary>([^\n]*?)<\/summary>)?([\s\S]*?)<\/details>[ \t]*(?:\n|$)/i.exec(src);
        if (!match) return;
        return {
          type: "section", raw: match[0], open: !!match[1], summary: match[2]?.trim() || "",
          tokens: this.lexer.blockTokens(match[3].trim(), []),
        };
      },
    },
    {
      name: "mathBlock", level: "block",
      tokenizer(src) {
        const match = /^(?:\$\$([\s\S]+?)\$\$|\\\[([\s\S]+?)\\\])[ \t]*(?:\n|$)/.exec(src);
        if (match) return { type: "mathBlock", raw: match[0], text: (match[1] ?? match[2]).trim() };
      },
    },
    {
      name: "math", level: "inline",
      start: (src) => src.search(/\$|\\[([]/),
      tokenizer(src) {
        const match = /^(?:\$(?!\s)((?:\\.|[^$\\\n])+?)(?<!\s)\$(?!\d)|\\\(([^\n]+?)\\\)|\\\[([^\n]+?)\\\]|\$\$([^\n]+?)\$\$)/.exec(src);
        if (match) return { type: "math", raw: match[0], text: match.slice(1).find(Boolean), display: !!(match[3] || match[4]) };
      },
    },
  ],
});

function webUrl(raw: string): string | null {
  if (raw.length > 4096 || !/^https?:\/\/[^/?#@]+(?=[/?#]|$)/i.test(raw) || /[\s\\<>"\p{Cc}\p{Cf}]/u.test(raw)) return null;
  try {
    const url = new URL(raw);
    return url.username || url.password ? null : url.href;
  } catch {
    return null;
  }
}

export function safeHref(raw: string) {
  const href = decodeHTMLStrict(raw);
  return /^mailto:[\w.+-]+@[\w.-]+\.[a-z]{2,}$/i.test(href) ? href : webUrl(href);
}

// A missing or shorter closing fence is still a code token in CommonMark.
// Quoted examples and decorated language names must remain source.
export function isHtmlFence(raw: string): boolean {
  const start = /^ {0,3}(`{3,}|~{3,})[ \t]*html(?:-preview)?(?:[ \t]+height=\d+)?[ \t]*\n/i.exec(raw);
  const end = /\n {0,3}(`{3,}|~{3,})[ \t]*\n*$/.exec(raw);
  return !!start && !!end && end[1].startsWith(start[1]);
}

export function parseMessage(text: string) {
  let tokens: Token[];
  try {
    tokens = markdown.lexer(text);
  } catch {
    // A pathological nesting depth should only affect this message.
    tokens = [{ type: "text", text, raw: text }];
  }
  return { tokens };
}

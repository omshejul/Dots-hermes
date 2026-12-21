import { useEffect, useRef, useState } from "preact/hooks";
import { t } from "../strings";
import { labels } from "./strings";

export function CopyButton({ text, original = false }: { text: string; original?: boolean }) {
  const [status, setStatus] = useState("");
  const timer = useRef<number>();
  useEffect(() => () => window.clearTimeout(timer.current), []);
  return (
    <button type="button" class={original ? "md-copy md-original" : "md-copy"} onClick={async () => {
      try {
        await navigator.clipboard.writeText(text);
        setStatus(t.copied);
      } catch {
        setStatus(labels.copyFailed);
      }
      window.clearTimeout(timer.current);
      timer.current = window.setTimeout(() => setStatus(""), 1800);
    }} aria-live="polite">{status || (original ? labels.copyMarkdown : t.copy)}</button>
  );
}

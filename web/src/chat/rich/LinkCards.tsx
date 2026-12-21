import { createContext, type ComponentChildren } from "preact";
import { useContext, useEffect, useMemo, useState } from "preact/hooks";
import type { GatewayClient } from "../../gateway/GatewayClient";
import { previewUrl, previewsEnabled, savePreference, type LinkPreview } from "../../gateway/LinkPreviews";
import { Icon } from "../icons";
import { t } from "../strings";
import { parseMessage } from "./parse";
import { labels } from "./strings";

const Settings = createContext<{
  client: GatewayClient;
  enabled: boolean;
  online: boolean;
  toggle: () => void;
} | null>(null);

export function PreviewSettings({ client, online, children }: { client: GatewayClient; online: boolean; children: ComponentChildren }) {
  const [enabled, setEnabled] = useState(previewsEnabled);
  useEffect(() => {
    const refresh = () => setEnabled(previewsEnabled());
    window.addEventListener("storage", refresh);
    return () => window.removeEventListener("storage", refresh);
  }, []);
  const settings = useMemo(() => ({
    client, online, enabled,
    toggle() {
      savePreference(!enabled);
      setEnabled(!enabled);
    },
  }), [client, online, enabled]);
  return <Settings.Provider value={settings}>{children}</Settings.Provider>;
}

export function LinkPreviewToggle() {
  const { enabled, toggle } = useContext(Settings)!;
  return (
    <button class="menu-item" type="button" role="menuitemcheckbox" aria-checked={enabled} onClick={toggle}>
      <Icon name="web" />{labels.previewLinks}{enabled && <Icon name="check" />}
    </button>
  );
}

export function RemoteImage({ href, alt }: { href: string; alt: string }) {
  const { client, online } = useContext(Settings)!;
  const [image, setImage] = useState<string | null>();
  const url = previewUrl(href);
  if (!url) return <a href={href} target="_blank" rel="noopener noreferrer">{alt || href}</a>;
  if (image) return <img src={image} alt={alt} />;
  return (
    <button type="button" class="md-image" disabled={!online || image === null} title={href} onClick={async () => {
      setImage(null);
      setImage((await client.previews.load(url))?.image || "");
    }}>
      <Icon name="image" /> {image === "" ? t.unavailable : labels.loadImage} · {alt || new URL(href).hostname}
    </button>
  );
}

function LinkCard({ href, owner, auto }: { href: string; owner: string; auto: boolean }) {
  const { client: { previews }, online } = useContext(Settings)!;
  const url = previewUrl(href)!;
  const [data, setData] = useState(() => previews.lookup(url));
  const [dismissed, setDismissed] = useState(() => previews.dismissed(owner, url));
  const [requested, setRequested] = useState(false);
  const hostname = new URL(url).hostname;
  useEffect(() => {
    if (!online || dismissed || (!auto && !requested) || data) return;
    let active = true;
    previews.load(url).then((value) => { if (active) setData(value); });
    return () => { active = false; };
  }, [online, auto, requested, dismissed, url, previews]);
  if (dismissed || data === null) return null;
  if (!data && !auto && !requested) return online ? (
    <button class="md-image" type="button" title={href} onClick={() => setRequested(true)}>
      <Icon name="web" size={14} /> {labels.loadPreview} · {hostname}
    </button>
  ) : null;
  if (!data) return null;
  return (
    <div class="link-card">
      <a href={href} target="_blank" rel="noopener noreferrer" title={href}>
        {data.image && <img src={data.image} alt="" />}
        <CardText data={data} hostname={hostname} />
      </a>
      <button type="button" aria-label={labels.dismiss} onClick={() => {
        previews.dismiss(owner, url);
        setDismissed(true);
      }}><Icon name="close" /></button>
    </div>
  );
}

function CardText({ data, hostname }: { data: LinkPreview; hostname: string }) {
  return (
    <span>
      <small><bdi>{hostname}</bdi></small>
      {data.title && <strong dir="auto">{data.title}</strong>}
      {data.description && <span dir="auto">{data.description}</span>}
    </span>
  );
}

export function LinkCards({ links, owner, auto }: { links: string[]; owner: string; auto: boolean }) {
  const { enabled } = useContext(Settings)!;
  if (!enabled) return null;
  return <>{links.map((href) => <LinkCard key={owner + href} href={href} owner={owner} auto={auto} />)}</>;
}

export function DraftPreview({ text }: { text: string }) {
  const { enabled, client } = useContext(Settings)!;
  const owner = client.agent.session_id + ":" + client.getSnapshot().activeChat;
  const [stable, setStable] = useState("");
  useEffect(() => {
    if (!text.trim()) {
      client.previews.sent(owner);
      setStable("");
      return;
    }
    if (!enabled) return;
    const timer = window.setTimeout(() => setStable(text), 600);
    return () => clearTimeout(timer);
  }, [text, enabled, owner, client]);
  const links = useMemo(() => stable ? parseMessage(stable).links.slice(0, 1) : [], [stable]);
  if (!enabled || !text || stable !== text || !links.length) return null;
  return <div class="draft-preview"><LinkCards owner={owner} links={links} auto /></div>;
}

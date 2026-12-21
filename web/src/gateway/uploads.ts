import type { ChatMessage } from "./model";

interface Upload {
  chat: string;
  file: File;
  reader?: FileReader;
  timeout?: number;
}

/** Preserve the original File, never its base64 copy, only until ACK or explicit discard. */
export class Uploads {
  private files = new Map<string, Upload>();
  private failed: (key: string) => void;

  constructor(failed: (key: string) => void) {
    this.failed = failed;
  }

  add(key: string, chat: string, file: File) {
    this.files.set(key, { chat, file });
  }

  send(m: ChatMessage, sendFrame: (frame: object) => boolean) {
    const upload = this.files.get(m.key);
    if (!upload || upload.reader || upload.timeout != null) return;
    const { file, chat } = upload;
    const reader = upload.reader = new FileReader();
    const fail = () => this.fail(m.key);
    upload.timeout = window.setTimeout(fail, 90_000);
    reader.onerror = fail;
    reader.onload = () => {
      if (upload.reader !== reader) return;
      upload.reader = undefined;
      const result = reader.result;
      if (typeof result !== "string" || !result.includes(",")) return fail();
      const data = result.slice(result.indexOf(",") + 1);
      if (!sendFrame({
        type: "file", chat, client_id: m.key, name: m.name, mime: m.mime, caption: m.text, reply_to: m.replyTo, data,
      })) fail();
    };
    try {
      reader.readAsDataURL(file.slice());
    } catch {
      fail();
    }
  }

  private stop(upload: Upload) {
    clearTimeout(upload.timeout);
    upload.timeout = undefined;
    upload.reader?.abort();
    upload.reader = undefined;
  }

  fail(key: string) {
    const upload = this.files.get(key);
    if (!upload) return;
    this.stop(upload);
    this.failed(key);
  }

  disconnect() {
    for (const [key, upload] of this.files) if (upload.timeout != null) this.fail(key);
  }

  forget(key: string) {
    const upload = this.files.get(key);
    if (upload) this.stop(upload);
    this.files.delete(key);
  }

  retain(keep: (chat: string) => boolean) {
    for (const [key, upload] of this.files) if (!keep(upload.chat)) this.forget(key);
  }
}

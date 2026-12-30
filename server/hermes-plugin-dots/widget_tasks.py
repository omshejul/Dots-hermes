"""Private Android checklist. Never send the underlying task records to the launcher."""
import re
from .heartbeat import google_account, key, read, tasks


def _rows(account, snapshot):
    for item in snapshot:
        if item.get("deleted") or item.get("hidden") or item["status"] != "needsAction":
            continue
        # A stale or replayed tap must not complete an edited or reopened task.
        token = key(account, item["list"], item["id"], item["etag"])
        title = " ".join(item.get("title", "").split())
        clean = title.lstrip("🔵🟢❓️ ")
        yield item, dict(key=token, title=clean or title or "Untitled", due=(item.get("due") or "")[:10])


def sync(home, complete=None, *, observed=None):
    if complete is not None and (not isinstance(complete, str) or not re.fullmatch("[0-9a-f]{64}", complete)):
        raise ValueError("Invalid task key")
    account = google_account(home)
    snapshot = tasks(home, None)
    if complete:
        # Only use IDs from a fresh read of this account, never from an intent or a frame.
        for item, entry in _rows(account, snapshot):
            if entry["key"] != complete:
                continue
            where = item["list"], item["id"]
            read("gog", "--account", account, "--no-input", "--json", "tasks", "done", *where)
            snapshot = tasks(home, None)
            if not any((row["list"], row["id"]) == where and row.get("status") == "completed"
                       and not row.get("deleted") for row in snapshot):
                raise RuntimeError("Completion unconfirmed")
            break
    if observed is not None:
        observed.extend(snapshot)
    return [entry for _, entry in _rows(account, snapshot)]

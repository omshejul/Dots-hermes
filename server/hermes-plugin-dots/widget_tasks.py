"""Private Android checklist. Google Tasks owns the data, including completion."""
import re
from .heartbeat import google_account, key, read


def _rows(account):
    def get(*args):
        return read("gog", "--account", account, "--no-input", "--json", "--readonly",
                    "tasks", *args, "--all", "--max", "100")

    for task_list in get("lists", "list")["tasklists"] or []:
        list_id = task_list["id"]
        for item in get("list", list_id, "--show-assigned")["tasks"] or []:
            if item.get("deleted") or item.get("hidden") or item["status"] != "needsAction":
                continue
            # A stale or replayed tap must not complete an edited or reopened task.
            token = key(account, list_id, item["id"], item["etag"])
            title = " ".join(item.get("title", "").split())
            clean = title.lstrip("🔵🟢❓️ ")
            yield list_id, item["id"], dict(key=token, title=(clean or title or "Untitled")[:512],
                                             due=(item.get("due") or "")[:10])


def sync(home, complete=None):
    if complete is not None and (not isinstance(complete, str) or not re.fullmatch("[0-9a-f]{64}", complete)):
        raise ValueError("Invalid task key")
    account = google_account(home)
    rows = list(_rows(account))
    if complete:
        # Only use IDs from a fresh read of this account, never from an intent or a frame.
        for list_id, task_id, entry in rows:
            if entry["key"] != complete:
                continue
            read("gog", "--account", account, "--no-input", "--json", "tasks", "done", list_id, task_id)
            rows = list(_rows(account))
            if any(lid == list_id and tid == task_id for lid, tid, _ in rows):
                raise RuntimeError("Completion unconfirmed")
            break
    return [entry for _, _, entry in rows]

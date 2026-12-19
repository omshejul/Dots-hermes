"""Menaka's account-scoped Google actions and local phone alerts, served over stdio."""
import json
import os
import subprocess
from datetime import date, datetime
from pathlib import Path
from typing import Literal

from mcp.server.fastmcp import FastMCP
from reminders import IST, command

app = FastMCP("menaka_personal")
HOME = Path.home()


def google(*args):
    account = os.environ["MENAKA_GOOGLE_ACCOUNT"]
    result = subprocess.run(
        [str(HOME / ".local/bin/gog"), "--account", account, "--no-input", "--json", *args],
        capture_output=True, text=True, timeout=25,
    )
    if result.returncode:
        raise RuntimeError("Google action unverified. Check the account before retrying.")
    return json.loads(result.stdout)


def clean(title):
    title = " ".join(title.split())
    if not title or len(title) > 240:
        raise ValueError("Use a short, nonempty title")
    return title


@app.tool()
def open_tasks() -> list[dict]:
    """Read open AR Google Tasks. Match by meaning before adding anything."""
    rows = google("tasks", "list", "@default", "--all")["tasks"] or []
    return [{k: row.get(k) for k in ("id", "title", "due", "notes")}
            for row in rows if row.get("status") != "completed"]


def task_key(title):
    return clean(title).lstrip("🔵🟢❓ ").casefold()


@app.tool()
def add_task(title: str, due: str = "", work: bool = False, question: bool = False,
             notes: str = "") -> dict:
    """Create one requested AR Google Task. Short plain title. Optional YYYY-MM-DD due, no time alert."""
    title = clean(title)
    due = date.fromisoformat(due).isoformat() if due else ""
    for row in open_tasks():
        if task_key(row["title"]) == task_key(title):
            return {"existing": row}
    title = ("🔵" if work else "🟢") + ("❓" if question else "") + " " + title
    notes = (notes.strip() + "\n\n" if notes.strip() else "") + "User notes:"
    args = ["tasks", "add", "@default", "--title=" + title, "--notes=" + notes]
    if due:
        args.append("--due=" + due)
    result = google(*args)
    ident = result.get("task", result)["id"]
    saved = google("tasks", "get", "@default", ident)
    task = saved.get("task", saved)
    if (task["id"] != ident or task["title"] != title or (task.get("due") or "")[:10] != due
            or task.get("notes", "").strip() != notes):
        raise RuntimeError("Task may have been saved. Check open_tasks before retrying.")
    return {"id": ident, "title": title, "due": due}


def iso(value):
    if len(value) == 10:
        return date.fromisoformat(value).isoformat()
    dt = datetime.fromisoformat(value)
    return (dt if dt.tzinfo else dt.replace(tzinfo=IST)).isoformat()


def when(event, key):
    part = event[key]
    return part.get("dateTime") or part["date"]


def instant(value):
    return datetime.fromisoformat(iso(value)).timestamp() if len(value) != 10 else value


@app.tool()
def add_event(title: str, start: str, end: str) -> dict:
    """Create a private AR primary Calendar event. ISO datetimes default to IST. All-day end is exclusive. No invites."""
    title = clean(title)
    start, end = iso(start), iso(end)
    all_day = len(start) == 10
    if all_day != (len(end) == 10) or instant(end) <= instant(start):
        raise ValueError("Use a matching start and later end")
    window = ["--from=" + start, "--to=" + end]
    events = google("calendar", "events", "primary", *window, "--all-pages")["events"] or []
    for event in events:
        if (event.get("summary", "").casefold() == title.casefold()
                and instant(when(event, "start")) == instant(start)):
            return {"existing": event["id"], "start": start, "end": when(event, "end")}
    result = google("calendar", "create", "primary", "--summary=" + title, *window,
                    "--visibility=private", "--send-updates=none", "--no-reminders",
                    *(["--all-day"] if all_day else []))
    ident = result.get("event", result)["id"]
    saved = google("calendar", "get", "primary", ident)
    event = saved.get("event", saved)
    if (event["id"] != ident or event["summary"] != title or
            any(instant(when(event, k)) != instant(v) for k, v in (("start", start), ("end", end)))):
        raise RuntimeError("Calendar entry may have been saved. Check before retrying.")
    return {"id": ident, "title": title, "start": start, "end": end}


@app.tool()
def phone_reminder(action: Literal["list", "add", "later", "done", "cancel"],
                   title: str = "", at: str = "", id: str = "") -> dict:
    """Manage Menaka phone alerts only. For add/later use an ISO datetime in IST. Use returned id for changes."""
    if action in ("add", "later") and len(at) <= 10:
        raise ValueError("A reminder needs a time")
    args = dict(action=action, title=title, at=at, id=id, explicit=True)
    return json.loads(command(args, HOME / ".hermes"))


if __name__ == "__main__":
    app.run(transport="stdio")

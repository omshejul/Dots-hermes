"""Menaka's T3 tools. The existing local reader runs the CLI in the T3 service's namespace."""
import json
from pathlib import Path
import re
import subprocess

from mcp.server.fastmcp import FastMCP
from mcp.types import ToolAnnotations

app = FastMCP("shruti_t3")
readonly = ToolAnnotations(readOnlyHint=True, destructiveHint=False, openWorldHint=False)
reader = "/usr/local/lib/menaka-phone/reader.py"
home = Path.home()


def cli(*args, message=""):
    r = subprocess.run([reader, *args], cwd=home, input=message, text=True, capture_output=True, timeout=35)
    if r.returncode:
        raise RuntimeError("Check project, thread status and pending input before retrying.")
    return json.loads(r.stdout)


@app.tool(annotations=readonly)
def list_projects() -> list[str]:
    """List available project folders."""
    return sorted({"Work", "scratch"} | {p.name for p in (home / "Work").iterdir()
                   if p.is_dir() and not p.is_symlink() and not p.name.startswith(".")})


@app.tool()
def create_project(project: str) -> dict:
    """Register a requested project directly under Work, creating its directory if needed."""
    return cli("create", project)


@app.tool(annotations=readonly)
def list_threads(project: str) -> list:
    """List T3 threads for one project, without message content."""
    keys = ("threadId", "title", "link", "runtimeMode", "status", "waitingForInput", "updatedAt")
    return [{k: t.get(k) for k in keys} for t in cli("list", project)]


@app.tool(annotations=readonly)
def read_thread(thread_id: str, messages: int = 3) -> dict:
    """Read status and recent replies using the exact T3 thread ID, including any prefix."""
    d = cli("show", thread_id, str(max(1, min(messages, 8))))
    keys = ("status", "title", "link", "runtimeMode", "waitingForInput", "pendingRequestCount", "threadId", "latestRunId")
    return {"thread": {k: d["thread"].get(k) for k in keys},
            "messages": [{"role": m.get("role"), "runId": m.get("runId"), "text": str(m.get("text", ""))[:4000]}
                         for m in d["messages"]]}


def tracked(result, fallback=None):
    # Bookkeeping must never turn a successful dispatch into a retry.
    try:
        ident = (result.get("thread") or result).get("threadId") or fallback
        if isinstance(ident, str) and re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_:%.-]{0,219}", ident):
            path = home / ".hermes/heartbeat-threads"
            path.mkdir(mode=0o700, exist_ok=True)
            if not (path / ident).is_symlink():
                (path / ident).touch(mode=0o600)
    except OSError:
        pass
    return result


@app.tool()
def continue_thread(thread_id: str, message: str) -> dict:
    """Continue authorized work on an idle full-access thread without answering pending requests."""
    return tracked(cli("send", thread_id, message=message), thread_id)


@app.tool()
def start_thread(project: str, message: str) -> dict:
    """Start a new T3 thread only when requested by Shruti."""
    return tracked(cli("start", project, message=message))


if __name__ == "__main__":
    app.run(transport="stdio")

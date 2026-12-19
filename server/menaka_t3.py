from mcp.types import ToolAnnotations
import json, os, subprocess, uuid, time
from pathlib import Path
from mcp.server.fastmcp import FastMCP
app=FastMCP("shruti_t3")
home=Path.home()
projects={p.name:p for p in (home/"Work").iterdir() if p.is_dir() and not p.is_symlink() and not p.name.startswith(".")}
projects.update({"Work":home/"Work","scratch":home/".t3/scratch"})
def cli(*args,message=None):
    env={k:os.environ[k] for k in ("HOME","USER","XDG_RUNTIME_DIR","LANG") if k in os.environ}
    env["PATH"]=str(home/".local/bin")+":/usr/local/bin:/usr/bin:/bin"
    r=subprocess.run([str(home/".local/bin/t3"),"thread",*args,"--json"],cwd=home,env=env,input=message,text=True,capture_output=True,timeout=35)
    if r.returncode: raise RuntimeError("T3 command failed. Check status before retrying. "+r.stderr[-320:])
    return json.loads(r.stdout)
@app.tool(annotations=ToolAnnotations(readOnlyHint=True,destructiveHint=False,openWorldHint=False))
def list_projects()->list[str]:
    """List available project names."""
    return sorted(projects)
@app.tool(annotations=ToolAnnotations(readOnlyHint=True,destructiveHint=False,openWorldHint=False))
def list_threads(project:str)->list:
    """List T3 threads for one project, without message content."""
    return [{k:t.get(k) for k in ("threadId","title","link","status","waitingForInput","updatedAt")} for t in cli("list","--project",str(projects[project]))]
@app.tool(annotations=ToolAnnotations(readOnlyHint=True,destructiveHint=False,openWorldHint=False))
def read_thread(thread_id:str,messages:int=3)->dict:
    """Check status and recent messages for a T3 thread."""
    d=cli("show",str(uuid.UUID(thread_id)),"--messages",str(max(1,min(messages,8))))
    return {"thread":{k:d["thread"].get(k) for k in ("status","title","link","waitingForInput","threadId")},"messages":[{"role":m.get("role"),"text":str(m.get("text",""))[:4000]} for m in d["messages"]]}
def tracked(result, fallback=None):
    # Bookkeeping must never turn a successful dispatch into a retry.
    try:
        thread = result.get("thread") or result
        ident = str(uuid.UUID(thread.get("threadId") or fallback))
        path = home / ".hermes/heartbeat-threads"
        path.mkdir(mode=0o700, exist_ok=True)
        (path / ident).write_text(str(time.time()))
    except Exception:
        pass
    return result

@app.tool()
def continue_thread(thread_id:str,message:str)->dict:
    """Only for authorized work. Continue an idle existing thread, never answer pending input."""
    t=read_thread(thread_id,1)["thread"]
    if t["waitingForInput"] or t["status"] not in ("idle","completed"): raise ValueError("Review thread status with Shruti first")
    return tracked(cli("send",str(uuid.UUID(thread_id)),"-",message=message),thread_id)
@app.tool()
def start_thread(project:str,message:str)->dict:
    """Start a new T3 thread only when requested by Shruti."""
    return tracked(cli("start",str(projects[project]),"-",message=message))
if __name__=="__main__": app.run(transport="stdio")

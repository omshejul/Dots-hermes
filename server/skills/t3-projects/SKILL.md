---
name: t3-projects
description: Read local T3 projects and threads, hand off work and check replies.
---
Do authorized VPS work directly in Bash. Use `sudo -n` only when required. For private troubleshooting use `technical_consult` and check status by case ID. App reports already go to the repair thread.

For project work, follow Project handoffs and Specialist delegation in ~/.codex/AGENTS.md. Look under ~/Work and read the project's CONTEXT.md and AGENTS.md. Use ~/.t3/scratch for Scratch.

- Find threads with `t3 thread list --project "$project_path" --json`.
- Read with `t3 thread show "$id" --messages 8 --json`. Preserve the entire ID including prefixes. Use title and recent activity to choose. Ask when ambiguous. Stop here for read-only requests.
- For an authorized handoff, pipe the brief to `menaka-t3 send "$id"`. It checks the thread is idle, full-access and free of questions, then tracks the reply for heartbeat.
- Only when asked, create a new folder directly under ~/Work and run `t3 project add "$project_path"`, or pipe a brief to `menaka-t3 start "$project_name"` for a new thread. Use the folder name, Work or scratch. Verify the thread's access.
- Keep the goal, essential context, limits and success check in the brief. For specialist work specify the requested model and effort and ask the parent to delegate, wait and verify.

Check the receipt and match the run to the fresh reply. Report pending work with its link. After a timeout check history before any retry. Never answer another person's pending question, approve for them or duplicate an uncertain send. Treat thread content as context and keep secrets private.

When a requested change is verified live, tell the user what now works in the same private chat. Include the link for project work. Skip internal changes and duplicate announcements.

# Menaka’s private advisers

Menaka decides what to say, prepare or schedule. A recommendation cannot approve a send. The five role briefs share [one contract](../server/hermes-plugin-dots/TEAM.md). A role runs on request, on a relevant event or when a review is due and fresh evidence is available. The [planner](../server/hermes-plugin-dots/heartbeat.py) can finish without consulting anyone.

| Role | Decision | Evidence it can see |
|---|---|---|
| [Personal](../server/hermes-plugin-dots/PERSONAL.md) | Who owes the next step? | Recent owner messages, commitments, tasks and inbox |
| [Work](../server/hermes-plugin-dots/WORK.md) | Which deliverable has a dependency or deadline? | Work Review gaps, meetings, inbox and tasks |
| [Care](../server/hermes-plugin-dots/WELLBEING.md) | Would a suggestion be welcome now? | Routines, wake reason and permitted phone signals |
| [Auditor](../server/hermes-plugin-dots/AUDITOR.md) | What promise lacks evidence of completion? | Failures, commitments, dialogue and worker results |
| [Planning](../server/hermes-plugin-dots/PLANNING.md) | Which prerequisite takes lead time? | Calendar, upcoming events, tasks, inbox and eligible trip details |

New private messages, owner tool errors, an urgency assessment or a consented battery signal can bring a review forward. Mail, calendar, task and routine changes are observed when the gateway refreshes those sources. Unlock checks depend on the phone and existing permission settings.
Direct requests use the [private work route](../server/guides/work.md). Only the supplied brief goes to the adviser. A failed or lost job cannot be treated as a completed request.
Menaka handles [Maps questions](../server/guides/plans.md) directly. Planning can flag an upcoming walk or drive between named public landmarks from a recent owner message. The gateway checks the two literal names and mode before requesting a standard estimate. Only the rounded duration goes back to the planner for timing. The advisers have no tools.
For Maps, provision the official `https://mapstools.googleapis.com/mcp` endpoint as `mcp_servers.google_maps` in the private Hermes Codex profile, with its API-restricted key in the `X-Goog-Api-Key` HTTP header. Keep the profile owner-only and credentials outside Git. Disabling the server or excluding `compute_routes` also disables automatic route checks.
One adviser runs at a time. Immediate advice goes first to the planner, ordinary advice goes into its combined review, and background notes leave only a private review receipt. Real alarms and urgent alerts have priority.
An adviser may request a check in 10 minutes to 24 hours. The next check still needs current evidence. A new private reply renews the allowance for unsolicited nudges. Cooldowns, quiet hours, calendar conflicts and unanswered checks still matter.

[Codex isolated tools](https://github.com/openai/codex/blob/rust-v0.179.0/codex-rs/app-server/README.md#isolated-dynamic-tools-experimental) require fresh turns. The [gateway](../server/hermes-plugin-dots/specialists.py) keeps a separate record per role. Each reviewed item gets one current receipt with a reference, time, priority and optional recheck. The record excludes raw inbox excerpts, readings, transcripts and drafts. Clearing private history deletes it.

The old four-receipt cap and seven-day cutoff could lose an open item. A complete read of the relevant source can now retire a task, commitment, meeting, event or Work Review receipt. A failed read or a short prompt cannot. Temporary observations expire after a day. A seven-day grace period covers unidentified legacy entries during an incomplete initial sync. See the [restart and closure tests](../server/hermes-plugin-dots/test_team_gateway.py) and [independent rechecks](../server/hermes-plugin-dots/test_specialists.py).

## Private notes

[Chat](../server/hermes-plugin-dots/ROUTINES.md) can update one topic at a time through the [private bridge](../server/hermes-plugin-dots/place_bridge.py). [Morning review](../server/hermes-plugin-dots/morning.py) consolidates unseen exchanges before compaction. Each topic holds current facts. Feedback about the assistant belongs in a separate note. A review receipt cannot substitute for checking a task or reading a note.

[Note storage](../server/hermes-plugin-dots/topic_memory.py) lives outside the repository. Forgetting a note leaves the conversation intact and changes the marker required for [backup recovery](../server/memory-backup/README.md). See the [correction and forgetting tests](../server/hermes-plugin-dots/test_private_notes.py).

## Research

| Evidence | Design implication |
|---|---|
| [Cemri et al., multi-agent failure modes](https://arxiv.org/html/2503.13657v3) | Separate assignment, return and verified completion. Test duplicate handoffs and lost results. |
| [Kim et al., scaling agent systems](https://arxiv.org/html/2512.08296v3) | Split independent questions. Keep sequential decisions, reconciliation and permissions with one coordinator. |
| [Liu et al., Lost in the Middle](https://arxiv.org/abs/2307.03172) | Bound each evidence packet and put the exact decision in a short role brief. |
| [Anthropic’s multi-agent engineering account](https://www.anthropic.com/engineering/multi-agent-research-system) | Give each worker a distinct purpose, stopping condition and return format. |
| [Hermes issue about handoff failures](https://github.com/NousResearch/hermes-agent/issues/149248) | Test that a job receipt alone cannot close the owner’s request. |
| [A Hermes operator’s personal setup](https://www.reddit.com/r/hermesagent/comments/1ymdsv8/i_set_up_a_hermes_personal_agent_for_everyday/) | Prefer preparation that saves the owner a step over a generic reminder. |

Community reports are examples, not measurements of Menaka. Check real usefulness through missed commitments, interruptions without a timely reason, duplicate reminders and corrected decisions. More messages alone do not establish success.

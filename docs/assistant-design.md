# Menaka’s private advisers

Menaka decides what to say, prepare or schedule. A recommendation cannot approve a send. The five role briefs share [one contract](../server/hermes-plugin-dots/TEAM.md). All times are IST. Review opportunities can pass without inference.

| Role | Decision | Scheduled opportunities |
|---|---|---|
| [Personal](../server/hermes-plugin-dots/PERSONAL.md) | Who owes the next step on an errand or promise? | 08:00, 13:00, 18:00, 21:00 |
| [Work](../server/hermes-plugin-dots/WORK.md) | Which deliverable has a real dependency or deadline? | Every 30 minutes from 09:00 through 18:00 |
| [Care](../server/hermes-plugin-dots/WELLBEING.md) | Would a small suggestion be welcome now? | 08:00 and 20:00 |
| [Auditor](../server/hermes-plugin-dots/AUDITOR.md) | What promise lacks evidence of completion? | Every two hours from 08:00 through 22:00, plus midnight |
| [Planning](../server/hermes-plugin-dots/PLANNING.md) | Which prerequisite takes lead time? | 07:00 and 20:00 |

New private messages, owner tool errors, an urgency assessment or a consented battery signal can bring a review forward. Mail, calendar, task and routine changes are observed when the gateway refreshes those sources. Unlock checks depend on the phone and existing permission settings.
Direct requests use the [private work route](../server/guides/work.md). Only the supplied brief goes to the adviser. A failed or lost job cannot be treated as a completed request.
Menaka handles [Maps questions](../server/guides/plans.md) directly. Planning can flag an upcoming walk or drive between named public landmarks from a recent owner message. The gateway checks the two literal names and mode before requesting a standard estimate. Only the rounded duration goes back to the planner for timing. The advisers have no tools.
For Maps, provision the official `https://mapstools.googleapis.com/mcp` endpoint as `mcp_servers.google_maps` in the private Hermes Codex profile, with its API-restricted key in the `X-Goog-Api-Key` HTTP header. Keep the profile owner-only and credentials outside Git. Disabling the server or excluding `compute_routes` also disables automatic route checks.
One adviser runs at a time. Immediate advice goes first to the planner, ordinary advice goes into its combined review, and background notes leave only a private review receipt. Real alarms and urgent alerts have priority.
An adviser may request a check in 10 minutes to 24 hours. The next check still needs current evidence. A new private reply renews the allowance for unsolicited nudges. Cooldowns, quiet hours, calendar conflicts and unanswered checks still matter.

[Codex isolated tools](https://github.com/openai/codex/blob/rust-v0.179.0/codex-rs/app-server/README.md#isolated-dynamic-tools-experimental) require fresh turns. The five persistent sessions are gateway records, keyed by role. Each retains timing, a change signature and up to four recent source receipts. No raw inbox excerpts, device readings, transcripts or draft bodies go into that record. Clearing private history deletes it.

| Evidence | Design implication |
|---|---|
| [Cemri et al., multi-agent failure modes](https://arxiv.org/html/2503.13657v3) | Separate assignment, return and verified completion. Test duplicate handoffs and lost results. |
| [Kim et al., scaling agent systems](https://arxiv.org/html/2512.08296v3) | Split independent questions. Keep sequential decisions, reconciliation and permissions with one coordinator. |
| [Liu et al., Lost in the Middle](https://arxiv.org/abs/2307.03172) | Bound each evidence packet and put the exact decision in a short role brief. |
| [Anthropic’s multi-agent engineering account](https://www.anthropic.com/engineering/multi-agent-research-system) | Give each worker a distinct purpose, stopping condition and return format. |
| [Hermes issue about handoff failures](https://github.com/NousResearch/hermes-agent/issues/149248) | Test that a job receipt alone cannot close the owner’s request. |
| [A Hermes operator’s personal setup](https://www.reddit.com/r/hermesagent/comments/1ymdsv8/i_set_up_a_hermes_personal_agent_for_everyday/) | Prefer preparation that saves the owner a step over a generic reminder. |

Community reports are examples, not measurements of Menaka. Check real usefulness through missed commitments, interruptions without a timely reason, duplicate reminders and corrected decisions. More messages alone do not establish success.

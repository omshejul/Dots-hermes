# Menaka instruction audit

Root is the Menaka repository. Scope is the private assistant prompts in `server/hermes-plugin-dots/`, related guides in `server/guides/` and the delegation tool. Locations refer to the reviewed baseline `55bf7ed` or the first draft of the new briefs. The linked checkout has a .git file, so the audit skipped history analysis. The global file change is a separate explicit request.
Target is GPT-6.2 Sol through Hermes. Menaka, Planning and Auditor use medium effort. Personal, Work and Care use low. [Anthropic’s Prompt Audit](https://github.com/anthropics/skills/blob/main/skills/claude-api/shared/prompt-audit.md) supplied the review method. Claude-specific advice about model behavior was excluded.
.env files, credential files, private keys, and a coding agent's settings and MCP files are outside this audit, so a prompt or model ID kept in one may not have been checked.

The most consequential conflict could suppress a useful charging suggestion. A second ambiguity could turn a direct question into silence. The tool description also encouraged unnecessary progress updates.
There was one dated wording issue, three instruction conflicts, one tool description issue and one delegation design issue.
This audit did not run your code or prompts, so it has not measured what any change does on your project. Test each change before you rely on it.

| Confidence | Location and evidence | Pattern and reason | Action |
|---|---|---|---|
| High | HEARTBEAT.md:9 “and a likely departure soon” | Group 2. WELLBEING.md:5 treats leaving as helpful context. Requiring it blocks other timely help. | Rewrite to require a fresh reading below 15 percent, unplugged and not charging. Consider departure when deciding timing. |
| High | ROUTINES.md:21 “Keep managed notes within 50 lines.” | Group 2. REFLECT.md:3 and morning.py:19 also allow a 50th line, contrary to the new limit. | Rewrite to “Keep frequently used Markdown under 50 lines.” Set the writer and test limit to 49. |
| High | TEAM.md:7–8, first draft, “For a direct question” and “Otherwise return just one JSON object” | Group 2. The direct caller also parses JSON and may supply a request without a question mark. | Rewrite to use the explicit direct flag and the same object with source brief. |
| High | personal_tools.py:148 “Give one update” | Group 3. Status and drafts are reads. Their schema does not need a progress message. | Rewrite to “Read status or drafts silently, without an update.” |
| Medium | PERSONAL.md:5, first draft, “flag the outdated reminder instead” | Group 1c. The example assumes a reminder exists. | Rewrite to “flag a matching reminder only if it is still active.” |
| Medium | HEARTBEAT.md:3 “Review all available sources together.” | Group 4, miscalibrated subagents. Giving every adviser the coordinator's job duplicates reads and blurs ownership. | Keep this line for Menaka. Give each adviser just its role brief, scoped evidence and the shared return contract. |

Keep the existing approval boundary, original-source checks, privacy rules, reply markers and validated output formats. They have operational consumers.
Two independent Astra prompt reviews challenged interruption timing and evidence quality. Release review separately checked preemption and source identity.
See [design evidence](assistant-design.md) for sources, scope of memory and evaluation criteria.

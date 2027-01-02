# Lessons

Read this before changing Menaka. Each line cost a real failure. Add one when something surprises you, and correct any that stop being true. Keep private data out and the file under 50 lines.

## Limits and access

- **Remove a limit before sending her elsewhere.** Asked for a recap video on Instagram, Menaka told Shruti to repeat the request in the app, twice. The causes were our own 210-second cutoff and a missing video upload. We had also just written that limit into a skill as advice, which made it worse. Fix the cause. Document a limit only when it cannot be removed.
- **Trace every timeout before quoting one.** An Instagram turn has three: hermes_reply in instagram_bridge.py (14 minutes), run_turn in Hermes (600 seconds) and MEDIA_TTL (15 minutes). The shortest wins, so the real limit is 10 minutes. Longer work goes through instagram_continue_in_app.
- **Signed in does not mean switched on.** `gog auth list` showed Photos on every account while the API was disabled in the Cloud project. Test with a harmless read of a made-up ID: 404 means it works, 403 means it is off.
- **An empty result is not an answer.** The Photos Library API lists only app-created items, and web results take seconds to appear. Wait, look again and check coverage before saying nothing was found.
- **Give general controls, not one command per task.** The work browser has look, press, click, scroll and fill. Extend those before adding a command for one site.

- **A Clock request has no save receipt.** Android can launch a chooser or open another app. Report dispatch, keep an uncertain timer from running twice and never use the next system alarm as proof of who set it.

## Releases

- **New plugin files are dropped silently.** The installed release tool ships a fixed list from /opt/menaka. A new module passes every test, never reaches the server and breaks the import. Put code in a listed file, or have the administrator update the list first. Compare `server check` output with your diff before publishing.
- **Tests passing is not delivery.** Check the live file, the reconnect in gateway.log and one real result. Say plainly which parts have not run in a real chat.
- **Never restart during a turn.** Publishing restarts the gateway. A ~/.hermes/menaka-ig-???????? folder means an Instagram turn is running. Wait for it.
- **New private tools need approval entries.** Add the name in server/phone-only/gateway, personal_tools.py, place_bridge.py and their tests.
- **Merge live skills, never overwrite them.** Menaka edits some, including Instagram, so the VPS copy can be newer than the repo. Compare first.
- **launchd stops slowly.** Starting a helper right after bootout can fail with error 5 and leave it offline. install-mac.py retries.

## Conversations and delivery

- **Give the occasion to both prompts.** A kind daily note can miss New Year's Day. Private chat and the heartbeat decide separately. Check the date and recent wishes in both, including a greeting already woven into a reply.

- **Test the whole reply route.** A T3 instruction has no Instagram message to quote or mark read. Hermes drops the reply anchor for internal events. Bind the local future with reply_anchor_override and strip the internal ID before sending to Instagram, including delayed results. Exercise the real Hermes handler in test_agent_relay.
- **Check old photos against the inbox format.** The inbox can return an IMAGES message with numeric attachment type 2. A realtime fixture with type IMAGE missed this. Test retrieval by exact outgoing ID without relying on a cached file.

- **Distinguish a new DM from a pending result.** Fresh requests use the sender’s words from the active turn. The bridge resumes queued app requests and checks running T3 jobs after reconnect. It never replays an uncertain send.
- **Read the chat before sending a backup.** She was already making the recap when ours finished. Sending both would have duplicated it.
- **A private handoff is not memory.** isolated_reply leaves nothing in her chat. Put what she needs in a skill or guide. Ask the user first when working outside the VPS, as [AGENTS.md](../AGENTS.md#hand-off-outcomes-to-menaka) says.
- **Moving a request does not widen its permission.** A request carried from Instagram to the app still needs her yes there for messages, spending and account changes. Attribute Om’s handoffs to him and keep private app tools tied to Shruti’s own turns. Scope search, notes and attachment IDs to the verified sender.
- **Check where the T3 answer goes.** Use start_dm for public work and creative files. Recheck the private peer before sending the result. Private account work stays in the owner app. Test a previously sent template, a busy app and a restart together. A text-only success misses all three.

## Private data and hosting

- **This repository is public.** Emails, keys and names from accounts stay out, even in skills. Have the agent read them at run time.
- **Print named settings, never a filtered config file.** A grep meant to hide secrets still showed an API key. Select the exact lines you need. If a key is exposed, say so and offer to replace it.
- **Host where the data lives.** The chat viewer first went through the Mac mini although the VPS already had Tailscale. Check what the server has before adding a hop.
- **Cookies ignore ports.** Sites on one hostname share them. Scope each cookie to its path, and test access from a device that should be refused, including with a forged address header.

- **A missing task proves nothing.** Read completed and hidden items before closing a linked reminder. A stale plan, a stopped alarm and an empty open list all lack proof of completion. Verify the same item after an uncertain write and keep routine syncing out of chat.

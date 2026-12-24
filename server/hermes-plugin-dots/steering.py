"""Menaka's per-runner follow-up policy. Never replay a failed steer as a new task."""
import asyncio
import logging

log = logging.getLogger(__name__)


def install(runner):
    # Both Hermes busy paths call this after command and authorization routing.
    # Scope the hook to this runner and Dots only. Never mutate Hermes classes.
    if getattr(runner, "_menaka_steer", False):
        return
    # Hermes normally releases evicted clients asynchronously. On a cache
    # rebuild the replacement can reach thread/resume before the old writer
    # exits. Release only this idle Dots client's writer in the turn worker.
    spawn = getattr(runner, "_spawn_release_thread", None)
    if spawn:
        def release(target, args, name, **kwargs):
            if (name.startswith("agent-xproc-evict-") and args
                    and kwargs.get("session_key") == "agent:main:dots:dm:owner"):
                old = args[0]
                session = getattr(old, "_codex_session", None)
                if session is not None and not getattr(session, "_active_turn_id", None):
                    try:
                        old._close_codex_session()
                    except Exception:
                        log.exception("Menaka could not retire the previous Codex client")
            return spawn(target, args, name, **kwargs)
        runner._spawn_release_thread = release

    # Every accepted follow-up passes here. Deleting it later needs to know which reply it joined.
    fold = getattr(runner, "_fold_into_running_turn", None)
    if fold:
        def joined(agent, session_key, event):
            result = fold(agent, session_key, event)
            try:
                running = result.running_event() if result else None
                if session_key == "agent:main:dots:dm:owner" and running:
                    runner._delivery_adapter_for(event.source)._history.update(event.message_id, exchange=running.message_id)
            except Exception:
                log.exception("Follow-up accepted, its exchange was not recorded")
            return result
        runner._fold_into_running_turn = joined

    original = runner._busy_skill_turn

    async def handle(event, source, session_key, adapter=None):
        if (getattr(source.platform, "value", None) != "dots" or event.internal
                or event.get_command() or runner._effective_busy_input_mode(source) != "steer"):
            return await original(event, source, session_key, adapter)
        target = adapter
        if target is None and hasattr(runner, "_delivery_adapter_for"):
            target = runner._delivery_adapter_for(source)
        # Never merge a spoken call request into a chat turn that won the admission race.
        owner = getattr(source, "chat_id", None) == "owner"
        if owner and getattr(event, "raw_message", None) == {"type": "voice_call"}:
            event.raw_message["busy"] = True
            return True, None
        # Preserve uploads and give chat input during a private return or call its own turn.
        kind = event.message_type.value
        steerable = kind == "voice" or (kind == "text" and not event.media_urls)
        private_turn = owner and (getattr(target, "_work_return", None) or getattr(target, "_call_active", False))
        if not steerable or private_turn:
            runner._queue_or_replace_pending_event(session_key, event)
            return True, None
        try:
            state = runner._peek_session_state(session_key)
            turn = state.turn if state else None
            agent = turn.agent if turn else None
            starting = not hasattr(agent, "_codex_session")
            text = await runner._prepare_busy_steer_text(event)
            if not text:
                return True, "I missed that. Could you say it again?"
            # Allow a newly opened turn a brief moment to acquire its Codex id.
            # Do not cross a turn boundary or retry an RPC with an uncertain result.
            for attempt in range(11):
                current = runner._peek_session_state(session_key)
                if not current or current.turn is not turn:
                    break
                if current.turn.agent is not agent:
                    if not starting:
                        break
                    agent = current.turn.agent
                    starting = False
                session = getattr(agent, "_codex_session", None)
                if session and getattr(session, "_active_turn_id", None):
                    guidance = runner._steer_text_with_origin(text, event)
                    accepted = await asyncio.to_thread(session.request_steer, guidance)
                    if not accepted:
                        break
                    try:
                        agent._turn_user_intervened = True
                        runner._fold_into_running_turn(agent, session_key, event)
                    except Exception:
                        log.exception("Follow-up accepted, bookkeeping failed")
                    return True, None
                if attempt < 10:
                    await asyncio.sleep(.1)
        except Exception:
            log.exception("Menaka could not confirm follow-up delivery")
        return True, "I couldn’t confirm that last message. Could you check before sending it again?"

    runner._busy_skill_turn = handle
    runner._menaka_steer = True
    log.info("Menaka native Codex steering enabled")

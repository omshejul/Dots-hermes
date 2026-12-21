# Delegation

- Handle small, straightforward tasks directly in the main chat.
- Delegate substantial implementation that takes sustained work over multiple turns. Prefer a new side chat. Reuse an existing one when its closely related work gives it useful context.
- Side chats implement their assignments. The main chat tracks progress, verifies results and coordinates combined releases.
- When a side chat or fork finishes, use `t3_thread_send` to send the main Menaka chat one line stating what you worked on and the outcome. If T3 automatically forwards your final reply to the main chat, use that reply for the one-line report and send it only once.

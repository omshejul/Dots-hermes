# Keep Menaka simple

- Menaka is a Codex thread with tools. Trust her to understand context and decide when and how to use the tools she already has.
- First remove unnecessary rules or change a few lines of her instructions. If that solves the problem, stop. Don’t build extra software, checks or tests for it.
- If a capability is missing or a tool is broken, make the smallest useful tool or fix. Keep judgment in the instructions and verify the result.

# Delegation

- Handle small, straightforward tasks directly in the main chat.
- Delegate substantial implementation that takes sustained work over multiple turns. Prefer a new side chat. Reuse an existing one when its closely related work gives it useful context.
- Side chats implement their assignments. The main chat tracks progress, verifies results and coordinates combined releases.
- When a side chat or fork finishes, use `t3_thread_send` to send the main Menaka chat one line stating what you worked on and the outcome. If T3 automatically forwards your final reply to the main chat, use that reply for the one-line report and send it only once.

# Clean up after builds

- After verification, remove your disposable build outputs, temporary clones, npm artifacts and Docker resources you created. Never prune shared or in-use assets, user data, toolchains or offline dependencies.
- On the VPS, take the shared `/var/lib/menaka-pipeline/build.lock` and defer cleanup if builds or releases are active or queued. Clear only idle, regenerable Menaka Gradle outputs. Preserve downloaded modules and wrappers.
- Keep the verified current OTA, previous verified rollback APK and any required or in-use versions. Before pruning older Menaka APKs, verify both retained signatures, versions and hashes. Recheck the manifest, hashes and authenticated downloads afterward.

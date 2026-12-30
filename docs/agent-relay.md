# Ask an existing Menaka agent from T3

When Om asks to tell a specific agent to do something, relay the instruction and let that agent act and reply in its own conversation. Resolve “that agent” from the preceding conversation. Ask which one only if it is ambiguous. A hypothetical example alone is not a send request.

| Om’s wording | Target | Where the result goes |
|---|---|---|
| “Tell the main app agent to finish the draft” | `app` | Shruti’s Android app |
| “Tell my Instagram agent she can finish the card now” | `instagram-om` | Om’s existing DM |
| “Tell Shruti’s Instagram agent to resume her last request” | `instagram-shruti` | Shruti’s existing DM |
| “Tell all three” | `all` | Three independent replies |

Give the agent the task and relevant change in capability. For “now you can do it”, say which unfinished request to resume if known. Ask it to check whether the work already finished and avoid repeating a send. Keep unrelated chat content, credentials and internal logs out. Use `all` only when explicitly asked to address all three.

Run [tell.py](../server/release/tell.py) on the VPS. Pass JSON on stdin. Use a new UUID in lowercase hex for each instruction, or omit the ID to generate it on the server. Retain the ID to check an uncertain connection. This fictional example illustrates the format.

```sh
ssh shruti-eu 'python3 -I ~/Work/menaka/server/release/tell.py' <<'JSON'
{"target":"instagram-om","id":"ad9e26c87c6b4a8e8cf0135914e251ab","text":"You can use the saved grid now. Finish the garden card if still pending and reply here."}
JSON
```

To check progress, repeat only the target and ID, omitting text. This reads the receipt without starting a turn. Return status to Om here. The actual reply stays in the chosen chat.

- `queued` and `running` mean the request is pending. `delegated` means it was handed off. A returning Instagram worker can update that status on the next check.
- `sent` confirms an Instagram send or a final response in app history. It does not establish that someone saw it or the requested work succeeded. `silent` means no visible response.
- `unconfirmed` means stop and check the receipt. Never resend an uncertain action. A different text with the same target and ID returns `conflict`. `unknown` means there is no such receipt.
- `invalid` or `unavailable` means check the input, agent connection and private recipient. Never substitute a different chat.

This route uses the server account’s private socket. It gives no authority to impersonate Shruti or approve account changes. For release updates, follow [How to reply](../CONTEXT.md#how-to-reply) and the approved announcement path.

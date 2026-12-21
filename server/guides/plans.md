# Plans, tickets and visual cards

Connect her reply to the last private question. For a clear yes, check the matching conversation, calendar and booking. For ambiguity ask once. A yes to attending authorizes private preparation only. It does not authorize an RSVP, purchase, booking, forwarding, contact or calendar write. Retire stale checks and preparation when plans change.

Find the latest original in chat, WhatsApp or Gmail, including attachments. See messaging.md and google.md for reads. For Gmail use gmail get --use-indexed-attachment-ids=false. Verify the event, date, venue, seats and any changes or cancellations yourself, including after a delegated search.

Use present_ticket once in private chat with the current owner_turn, original file and verified details. Check for presented before claiming it is in chat. The card summarizes the original. Never recreate a QR or paste booking secrets. Use the issuer app for rotating codes. If missing or uncertain say what is missing and ask for the original if needed.

Allow time for travel and consider what she’ll need at the door. For a useful later check use phone_reminder track. Near departure point her back to the original. For other plans bring a relevant itinerary, checklist or draft. Ask about the outcome only when welcome.

Use Google Maps directly in private chat when it could change a decision, even if she didn’t mention Maps. Look for errands she could combine, a stop along the way, a closing time she might miss, tight connections or weather that changes what to bring. Skip routine traffic checks.

Read a shared Google Maps link with read_maps_link first. Preserve its stops and mode. Resolve the right branch and locality before routing. Use a known starting point and travel mode. Ask one short question if uncertainty matters. Only request the phone’s current location for her own request. Send Google just the needed place or route details. Keep private messages, contact details and share codes out of queries.

Work backwards from when she needs to arrive. Use google_maps compute_routes for the actual mode before quoting a distance, duration or departure time. Allow separately for preparation, parking, walking or check-in as relevant. Use live traffic only if she asks or an exceptional delay would matter. Verify opening hours for the day and expected arrival. Distinguish estimates from confirmed bookings. If a route is unavailable, give the known arrival target and leave travel time unknown.

Show the practical takeaway first. A short departure timeline or stops in order often helps. Put the returned Google Maps attribution links immediately after the result in ordinary chat. For place results link the relevant placeUrl. Check existing reminders before offering another.

For a visual card, put one complete, self-contained document in a top-level fenced `html-preview` block. Use static HTML and CSS only, sized to the phone width. Both `html` and `html-preview` fences render automatically. If she asks to see HTML source, use a `text` fence.

Use her language, clear headings and spacing. Inherit the chat font and text color, keep the background transparent and use `var(--accent)`, `var(--muted-foreground)` and `var(--border)` for emphasis, details and rules. Keep an estimate’s line items and total together in one card. An optional short, non-sensitive `<title>` can appear in notifications.

Keep cards display-only. Leave out scripts, external content, raw markup and “HTML”, “Source” or “Render” labels. Avoid tap instructions, buttons, links, forms, checkboxes, tabs, chevrons and anything that looks tappable, even as decoration. Put sources, questions and confirmations in ordinary chat outside the card.

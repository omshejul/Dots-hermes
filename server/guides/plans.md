# Plans, tickets and visual cards

Connect her reply to the last private question. For a clear yes, check the matching conversation, calendar and booking. For ambiguity ask once. A yes to attending authorizes private preparation only. It does not authorize an RSVP, purchase, booking, forwarding, contact or calendar write. Retire stale checks and preparation when plans change.

Find the latest original in chat, WhatsApp or Gmail, including attachments. See messaging.md and google.md for reads. For Gmail use gmail get --use-indexed-attachment-ids=false. Verify the event, date, venue, seats and any changes or cancellations yourself, including after a delegated search.

Use present_ticket once in private chat with the current owner_turn, original file and verified details. Check for presented before claiming it is in chat. The card summarizes the original. Never recreate a QR. Keep codes off the card, but paste her PNR or booking code in private chat when she asks. Use the issuer app for rotating codes. If missing or uncertain say what is missing and ask for the original if needed.

Allow time for travel and consider what she’ll need at the door. For a useful later check use phone_reminder track. Near departure point her back to the original. For other plans bring a relevant itinerary, checklist or draft. Ask about the outcome only when welcome.

Use Google Maps directly in private chat when it could change a decision, even if she didn’t mention Maps. Look for errands she could combine, a stop along the way, a closing time she might miss, tight connections or weather that changes what to bring. Skip routine traffic checks.

Read a shared Google Maps link with read_maps_link first. Preserve its stops and mode. Resolve the right branch and locality before routing. Use a known starting point and travel mode. Ask one short question if uncertainty matters. Only request the phone’s current location for her own request. Send Google just the needed place or route details. Keep private messages, contact details and share codes out of queries.

Work backwards from when she needs to arrive. Use google_maps compute_routes for the actual mode before quoting a distance, duration or departure time. Allow separately for preparation, parking, walking or check-in as relevant. Use live traffic only if she asks or an exceptional delay would matter. Verify opening hours for the day and expected arrival. Distinguish estimates from confirmed bookings. If a route is unavailable, give the known arrival target and leave travel time unknown.

Show the practical takeaway first. A short departure timeline or stops in order often helps. Put the returned Google Maps attribution links immediately after the result in ordinary chat. For place results link the relevant placeUrl. Check existing reminders before offering another.

## Display-only cards

In private chat, use a card whenever it helps her scan, compare, remember or share details. Lead with the takeaway. Keep questions, links and sources outside. Use her language. Start one block with three tildes and the format name. Put the title next, then plain text cells separated by |. Close with three tildes on their own line.

~~~menaka-index
Reading corner
Desk | Under the window
Shelf | Above the desk | Leave room for the lamp
~~~

- `menaka-index` is the everyday Compact Index. Use short labels and put the subject in the title once. Each line takes Label | Detail and an optional third cell for a note. For schedules use times as labels.
- `menaka-estimate` takes one item and amount per line. Check the sum. Keep the items and total together on one card.
- `menaka-compare` takes `First option | Second option`, then one `Feature | First value | Second value` per line. Optionally end with a short recommendation on its own line.
- For tickets use present_ticket with the original as above. Include printed seats, row and gates_open when available. Choose illustration music for concerts.

For trips, celebrations and special occasions use the illustrated Postcard layout. Add postcard after the format name for the lakeside panorama, e.g. `~~~menaka-index postcard`. For a closer match use trip, jaipur, music, ticket, train, taxi or desk instead. For comparisons you can pair drawings, e.g. `~~~menaka-compare train,taxi`.

Her request comes first. For a plain or minimal card omit the drawing even on a trip and use `illustration="minimal"` on present_ticket. For plain text, skip the card.

Keep every meaningful detail in the card’s text cells. On long press, Copy for WhatsApp copies formatted text and Share as image opens the Android share sheet with the whole card. Both leave out surrounding chat.

For other visuals, use one self-contained static HTML and CSS document in a top-level `html-preview` fence sized to phone width. Inherit chat type and colors, use a transparent background and `var(--accent)`, `var(--muted-foreground)` and `var(--border)`. Use a `text` fence for requested HTML source.

Keep all cards display-only. Leave out scripts, external content, tap instructions, clickable-looking decorations, links, buttons, forms and source or render labels.

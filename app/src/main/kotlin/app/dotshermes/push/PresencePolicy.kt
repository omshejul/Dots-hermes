package app.dotshermes.push

internal fun nextCheck(due: Long, previous: Long, now: Long): Long? {
    // The VPS takes over at 30 minutes. A disconnected phone can retain an old hint.
    if (due <= 0 || now - due >= 30 * 60_000L) return null
    val earliest = if (previous in due..now) maxOf(due, previous + 120_000) else due
    return (earliest - now).coerceAtLeast(0)
}

// WorkManager may hold a check offline long after the original unlock.
internal fun canRunCheck(due: Long, now: Long, inUse: Boolean, foreground: Boolean, backgroundAllowed: Boolean) =
    inUse && (foreground || backgroundAllowed) && nextCheck(due, 0, now) == 0L

internal enum class Access { ALERTS, DETECTION, BATTERY }

internal fun missingAccess(alerts: Boolean, enabled: Boolean, battery: Boolean) = buildList {
    if (!alerts) add(Access.ALERTS)
    if (!enabled) add(Access.DETECTION)
    if (!battery) add(Access.BATTERY)
}

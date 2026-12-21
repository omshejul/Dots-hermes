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

internal enum class Access { ALERTS, DETECTION, BATTERY, OVERLAY }

internal fun missingAccess(alerts: Boolean, enabled: Boolean, battery: Boolean, offerOverlay: Boolean = false) = buildList {
    if (!alerts) add(Access.ALERTS)
    if (!enabled) add(Access.DETECTION)
    if (!battery) add(Access.BATTERY)
    if (alerts && offerOverlay) add(Access.OVERLAY)
}

// A notification lighting up the lock screen never starts this timer.
internal fun careDelay(hour: Int, elapsed: Long): Long? = when {
    elapsed < 4 * 3_600_000L -> null
    hour in 0..3 -> 900_000L
    hour in 9..20 -> 90_000L
    else -> null
}

// Only a pending, agent-selected follow-up can bypass the ordinary four-hour care cooldown.
internal fun pendingFollowup(hour: Int, now: Long, until: Long, previous: Long) =
    hour in 8..21 && until > now + 90_000L && (previous > now || now - previous >= 120_000L)

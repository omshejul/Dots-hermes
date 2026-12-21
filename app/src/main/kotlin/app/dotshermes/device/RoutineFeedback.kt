package app.dotshermes.device

import android.content.Context

/** Only the latest live check-in is eligible. No message text, individual history or timer. */
internal object RoutineFeedback {
    private const val WINDOW = 2 * 60 * 60_000L
    private fun prefs(c: Context) = c.getSharedPreferences("routine-log", 0)

    fun offered(c: Context, seq: Long, at: Long) = synchronized(RoutineLog) {
        if (!RoutineLog.enabled(c) || System.currentTimeMillis() - at !in 0 until WINDOW) return
        val p = prefs(c)
        if (seq <= p.getLong("suggestion", 0)) return
        expire(c)
        p.edit().putLong("suggestion", seq).putLong("offered", at).apply()
    }

    fun expire(c: Context) = synchronized(RoutineLog) {
        val p = prefs(c)
        val at = p.getLong("offered", 0)
        if (at > 0 && System.currentTimeMillis() - at >= WINDOW) {
            p.edit().remove("offered").apply()
            RoutineLog.record(c, "suggestion_unanswered", at)
        }
    }

    fun pending(c: Context, seq: Long): Boolean = seq > 0 && RoutineLog.enabled(c) &&
        prefs(c).getLong("suggestion", 0) == seq && prefs(c).contains("offered")

    fun respond(c: Context, seq: Long, kind: String) = synchronized(RoutineLog) {
        if (!pending(c, seq)) return
        expire(c)
        val at = prefs(c).getLong("offered", 0)
        if (at == 0L) return
        prefs(c).edit().remove("offered").apply()
        RoutineLog.record(c, kind, at)
    }
}

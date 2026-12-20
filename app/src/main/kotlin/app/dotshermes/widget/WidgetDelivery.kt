package app.dotshermes.widget

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withTimeoutOrNull

// Only the confirmed tap creates this handoff. It carries IDs, never text from a launcher intent.
internal class WidgetDelivery(val clientId: String) {
    private val ready = CompletableDeferred<Unit>()
    val remoteId = MutableStateFlow<String?>(null)

    private var opened = false

    @Synchronized fun openOnce(id: String?): WidgetDelivery? {
        if (opened || id != clientId) return null
        opened = true
        return this
    }

    fun chatVisible() { ready.complete(Unit) }

    // If Android interrupts the launch, the confirmed message must still be delivered.
    suspend fun awaitChat() { withTimeoutOrNull(8_000) { ready.await() } }
}

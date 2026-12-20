package app.dotshermes.places

import android.content.Context
import android.os.SystemClock
import androidx.core.location.LocationCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withTimeoutOrNull

internal data class ChatPlace(val name: String, val point: Point)

internal class ChatPin(val initial: String) {
    val result = CompletableDeferred<ChatPlace?>()
    companion object {
        val pending = MutableStateFlow<ChatPin?>(null)
        suspend fun pick(name: String): ChatPlace? {
            val prompt = ChatPin(if (name == "a location") "" else name)
            if (!pending.compareAndSet(null, prompt)) return null
            return try { withTimeoutOrNull(35_000) { prompt.result.await() } }
            finally { pending.compareAndSet(prompt, null) }
        }
    }
}

private fun words(value: String) = value.lowercase().replace(Regex("""[^\p{L}\p{M}\p{N}]+"""), " ").trim()

// Require the complete venue name AND an address component, e.g. "City Museum, Pune".
// Provider ranking, proximity, partial names and a city centroid are never enough.
private fun PlaceMatch.matches(query: String): Boolean {
    val venue = words(title)
    val full = words(query)
    if (id.isBlank() || venue.length < 3 || !full.startsWith("$venue ")) return false
    val area = full.removePrefix("$venue ")
    return area.length >= 3 && address.split(',').any { words(it) == area }
}

internal suspend fun verifiedPlace(
    name: String, matches: List<PlaceMatch>, verify: suspend (PlaceMatch) -> PlaceMatch?,
): ChatPlace? {
    val candidate = matches.filter { it.matches(name) }.distinctBy { it.id }.singleOrNull() ?: return null
    val confirmed = verify(candidate) ?: return null
    if (confirmed.id != candidate.id || words(confirmed.title) != words(candidate.title) ||
        !confirmed.matches(name)) return null
    val pin = confirmed.point ?: return null
    if (pin.lat !in -90.0..90.0 || pin.lng !in -180.0..180.0) return null
    return ChatPlace(name, pin)
}

// A chat lookup never changes the saved places used by Settings or other rules.
internal suspend fun resolveChatPlace(
    context: Context, input: String, current: () -> Boolean,
    lookup: suspend (String) -> ChatPlace? = { name ->
        val search = PlaceSearch(context)
        verifiedPlace(name, search.suggest(name, null), search::verified)
    },
    pick: suspend (String) -> ChatPlace? = ChatPin.Companion::pick,
): ChatPlace? {
    if (!current()) return null
    val places = Places(context)
    val name = placeKey(input)
    val keys = places.names()
    val saved = keys.filter { words(placeKey(it)) == words(name) }
    val exact = when {
        name in keys -> name
        name == "ghar" && "home" in keys -> "home"
        else -> saved.singleOrNull()
    }
    if (exact != null) places.point(exact)?.let { return ChatPlace(exact, it) }
    val pin = withTimeoutOrNull(4_500) {
        try {
            when {
                name == "here" && context.fineLocation() -> context.locate()
                    ?.takeIf { !LocationCompat.isMock(it) && it.accuracy <= RADIUS / 2 }
                    ?.usablePin(SystemClock.elapsedRealtimeNanos())?.let { ChatPlace("here", it) }
                saved.isNotEmpty() || name in setOf("here", "home", "work", "ghar", "a location") -> null
                name.contains(' ') -> lookup(name)
                else -> null
            }
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { null }
    }
    if (!current()) return null
    return (pin ?: pick(name))?.takeIf { current() }
}

package app.dotshermes.data.webpair

import app.dotshermes.data.AgentRegistry
import app.dotshermes.data.model.ConnectionState
import app.dotshermes.ui.DotAppearance
import app.dotshermes.ui.displayName
import app.dotshermes.ui.dot.DotAccessory
import app.dotshermes.ui.dot.DotSpecies
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import java.util.concurrent.TimeUnit

/** Pourquoi un agent n'a pas été transmis au navigateur. */
sealed interface AgentIssue {
    val name: String

    /** Pas connecté en ce moment : seul un agent joignable peut délivrer un jeton web. */
    data class Offline(override val name: String) : AgentIssue

    /** Le gateway refuse l'origine : il faut l'ajouter à `DOTS_WEB_ORIGINS` (ou `install.sh --web-origin`). */
    data class OriginNotAllowed(override val name: String, val origin: String) : AgentIssue

    /** Plugin trop ancien pour l'app web. */
    data class Unsupported(override val name: String) : AgentIssue

    /** Connecté, mais pas de réponse dans les 10 s. */
    data class NoReply(override val name: String) : AgentIssue
}

/** Échec de l'appairage dans son ensemble. */
enum class PairFailure {
    /** Aucun agent n'a délivré de jeton : rien à transmettre (le détail est dans les [AgentIssue]). */
    NothingShared,

    /** Le relais a déjà un dépôt pour ce QR code (409) : il a expiré ou servi ; en afficher un nouveau. */
    Expired,

    /** Le relais refuse l'identifiant (400) : QR code invalide. */
    InvalidQr,

    /** Relais injoignable ou réponse inattendue. */
    Network,
}

/** Issue d'un appairage : les agents transmis, ceux qui ne l'ont pas été et pourquoi, l'échec éventuel. */
data class PairReport(val shared: List<String>, val issues: List<AgentIssue>, val failure: PairFailure?)

class WebPairer(
    private val agents: AgentRegistry,
    private val client: OkHttpClient = OkHttpClient.Builder().callTimeout(20, TimeUnit.SECONDS).build(),
) {
    suspend fun pair(qr: PairQr): PairReport {
        val link = app.dotshermes.widget.TaskWidget.owner(agents.store.agents.value)
            ?.takeIf { it.id == agents.activeId.value }
            ?: return PairReport(emptyList(), emptyList(), PairFailure.NothingShared)
        val repo = agents.repo(link.id)
        val look = agents.appearance(link.id).state.value
        val name = look.displayName
        fun failed(issue: AgentIssue) = PairReport(emptyList(), listOf(issue), PairFailure.NothingShared)
        if (repo.connection.value !is ConnectionState.Connected) return failed(AgentIssue.Offline(name))
        val grant = when (val result = repo.createWebToken(qr.origin, label(qr))) {
            is WebTokenResult.Granted -> result
            is WebTokenResult.OriginNotAllowed -> return failed(AgentIssue.OriginNotAllowed(name, result.origin.ifEmpty { qr.origin }))
            WebTokenResult.Unsupported -> return failed(AgentIssue.Unsupported(name))
            WebTokenResult.Unavailable -> return failed(AgentIssue.NoReply(name))
        }
        val identity = JSONObject()
            .put("url", link.url).put("token", grant.token).put("session_id", grant.sessionId)
            .put("agent_id", repo.serverAgent.value?.id ?: link.remoteId ?: JSONObject.NULL)
            .put("name", name).put("species", look.species.wireId)
            .put("palette", look.palette.id).put("accessory", look.accessory.wireId)
        // The encrypted pairing protocol retains its single-element array for older browsers.
        val payload = JSONObject().put("v", WebPairing.VERSION)
            .put("agents", JSONArray().put(identity)).put("lang", Locale.getDefault().language)
            .put("issued_at", System.currentTimeMillis()).toString()
        val failure = post(qr, WebPairing.encrypt(qr, payload.toByteArray(Charsets.UTF_8)))
        if (failure != null) repo.revokeWebSession(grant.sessionId)
        return PairReport(if (failure == null) listOf(name) else emptyList(), emptyList(), failure)
    }

    /** Dépose le message chiffré ; null si le relais l'a gardé (201). */
    private suspend fun post(qr: PairQr, deposit: PairDeposit): PairFailure? = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(qr.relayUrl)
            .post(deposit.toJson().toRequestBody("application/json".toMediaType()))
            .build()
        try {
            client.newCall(request).execute().use { response ->
                when (response.code) {
                    201, 200 -> null
                    409 -> PairFailure.Expired
                    400 -> PairFailure.InvalidQr
                    else -> PairFailure.Network
                }
            }
        } catch (e: IOException) {
            PairFailure.Network
        } catch (e: IllegalArgumentException) {
            PairFailure.InvalidQr
        }
    }

    /** Nom de la session dans la liste des navigateurs : « dots.vercel.app · 4 nov. 2026 18:05 » (80 caractères au plus côté gateway). */
    private fun label(qr: PairQr): String {
        val date = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT).withLocale(Locale.getDefault()).format(ZonedDateTime.now())
        return "${qr.host} · $date".take(80)
    }
}

/** Identifiants du message d'appairage : en minuscules, indépendants des noms d'énumération Kotlin. */
val DotSpecies.wireId: String
    get() = when (this) {
        DotSpecies.Galet -> "galet"
        DotSpecies.Menaka, DotSpecies.Nuage -> "nuage"
        DotSpecies.Pave -> "pave"
    }

val DotAccessory.wireId: String
    get() = when (this) {
        DotAccessory.WingedCap -> "winged_cap"
        DotAccessory.None -> "none"
    }

package app.dotshermes.data.model

import java.time.Instant
import androidx.annotation.StringRes
import app.dotshermes.R

enum class Sender { User, Agent }

/** Ordre significatif : un accusé ne peut que progresser (Sending → Sent → Read). */
enum class Delivery { Failed, Sending, Sent, Read }

enum class SendFailure { Rejected, Unavailable, TooLarge, Unconfirmed }

enum class StepState { Pending, Running, Done }

enum class ApprovalStatus { Pending, Approved, Declined }

data class TaskStep(val label: String, val state: StepState)

sealed interface MessageContent {
    /** Read-only record. Never a reply, a command or a pending approval. */
    data class Action(val label: String, val detail: String) : MessageContent

    /** A call record, never parsed as Markdown, a voice recording or an assistant turn. */
    data class AudioCall(
        val incoming: Boolean, val seconds: Int, val summary: String, val missed: Boolean = false,
    ) : MessageContent

    data class Text(val text: String, val isFinal: Boolean = true, val edited: Boolean = false) : MessageContent

    /** Travail de fond de l'agent, affiché comme une carte de progression. */
    data class Task(val title: String, val steps: List<TaskStep>) : MessageContent {
        val doneCount: Int get() = steps.count { it.state == StepState.Done }
        val isComplete: Boolean get() = doneCount == steps.size
    }

    /** Action sensible que l'agent ne fera qu'avec le feu vert de l'utilisateur. */
    data class Approval(
        val title: String,
        val detail: String,
        val status: ApprovalStatus = ApprovalStatus.Pending,
    ) : MessageContent

    /** Question de l'agent ; sans [choices], la réponse se tape simplement dans la conversation. */
    /**
     * Message vocal. [localPath] : fichier sur l'appareil (enregistré ici ou déjà téléchargé) ;
     * sinon l'audio se récupère auprès du gateway. [transcript] : ce que Hermes a entendu (STT).
     */
    data class Voice(
        val durationMs: Long,
        val waveform: List<Float>,
        val localPath: String? = null,
        val transcript: String? = null,
        val name: String = "Voice message.m4a",
        val mime: String = "audio/mp4",
    ) : MessageContent

    /** Pièce jointe (photo, PDF, vidéo…) dans un sens ou dans l'autre, avec sa légende éventuelle. */
    data class File(
        val name: String,
        val mime: String,
        val size: Long,
        val localPath: String? = null,
        val caption: String = "",
        val ticketUntil: Long? = null,
    ) : MessageContent {
        val isImage: Boolean get() = mime.startsWith("image/")
    }

    /** L'agent bloque sur une page (connexion, captcha…) et attend que l'utilisateur prenne la main. */
    data class Takeover(val reason: String, val pending: Boolean = true) : MessageContent

    data class Clarify(
        val question: String,
        val choices: List<String>,
        val answer: String? = null,
    ) : MessageContent
}

enum class ReminderKind { Reminder, Alarm }

data class ChatMessage(
    /** Clé locale stable (sert de clé d'affichage). */
    val id: String,
    val sender: Sender,
    val content: MessageContent,
    val sentAt: Instant,
    val delivery: Delivery = Delivery.Read,
    /** Une réaction emoji au plus par participant. */
    val reactions: Map<Sender, String> = emptyMap(),
    /** Identifiant attribué par le gateway, connu après l'accusé de réception. */
    val remoteId: String? = null,
    /** Côté agent : identifiant distant du message utilisateur auquel il répond (rattache les outils). */
    val turn: String? = null,
    /** Rang dans l'historique du gateway : sert à demander la page précédente. */
    val seq: Long? = null,
    /** Salon de groupe : le sous-dot invité qui a dit ce message ; null = le dot de la conversation. */
    val speaker: String? = null,
    /** Son nom au moment où il a parlé : le fil le montre encore une fois ce sous-dot fermé. */
    val speakerName: String? = null,
    val clientId: String? = null,
    val failure: SendFailure? = null,
    val album: Boolean = false,
    /** Explicit reply to a message in this chat, independent of the gateway's tool turn. */
    val replyTo: String? = null,
    val reminderKind: ReminderKind? = null,
    /** Only for an explicit tap. Empty means a plain reminder, null means it cannot reopen. */
    val reminderCheckin: String? = null,
    val workResult: Boolean = false,
) {
    val isFinal: Boolean get() = (content as? MessageContent.Text)?.isFinal ?: true
}

enum class ToolState { Running, Done, Error }

/** Famille d'outil : choisit l'icône du sur-message (le libellé vient du gateway). */
enum class ToolKind { Terminal, Read, Search, Write, Web, Skill, Memory, Code, Delegate, Plan, Schedule, Vision, Image, Audio, Send, Tool }

/**
 * Un appel d'outil de l'agent pendant un tour (lecture de skill, commande, recherche…).
 * Ce n'est pas un message : il s'affiche en sur-message au-dessus de la réponse du tour [turn].
 */
data class ToolCall(
    val id: String,
    val turn: String?,
    val kind: ToolKind,
    val label: String,
    val detail: String,
    val state: ToolState,
    val startedAt: Instant,
    val durationMs: Long? = null,
    /** Nom technique de l'outil côté Hermes (`terminal`, `web_search`…), pour traduire son libellé. */
    val name: String = "",
    val seq: Long? = null,
)

sealed interface AgentActivity {
    data object Idle : AgentActivity
    data object Thinking : AgentActivity
    data object Typing : AgentActivity
    data object Reacting : AgentActivity
    data class Working(val label: String) : AgentActivity
}

sealed interface ConnectionState {
    data object Disconnected : ConnectionState
    data class Connecting(val step: String) : ConnectionState
    /** [online] passe à false pendant une reconnexion automatique : la conversation reste affichée. */
    data class Connected(
        val gatewayUrl: String,
        val latencyMs: Int,
        val online: Boolean = true,
        val demo: Boolean = false,
    ) : ConnectionState
    data class Failed(val reason: String) : ConnectionState
}

data class GatewayConfig(val url: String, val token: String) {
    val isDemo: Boolean get() = url.trim().equals(DEMO_URL, ignoreCase = true)

    companion object {
        /** Adresse spéciale qui bascule sur l'agent simulé. */
        const val DEMO_URL = "demo"
    }
}

data class AgentProfile(val name: String, val tagline: String)

/** Dernière image de l'écran du navigateur de l'agent. [live] : flux en cours (vue ouverte). */
class ScreenState(
    val frame: ByteArray? = null,
    val url: String = "",
    val title: String = "",
    val live: Boolean = false,
    /** Le gateway n'a aucun navigateur ouvert en ce moment. */
    val idle: Boolean = false,
    val receivedAt: Instant? = null,
) {
    val hasFrame: Boolean get() = frame != null

    fun copy(live: Boolean = this.live, idle: Boolean = this.idle) = ScreenState(frame, url, title, live, idle, receivedAt)
}

/** Tâche planifiée (cron) de l'agent, telle que la décrit Hermes. */
data class CronJob(
    val id: String,
    val name: String,
    val schedule: String,
    val state: String,
    val enabled: Boolean,
    val nextRunAt: Instant?,
    val lastRunAt: Instant?,
    val lastStatus: String?,
    val prompt: String,
) {
    val finished: Boolean get() = state == "completed"
    val paused: Boolean get() = state == "paused" || (!enabled && !finished)
}

/** Ce que fait l'agent en arrière-plan : tâches planifiées, tour en cours, navigateur ouvert. */
data class ActivitySnapshot(
    val crons: List<CronJob>,
    val busyTurn: String?,
    val browserOpen: Boolean,
)

/**
 * Consommation d'une heure UTC (trame `usage`) : [hour] compte les heures depuis l'époque Unix,
 * [tokens] tout ce que l'agent a dépensé (tâches planifiées comprises), [messages] ceux échangés dans l'app.
 */
data class UsageHour(val hour: Long, val tokens: Long, val messages: Int)

/** Réponse du gateway pour la fenêtre [from, to) : seules les heures actives y figurent. */
data class UsageWindow(val from: Instant, val to: Instant, val hours: List<UsageHour>)

/** Geste de l'utilisateur sur l'écran du navigateur de l'agent (prise en main). x, y : fractions de l'image. */
sealed interface ScreenInput {
    data class Tap(val x: Float, val y: Float) : ScreenInput
    data class Scroll(val x: Float, val y: Float, val dy: Float) : ScreenInput
    data class Type(val text: String) : ScreenInput {
        companion object {
            const val LIMIT = 1_000
            // The gateway counts Unicode code points, not UTF-16 units.
            fun fits(value: CharSequence) = value.length <= LIMIT * 2 &&
                Character.codePointCount(value, 0, value.length) <= LIMIT
        }
    }
    data class Key(val key: String) : ScreenInput
    data class Viewport(val desktop: Boolean) : ScreenInput
}

enum class CronAction(val wire: String) { Pause("pause"), Resume("resume"), Run("run") }

/** Conversation du dot principal ; chaque sous-dot a la sienne (et donc sa propre session Hermes). */
const val MAIN_CHAT = "owner"

/** Temporaire : une mission, puis on le ferme. Permanent : un spécialiste durable, avec son nom et sa mascotte. */
enum class DotKind(val wire: String, @StringRes val label: Int) {
    Temporary("temporary", R.string.dot_kind_temporary),
    Permanent("permanent", R.string.dot_kind_permanent),
}

data class SubDot(
    val id: String,
    val name: String,
    val kind: DotKind,
    /** Mission (temporaire) ou spécialisation (permanent) : devient la consigne de sa conversation. */
    val mission: String,
    val species: String,
    val palette: String,
    val accessory: String,
    val createdAt: Instant,
    val lastActivityAt: Instant?,
)

/** Ce que l'utilisateur saisit pour créer ou modifier un sous-dot. */
data class SubDotDraft(
    val name: String,
    val kind: DotKind,
    val mission: String,
    val species: String,
    val palette: String,
    val accessory: String,
)

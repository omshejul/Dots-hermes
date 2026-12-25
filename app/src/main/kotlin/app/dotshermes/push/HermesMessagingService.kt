package app.dotshermes.push

import app.dotshermes.AppContainer
import app.dotshermes.data.model.MAIN_CHAT
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

/**
 * Réception FCM. Le plugin « dots » envoie des messages *data* uniquement (kind, id, title, body) :
 * c'est l'app qui compose la notification, pour garder le style conversation et la réponse rapide.
 */
class HermesMessagingService : FirebaseMessagingService() {

    private companion object {
        /** Préfixe des plugins « dots » d'avant la traduction : du protocole, pas un texte de l'app. */
        const val LEGACY_APPROVAL_PREFIX = "Feu vert demandé : "
    }

    override fun onNewToken(token: String) {
        AppContainer.chatRepository.setPushToken(token)
    }

    override fun onMessageReceived(message: RemoteMessage) {
        // Le gateway ne pousse qu'app cachée, mais un push peut croiser le retour au premier plan.
        if (message.data["chat"]?.let { it != MAIN_CHAT } == true || message.data.containsKey("room") || message.data.containsKey("speaker")) return
        val body = message.data["body"].orEmpty()
        val kind = message.data["kind"].orEmpty()
        if (kind == "message_proof") {
            app.dotshermes.device.PhoneSend.receive(message.data)
            return
        }
        val id = message.data["id"].orEmpty()
        // L'agent qui écrit (champ `agent`, plugin 1.2+). Pas d'agent sûr (retiré de l'app, ambigu) :
        // rien n'est affiché, plutôt qu'une réponse rapide qui partirait vers l'agent d'à côté.
        val agent = AppContainer.agents.store.forPush(message.data["agent"])?.id ?: return
        message.data["followup_until"]?.toLongOrNull()?.let {
            PersonalCheck.hint(this, message.data["agent"].orEmpty(), it)
        }
        if (body.isBlank() || kind == "followup_hint") return
        if (kind.startsWith("reminder") && id.isNotBlank()) {
            if (message.data["urgent"] == "true") {
                Alarms.deliver(this,Ring(id,agent,body,message.data["description"].orEmpty(),
                    message.data["at"]?.toLongOrNull() ?: System.currentTimeMillis(), checkin=message.data["checkin"].orEmpty(), period=message.data["period"]?.toIntOrNull() ?: 0,
                    wakeUp=message.data["wake_up"] == "true", wakeReleased=message.data["wake_released"] == "true"))
                return
            }
            DueReminders.deliver(this, DueReminder(id, body, agent, kind == "reminder_group",
                at = message.data["ts"]?.toLongOrNull() ?: System.currentTimeMillis(),
                checkin = if (kind == "reminder_call") "voice_call" else message.data["checkin"].orEmpty()))
            return
        }
        val seq = message.data["seq"]?.toLongOrNull()
        if (kind == "message" && seq != null && seq > 0) {
            if (message.data["personal_check"] == "true" && app.dotshermes.widget.TaskWidget.owner()?.id == agent)
                app.dotshermes.device.RoutineFeedback.offered(this, seq, message.data["ts"]?.toLongOrNull() ?: 0L)
            if (message.data["chat"].orEmpty().ifEmpty { MAIN_CHAT } == MAIN_CHAT)
                app.dotshermes.widget.TaskWidget.refresh(this)
            AppContainer.agents.repo(agent).receipts.incoming(
                message.data["chat"].orEmpty().ifEmpty { MAIN_CHAT }, seq, body, message.data["title"].orEmpty(),
                cardId = id.takeIf { it.isNotBlank() && message.data["html_card"] == "true" },
                personal = message.data["personal_check"] == "true")
            return
        }
        if (AppContainer.inForeground) return
        if (kind == "approval" && id.isNotEmpty()) {
            // Le plugin envoie la commande seule ; les anciennes versions la préfixaient : on retire ce préfixe.
            Notifications.showApproval(this, agent, id, body.removePrefix(LEGACY_APPROVAL_PREFIX))
        } else {
            Notifications.showAgentMessage(
                this, agent = agent, kind = kind, body = body,
                chat = message.data["chat"].orEmpty().ifEmpty { MAIN_CHAT }, title = message.data["title"].orEmpty(),
            )
        }
    }
}

package app.dotshermes.push

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.util.LruCache
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.IconCompat
import app.dotshermes.AppContainer
import app.dotshermes.LauncherIcon
import app.dotshermes.MainActivity
import app.dotshermes.R
import app.dotshermes.ui.chat.notificationCardText
import app.dotshermes.ui.DotAppearance
import app.dotshermes.ui.displayName
import app.dotshermes.data.AgentStore
import app.dotshermes.data.model.MAIN_CHAT
import app.dotshermes.ui.dots.appearance
import app.dotshermes.ui.dot.DotSpecies
import app.dotshermes.ui.dot.art
import androidx.compose.ui.graphics.toArgb

/**
 * Notifications de conversation : une par agent, empilée façon messagerie, avec réponse rapide.
 * Chaque notification (et chacun de ses boutons) porte l'agent qui a écrit : la réponse et le feu
 * vert repartent vers lui, jamais vers l'agent affiché à l'écran.
 */
object Notifications {
    /** Fil de l'agent historique : le même identifiant qu'avant le multi-agents. */
    private const val PRIMARY_CONVERSATION_ID = 1
    const val KEY_REPLY = "reply_text"
    internal data class OpenChat(
        val agent: String, val chat: String, val at: Long = android.os.SystemClock.elapsedRealtimeNanos(),
        val reminderKey: String? = null,
        val addReminder: Boolean = false, val completion: app.dotshermes.widget.WidgetDelivery? = null,
    )
    internal val requestedChat = kotlinx.coroutines.flow.MutableStateFlow<OpenChat?>(null)
    const val EXTRA_CHAT = "chat"
    const val EXTRA_AGENT = "agent"

    private val MarkdownMarks = Regex("""\*\*|`|^#{1,6}\s+""", RegexOption.MULTILINE)

    // Resolve the sender, even when another agent is open or a push wakes a cold process.
    internal fun appearance(agent: String = "", chat: String = MAIN_CHAT): DotAppearance {
        val agents = AppContainer.agents
        val id = agent.ifEmpty { agents.activeId.value ?: AgentStore.PRIMARY_ID }
        val main = agents.appearance(id).state.value
        if (chat == MAIN_CHAT) return main
        return agents.repo(id).dots.value.firstOrNull { it.id == chat }?.appearance(main) ?: main
    }

    internal fun accent(agent: String = "") = appearance(agent).palette.base.toArgb()

    fun createChannel(context: Context) { ChatSound.channel(context) }

    /**
     * Message d'un dot. Tous les dots partagent un seul fil de notification, chacun sous son nom :
     * [title] vient du gateway pour un sous-dot (vide pour le principal, dont le nom est choisi ici).
     */
    fun showAgentMessage(context: Context, agent: String, kind: String, body: String, chat: String = MAIN_CHAT, title: String = "", count: Int = 1, seq: Long = 0): String? {
        val card = if (kind == "message") notificationCardText(body) else null
        val text = when (kind) {
            "approval" -> "🔐 $body"
            "clarify" -> "❓ $body"
            else -> card?.caption ?: body.take(1500)
        }.replace(MarkdownMarks, "")
        post(context, agent, alert = true, chat = chat, count = count, seq = seq) { style, look ->
            style.addMessage(text, System.currentTimeMillis(), sender(context, agent, chat, title, look))
        }
        return card?.html
    }

    /** La réponse rapide s'ajoute au fil de la notification, sans re-sonner. */
    fun showOwnReply(context: Context, agent: String, text: String, delivered: Boolean, chat: String = MAIN_CHAT) {
        val shown = if (delivered) text else context.getString(R.string.notif_reply_not_sent, text)
        post(context, agent, alert = false, chat = chat) { style, _ -> style.addMessage(shown, System.currentTimeMillis(), null as Person?) }
    }

    private fun conversationId(agent: String, chat: String) =
        if (chat == MAIN_CHAT && agent == AgentStore.PRIMARY_ID) PRIMARY_CONVERSATION_ID
        else 0x40000000 or ("$agent/$chat".hashCode() and 0x3fffffff)

    @android.annotation.SuppressLint("MissingPermission")
    @Synchronized fun readThrough(context: Context, agent: String, chat: String, seq: Long, remaining: Int, exact: Boolean = false) {
        val manager = context.getSystemService(NotificationManager::class.java)
        val id = conversationId(agent, chat)
        if (remaining == 0) {
            manager.cancel(id)
            return
        }
        val notification = manager.activeNotifications.firstOrNull { it.id == id }?.notification ?: return
        if (!canNotify(context)) return
        val style = conversation(notification) ?: return
        val picture = notification.extras.containsKey(HISTORY)
        val last = style.messages.lastOrNull()
        style.messages.removeAll { it.extras.getLong("seq") in (if (exact) seq..seq else 1..seq) }
        val builder = NotificationCompat.Builder(context, notification).setNumber(remaining).setOnlyAlertOnce(true)
        if (picture && last != null && last === style.messages.lastOrNull()) {
            builder.extras.putBundle(HISTORY, Bundle().also(style::addCompatExtras))
        } else {
            builder.extras.remove(HISTORY)
            builder.setStyle(style)
        }
        manager.notify(id, builder.build())
    }

    /**
     * Demande de feu vert : notification à part (une par commande), avec ses deux boutons.
     * La commande s'affiche en entier une fois dépliée : on décide en connaissance de cause.
     */
    internal fun reminder(context: Context, item: DueReminder) {
        if (item.agent.isNotEmpty() && !canNotify(context)) return
        val (batch, body, agent, group) = item
        val name = if (agent.isEmpty()) "Menaka" else agentName(agent)
        val builder = approvalBuilder(context, agent, name, body)
            .setContentIntent(item.open(context)).setOnlyAlertOnce(true)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body)).setAutoCancel(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setTimeoutAfter(2 * 3600000L)
        if (item.voiceCall) {
            val channel = android.app.NotificationChannel("voice-calls", "Voice calls", NotificationManager.IMPORTANCE_HIGH)
            channel.setSound(android.provider.Settings.System.DEFAULT_RINGTONE_URI, android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_NOTIFICATION_RINGTONE).build())
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
            builder.setChannelId(channel.id).setCategory(NotificationCompat.CATEGORY_CALL)
                .setContentText("Incoming voice call").setStyle(null)
                .setTimeoutAfter(item.ringRemaining().coerceAtLeast(1L))
                .addAction(0, "View call", item.open(context))
        }
        if (group) for ((action, label) in listOf("done" to "Done", "later" to "Later", "tomorrow" to "Tomorrow")) {
            val intent = Intent(context, ReminderReceiver::class.java).setAction(action)
                .setData(android.net.Uri.parse("menaka://reminder/$batch/$action"))
                .putExtra("batch", batch).putExtra("agent", agent)
            val pending = PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            builder.addAction(NotificationCompat.Action.Builder(0, "All: $label", pending)
                .setAuthenticationRequired(true).build())
        }
        NotificationManagerCompat.from(context).notify(item.tag, 4, builder.build())
    }

    fun showApproval(context: Context, agent: String, approvalId: String, command: String) {
        if (!canNotify(context)) return
        fun answer(approved: Boolean) = NotificationCompat.Action.Builder(
            R.drawable.ic_stat_hermes, context.getString(if (approved) R.string.action_approve else R.string.action_decline),
            PendingIntent.getBroadcast(
                context, (approvalId + approved).hashCode(),
                Intent(context, ApprovalReceiver::class.java)
                    .putExtra(EXTRA_AGENT, agent)
                    .putExtra(ApprovalReceiver.EXTRA_APPROVAL_ID, approvalId)
                    .putExtra(ApprovalReceiver.EXTRA_APPROVED, approved),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            ),
        ).setShowsUserInterface(false).build()
        val text = command.replace(MarkdownMarks, "")
        val notification = approvalBuilder(context, agent, context.getString(R.string.notif_approval_title, agentName(agent)), text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .addAction(answer(false))
            .addAction(answer(true))
            .setAutoCancel(false)
            .build()
        NotificationManagerCompat.from(context).notify(approvalNotificationId(approvalId), notification)
    }

    /** Juste après l'appui : les boutons disparaissent pendant l'envoi (pas de double réponse). */
    fun showApprovalPending(context: Context, agent: String, approvalId: String, approved: Boolean) {
        if (!canNotify(context)) return
        val notification = approvalBuilder(
            context, agent,
            context.getString(if (approved) R.string.notif_approval_approving else R.string.notif_approval_declining),
            context.getString(R.string.notif_approval_sending, agentName(agent)),
        )
            .setOnlyAlertOnce(true)
            .setProgress(0, 0, true)
            .build()
        NotificationManagerCompat.from(context).notify(approvalNotificationId(approvalId), notification)
    }

    /** Résultat : confirmation qui s'efface seule, ou invitation à ouvrir l'app si l'envoi a échoué. */
    fun showApprovalOutcome(context: Context, agent: String, approvalId: String, approved: Boolean, delivered: Boolean) {
        if (!canNotify(context)) return
        val builder = if (delivered) {
            approvalBuilder(
                context, agent,
                context.getString(if (approved) R.string.notif_approval_approved else R.string.notif_approval_declined),
                context.getString(if (approved) R.string.notif_approval_approved_text else R.string.notif_approval_declined_text, agentName(agent)),
            ).setTimeoutAfter(4_000)
        } else {
            approvalBuilder(context, agent, context.getString(R.string.notif_approval_not_sent), context.getString(R.string.notif_approval_not_sent_text))
        }
        NotificationManagerCompat.from(context).notify(approvalNotificationId(approvalId), builder.setOnlyAlertOnce(true).build())
    }

    /** Réglé ailleurs (dans l'app, sur un autre appareil) : la notification n'a plus lieu d'être. */
    fun cancelApproval(context: Context, approvalId: String) =
        NotificationManagerCompat.from(context).cancel(approvalNotificationId(approvalId))

    private fun approvalNotificationId(approvalId: String) = 1_000 + (approvalId.hashCode() and 0x0FFFFFFF)

    private fun approvalBuilder(context: Context, agent: String, title: String, text: String) = NotificationCompat.Builder(context, ChatSound.channel(context))
        .setSmallIcon(R.drawable.ic_stat_hermes)
        .setColor(accent(agent))
        .setContentTitle(title)
        .setContentText(text)
        .setCategory(NotificationCompat.CATEGORY_REMINDER)
        .setPriority(NotificationCompat.PRIORITY_HIGH)
        .setContentIntent(openApp(context, agent))

    private fun canNotify(context: Context) = Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    /** Ouvre l'app sur l'agent qui demande le feu vert (code de requête propre à l'agent). */
    private fun openApp(context: Context, agent: String) = PendingIntent.getActivity(
        context, 50_000 + conversationId(agent, MAIN_CHAT),
        Intent(context, MainActivity::class.java).putExtra(EXTRA_AGENT, agent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    /** [chat] : conversation du dernier message ; « Répondre » et l'ouverture de l'app y mènent. */
    @Synchronized private fun post(context: Context, agent: String, alert: Boolean, chat: String, count: Int? = null, seq: Long = 0, add: (NotificationCompat.MessagingStyle, DotAppearance) -> Unit) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val id = conversationId(agent, chat)
        val style = currentStyle(context, id) ?: NotificationCompat.MessagingStyle(me(context))
        val look = appearance(agent, chat)
        add(style, look)
        if (seq > 0) style.messages.last().extras.putLong("seq", seq)

        // Un code de requête par agent : avec FLAG_UPDATE_CURRENT, un code commun ferait répondre
        // le fil d'un agent avec les extras (agent, conversation) du dernier agent notifié.
        val open = PendingIntent.getActivity(
            context, id,
            Intent(context, MainActivity::class.java).putExtra(EXTRA_AGENT, agent).putExtra(EXTRA_CHAT, chat)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        // Mutable : le système doit pouvoir y glisser le texte saisi (RemoteInput).
        val reply = PendingIntent.getBroadcast(
            context, id, Intent(context, ReplyReceiver::class.java).putExtra(EXTRA_AGENT, agent).putExtra(EXTRA_CHAT, chat)
                .putExtra("seq", seq),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
        )
        val replyAction = NotificationCompat.Action.Builder(R.drawable.ic_stat_hermes, context.getString(R.string.action_reply), reply)
            .addRemoteInput(RemoteInput.Builder(KEY_REPLY).setLabel(context.getString(R.string.composer_placeholder, dotName(agent, chat))).build())
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
            .setShowsUserInterface(false)
            .build()

        val notification = NotificationCompat.Builder(context, ChatSound.channel(context))
            .setSmallIcon(R.drawable.ic_stat_hermes)
            .setColor(look.palette.base.toArgb())
            .setStyle(style)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .apply {
                if (chat == MAIN_CHAT && app.dotshermes.device.RoutineFeedback.pending(context, seq) &&
                    app.dotshermes.widget.TaskWidget.owner()?.id == agent) {
                    setDeleteIntent(PendingIntent.getBroadcast(context, id,
                        Intent(context, ReplyReceiver::class.java).setAction("dismiss-check-in")
                            .putExtra(EXTRA_AGENT, agent).putExtra("seq", seq),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
                }
            }
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(open)
            .addAction(replyAction)
            .setNumber(count ?: AppContainer.agents.repo(agent).unread.value[chat] ?: 0)
            .setAutoCancel(seq == 0L)
            .setOnlyAlertOnce(!alert)
            .apply {
                if (QuietReminders.busy(context, agent) || QuietReminders.asleep(context, agent)) setSilent(true)
            }
            .build()
        NotificationManagerCompat.from(context).notify(id, notification)
    }

    /** Reprend le fil déjà affiché de cet agent pour y empiler le nouveau message. */
    private fun currentStyle(context: Context, id: Int): NotificationCompat.MessagingStyle? {
        val active = context.getSystemService(NotificationManager::class.java).activeNotifications
            .firstOrNull { it.id == id } ?: return null
        return conversation(active.notification)
    }

    // BigPicture and MessagingStyle are mutually exclusive. Save the sanitized thread
    // with the picture so the next reply and partial reads retain previous messages.
    private const val HISTORY = "menaka.messaging"
    private fun conversation(notification: Notification): NotificationCompat.MessagingStyle? {
        val saved = notification.extras.getBundle(HISTORY)
        val source = if (saved == null) notification else Notification().apply { extras = saved }
        return NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(source)
    }

    private fun pendingCard(context: Context, id: Int, seq: Long): Pair<Notification, NotificationCompat.MessagingStyle>? {
        if (!canNotify(context) || seq <= 0) return null
        val current = context.getSystemService(NotificationManager::class.java).activeNotifications
            .firstOrNull { it.id == id && it.tag == null }?.notification ?: return null
        if (current.extras.containsKey(HISTORY)) return null
        val thread = conversation(current) ?: return null
        if (thread.messages.lastOrNull()?.extras?.getLong("seq") != seq) return null
        return current to thread
    }

    internal fun awaitingCard(context: Context, agent: String, chat: String, seq: Long) =
        pendingCard(context, conversationId(agent, chat), seq) != null

    @android.annotation.SuppressLint("MissingPermission")
    @Synchronized internal fun showCardPicture(context: Context, agent: String, chat: String, seq: Long, image: Bitmap): Boolean {
        val id = conversationId(agent, chat)
        val (notification, style) = pendingCard(context, id, seq) ?: return false
        val last = style.messages.last()
        val builder = NotificationCompat.Builder(context, notification)
            .setContentTitle(last.person?.name).setContentText(last.text)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setOnlyAlertOnce(true)
            .setStyle(NotificationCompat.BigPictureStyle().bigPicture(image)
                .setSummaryText(last.text).setContentDescription(last.text))
        builder.extras.putBundle(HISTORY, Bundle().also(style::addCompatExtras))
        return try {
            context.getSystemService(NotificationManager::class.java).notify(id, builder.build())
            true
        } catch (_: RuntimeException) {
            false // Keep the caption if the system rejects a bitmap.
        }
    }

    private fun me(context: Context) = Person.Builder().setName(context.getString(R.string.notif_me)).setKey("me").build()

    // Each custom shade has a distinct 192px portrait. Keep only the most recent ones.
    private val avatarCache = LruCache<String, IconCompat>(8)

    /**
     * L'expéditeur : le dot principal sous le nom, la mascotte et la couleur choisis dans l'app, ou un
     * sous-dot avec les siens (connus si l'app tourne ; sinon son nom envoyé par le gateway suffit).
     */
    private fun sender(context: Context, agent: String, chat: String, title: String, look: DotAppearance): Person {
        val name = if (chat == MAIN_CHAT) look.displayName else title.ifBlank { look.displayName }
        val key = "${look.species.name}/${look.palette.id}"
        val icon = avatarCache[key] ?: IconCompat.createWithBitmap(avatar(context, look)).also { avatarCache.put(key, it) }
        return Person.Builder().setName(name).setKey("$agent/$chat").setBot(true).setIcon(icon).build()
    }

    private fun dotName(agent: String, chat: String): String =
        AppContainer.agents.repo(agent).dots.value.firstOrNull { it.id == chat }?.name ?: agentName(agent)

    private fun agentName(agent: String) = AppContainer.agents.appearance(agent).state.value.displayName

    private fun avatar(context: Context, look: DotAppearance): Bitmap {
        val size = 192
        if (look.species == DotSpecies.Menaka) {
            return LauncherIcon.portrait(context, look.palette.id, size)
        }
        val art = look.species.art
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        paint.color = look.palette.light.toArgb()
        canvas.drawCircle(size / 2f, size / 2f, size / 2f, paint)
        // Calques de 640 px : carré centré sur le corps, un peu d'air autour.
        val mid = ((art.bodyTop + art.bodyBottom) / 2 * 640).toInt()
        val src = Rect(110, mid - 210, 530, mid + 210)
        val dst = Rect(0, 0, size, size)
        for (layer in listOf(art.body(look.palette.id), art.eyesOpen, art.mouthSmile)) {
            BitmapFactory.decodeResource(context.resources, layer)?.let { canvas.drawBitmap(it, src, dst, paint) }
        }
        return out
    }
}

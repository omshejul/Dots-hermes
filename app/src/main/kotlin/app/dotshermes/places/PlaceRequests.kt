package app.dotshermes.places

import android.content.Context
import app.dotshermes.push.reminderAlertsEnabled
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

internal fun Places.summary(): JSONObject = JSONObject().put("places", JSONArray(names())).put("reminders",
    JSONArray(rules().map { (id, c, _, radius, monitor) ->
        JSONObject().put("one_time_send", monitor != null).put("radius_m", radius.toInt()).put("id", id).put("task", c.task).put("place", c.place)
            .put("transition", if (monitor != null) "server" else if (c.leave) "leave" else "arrive").put("urgent",c.urgent).put("description",c.description).put("repeat", c.repeat).put("after", c.after)
    }))

internal class PlaceRequest(val command: PlaceCommand, val action: String, val id: String, val pin: Point? = null, val respond: (JSONObject) -> Unit) {
    fun finish(status: String) {
        if (pending.compareAndSet(this, null)) respond(JSONObject().put("status", status))
    }

    companion object {
        val pending = MutableStateFlow<PlaceRequest?>(null)
        suspend fun accept(context: Context, args: JSONObject, current: () -> Boolean, respond: (JSONObject) -> Unit) {
            val places = Places(context)
            val action = args.optString("action")
            if (action == "list") return respond(places.summary())
            val id = if (action == "edit" || action == "cancel") args.optString("id") else ""
            val existing = places.rules().find { it.id == id }
            val c = PlaceCommand(placeKey(args.optString("place")), args.optString("transition") == "leave",
                if (action == "save") null else args.optString("task"), args.optBoolean("repeat"), args.optString("after"), args.optBoolean("urgent"),args.optString("description"),args.optString("checkin"))
            if ((action == "edit" && existing?.monitor != null) || action !in listOf("edit", "cancel", "add", "save") ||
                ((action == "cancel" || action == "edit") && existing == null) ||
                (action != "cancel" && (c.place.length !in 1..40 || c.task?.isBlank() == true ||
                    c.task.orEmpty().length > 500 || (c.place == "here" && action == "save") ||
                    (c.after.isNotEmpty() && !Regex("(?:[01][0-9]|2[0-3]):[0-5][0-9]").matches(c.after))))) {
                return respond(JSONObject().put("status", "invalid or no longer available"))
            }
            val pin = if (action == "add" || action == "edit") {
                if (existing != null && existing.command.place == c.place) ChatPlace(c.place, existing.point)
                else resolveChatPlace(context, c.place, current)
                    ?: return respond(JSONObject().put("status", "cancelled"))
            } else null
            if (!current() || existing != null && existing !in places.rules())
                return respond(JSONObject().put("status", "stale"))
            val command = if (action == "cancel") existing!!.command else c.copy(place = pin?.name ?: c.place)
            if (pin != null && places.accessProblem() == null && context.reminderAlertsEnabled(c.urgent)) {
                places.add(command, pin.point, id) { ok ->
                    respond(JSONObject().put("status", if (ok) "saved" else "registration failed").put("place", command.place))
                }
                return
            }
            val request = PlaceRequest(command,
                if (action == "cancel" && existing?.monitor != null) "cancel_send" else action, id, pin?.point, respond)
            if (!pending.compareAndSet(null, request)) respond(JSONObject().put("status", "busy"))
        }
    }
}

@Composable
internal fun PlacePrompt(request: PlaceRequest) {
    val context = LocalContext.current
    val cancel = { request.finish("cancelled") }
    if (request.action == "cancel" || request.action == "cancel_send") {
        val scope = rememberCoroutineScope()
        AlertDialog(onDismissRequest = cancel, title = { Text(if (request.action == "cancel_send") "Cancel this message?" else "Remove this reminder?") },
            text = { Text(if (request.action == "cancel_send") request.command.place
                else request.command.label() + "\n" + request.command.task) },
            confirmButton = { TextButton(onClick = {
                scope.launch {
                    val places = Places(context)
                    val rule = places.rules().find { it.id == request.id }
                    request.finish(if (rule != null && places.cancelMonitor(rule)) "saved" else "unconfirmed")
                }
            }) { Text("Remove") } },
            dismissButton = { TextButton(onClick = cancel) { Text("Keep") } })
    } else PlaceDialog(request.command, request.id, { request.finish("saved") }, request.pin, close = cancel)
}

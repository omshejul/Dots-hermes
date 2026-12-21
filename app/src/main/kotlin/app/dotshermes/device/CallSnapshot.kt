package app.dotshermes.device

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CallLog.Calls
import android.telephony.PhoneNumberUtils
import org.json.JSONObject

internal fun Context.hasCallAccess() =
    checkSelfPermission(Manifest.permission.READ_CALL_LOG) == PackageManager.PERMISSION_GRANTED

private val international = Regex("\\+[1-9][0-9]{6,14}")

// Never compare trailing digits. A local number needs a country to identify it.
internal fun loggedNumber(raw: String?, country: String): String? {
    val number = raw?.replace(Regex("[- .()]"), "") ?: return null
    if (international.matches(number)) return number
    if (!number.matches(Regex("[0-9]{7,17}")) || !country.matches(Regex("[a-zA-Z]{2}"))) return null
    return PhoneNumberUtils.formatNumberToE164(number, country.uppercase())
}

@SuppressLint("MissingPermission")
internal fun Context.callSnapshot(args: JSONObject?): JSONObject {
    if (!hasCallAccess()) return issue("android_permission_required")
    val number = args?.opt("call_number") as? String ?: return issue("invalid_call_check")
    val since = args.optLong("call_since_ms", 0)
    val now = System.currentTimeMillis()
    if (!international.matches(number) || since !in (now - 86_400_000)..now) return issue("invalid_call_check")

    val fallback = simCountry()
    var status = "no_match"
    contentResolver.query(Calls.CONTENT_URI, arrayOf(Calls.NUMBER, Calls.DURATION, Calls.COUNTRY_ISO),
        "${Calls.TYPE} = ? AND ${Calls.DATE} BETWEEN ? AND ?",
        arrayOf(Calls.OUTGOING_TYPE.toString(), since.toString(), now.toString()), null
    )?.use { rows ->
        while (rows.moveToNext()) {
            val country = rows.getString(2).orEmpty().ifBlank { fallback }
            if (loggedNumber(rows.getString(0), country) != number) continue
            if (rows.getLong(1) > 0) {
                status = "positive_duration"
                break
            }
            status = "attempted"
        }
    } ?: return issue("unavailable")
    return JSONObject().put("status", status)
}

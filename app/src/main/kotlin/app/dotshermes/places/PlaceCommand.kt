package app.dotshermes.places

import java.util.Locale

internal data class PlaceCommand(
    val place: String, val leave: Boolean = false, val task: String? = null, val repeat: Boolean = false,
    val after: String = "", val urgent: Boolean = false, val description: String = "", val checkin: String = ""
)

internal fun placeKey(name: String): String {
    val key = name.trim().lowercase(Locale.ROOT).replace(Regex("""\s+"""), " ").removePrefix("my ").removePrefix("the ")
    return when (key) {
        "office", "workplace", "work" -> "work"
        "house", "home" -> "home"
        "this location", "this place", "here", "current location", "this spot" -> "here"
        else -> key
    }
}

private const val HERE = "(?:this(?: location| place| spot)?|here|(?:my |the )?current location)"
private const val NAME = """([\p{L}\p{N}][\p{L}\p{N} '&.-]{0,39}?)"""
private val savePlace = Regex("""(?:(?:save|set|mark|remember|label) $HERE (?:as|to) |this (?:location|place|spot) is )(?:my )?$NAME""", RegexOption.IGNORE_CASE)
private val familiar = Regex("""(?:this|here) is (?:my )?(home|work|office|workplace|house)""", RegexOption.IGNORE_CASE)
private val reverseSave = Regex("""(?:set|save) (?:my )?$NAME (?:to|as|at) $HERE""", RegexOption.IGNORE_CASE)
private val trigger = """(when(?:ever)?|once|every time|as soon as) (?:i |i['’]m |i am )?(leave|exit|depart from|head out of|go out of|get back to|get back|get to|get(?= home)|reach|arrive at|arrive|return to|return|back at|back|at) """
private val withoutTask = Regex("""remind me $trigger$NAME""", RegexOption.IGNORE_CASE)
private val trailing = Regex("""remind me (?:to |about )?(.+?)[,]? $trigger$NAME""", RegexOption.IGNORE_CASE)
private val leading = Regex("""(?:remind me )?$trigger$NAME(?:[,;:]\s*(?:please )?(?:remind me )?(?:to |about )?| (?:please )?remind me (?:to |about )?| to | about )(.+)""", RegexOption.IGNORE_CASE)

internal fun parsePlaceCommand(input: String): PlaceCommand? {
    if (input.length > 1200 || input.startsWith(">")) return null
    val spoken = input.trim().trimEnd('.', '!', '?').replace(Regex("""\s+"""), " ")
        .replace(Regex("""^(?:hey )?(?:menaka[, ]+)?(?:(?:can|could|would) you )?(?:please )?""", RegexOption.IGNORE_CASE), "")
    val s = spoken.replace(Regex("""\b(text|message|ping) me\b""", RegexOption.IGNORE_CASE), "remind me")
    val save = (savePlace.matchEntire(s) ?: reverseSave.matchEntire(s) ?: familiar.matchEntire(s))?.groupValues?.get(1)
    if (save != null) {
        val key = placeKey(save)
        if (key != "here" && key.isNotBlank()) return PlaceCommand(key)
    }
    val end = trailing.matchEntire(s)?.groupValues
    val m = end ?: leading.matchEntire(s)?.groupValues ?: withoutTask.matchEntire(s)?.groupValues ?: return null
    if (!s.contains("remind me", true)) return null
    val (task, whenWord, verb, name) = if (end != null) m.drop(1) else listOf(m.getOrElse(4) { "" }, m[1], m[2], m[3])
    val key = placeKey(name)
    if (key.isEmpty() || key.contains(Regex("""\b(?:tomorrow|today|after|before|tonight)\b"""))) return null
    val leave = verb.lowercase() in listOf("leave","exit","depart from","head out of","go out of")
    val text = if (task.isEmpty() && spoken != s) {
        val where = if (key == "here") "this location" else key
        if (leave) "You’ve left $where." else "You’ve arrived at $where."
    } else task
    return PlaceCommand(key, leave, text, whenWord.equals("whenever", true) || whenWord.equals("every time", true))
}

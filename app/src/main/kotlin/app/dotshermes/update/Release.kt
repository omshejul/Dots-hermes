package app.dotshermes.update

data class Release(val version: String, val apkSize: Long, val sha256: String)

internal fun parseRelease(line: String): Release? {
    val fields = line.trim().split(" ")
    if (fields.size != 3 || !Regex("""[0-9]+(\.[0-9]+){2,3}""").matches(fields[0])) return null
    val size = fields[1].toLongOrNull()?.takeIf { it in 1..200_000_000L } ?: return null
    if (!Regex("[a-f0-9]{64}").matches(fields[2])) return null
    return Release(fields[0], size, fields[2])
}

/** « v0.2.0.12 » → [0, 2, 0, 12] ; null si ce n'est pas un numéro de version. */
internal fun versionParts(version: String): List<Int>? =
    version.trim().removePrefix("v").split('.').map { it.toIntOrNull() ?: return null }.takeIf { it.isNotEmpty() }

/**
 * [remote] est-elle plus récente que [local] ? Comparaison chiffre par chiffre, un chiffre manquant
 * valant 0 (« 0.2.0 » < « 0.2.0.3 »). Une version illisible n'est jamais proposée.
 */
internal fun isNewer(remote: String, local: String): Boolean {
    val r = versionParts(remote) ?: return false
    val l = versionParts(local) ?: return true
    for (i in 0 until maxOf(r.size, l.size)) {
        val a = r.getOrElse(i) { 0 }
        val b = l.getOrElse(i) { 0 }
        if (a != b) return a > b
    }
    return false
}

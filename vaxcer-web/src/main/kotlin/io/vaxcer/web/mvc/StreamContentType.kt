package io.vaxcer.web.mvc

/** Selects an offered representation. The order of the offers breaks ties in client preference. */
internal fun preferredStreamContentType(accept: List<String>, offers: List<String>): String? {
    if (accept.isEmpty()) return offers.firstOrNull()
    val ranges = accept.flatMap { it.splitOutsideQuotes(',') }.mapNotNull(::mediaRange)
    var selected: String? = null
    var best: MediaRange? = null
    for (offer in offers) {
        val type = mediaRange(offer) ?: continue
        // An exact exclusion takes precedence over a wildcard with a higher weight.
        val match = ranges.asSequence().filter { it.matches(type) }.maxWithOrNull(rangePrecedence) ?: continue
        if (match.quality > 0 && (best == null || clientPreference.compare(match, best) > 0)) {
            selected = offer
            best = match
        }
    }
    return selected
}

private class MediaRange(val type: String, val subtype: String, val parameters: Map<String, String>, val quality: Double) {
    val specificity = when {
        type == "*" -> 0
        subtype == "*" -> 1
        else -> 2
    }

    fun matches(offer: MediaRange): Boolean =
        (type == "*" || type == offer.type) && (subtype == "*" || subtype == offer.subtype) &&
            parameters.all { (key, value) -> offer.parameters[key] == value }
}

private val rangePrecedence = compareBy<MediaRange>({ it.specificity }, { it.parameters.size }, { it.quality })
private val clientPreference = compareBy<MediaRange>({ it.quality }, { it.specificity }, { it.parameters.size })
private val qualityValue = Regex("""0(?:\.[0-9]{0,3})?|1(?:\.0{0,3})?""")
private val quotedPair = Regex("""\\(.)""")

private fun mediaRange(text: String): MediaRange? {
    val fields = text.splitOutsideQuotes(';')
    val name = fields.first().trim().lowercase()
    val slash = name.indexOf('/')
    if (slash < 1 || slash == name.lastIndex) return null
    val type = name.substring(0, slash)
    val subtype = name.substring(slash + 1)
    if (type == "*" && subtype != "*") return null
    val parameters = mutableMapOf<String, String>()
    var quality = 1.0
    for (field in fields.drop(1)) {
        if (field.isBlank()) continue
        val equals = field.indexOf('=')
        if (equals < 1) return null
        val key = field.substring(0, equals).trim().lowercase()
        val raw = field.substring(equals + 1).trim()
        val value = if (raw.startsWith('"')) {
            if (raw.length < 2 || !raw.endsWith('"')) return null
            raw.substring(1, raw.lastIndex).replace(quotedPair, "$1")
        } else raw
        if (key == "q") {
            if (!qualityValue.matches(value)) return null
            quality = value.toDouble()
        } else {
            parameters[key] = if (key == "charset") value.lowercase() else value
        }
    }
    return MediaRange(type, subtype, parameters, quality)
}

/** A comma or semicolon inside a quoted parameter belongs to its value. */
private fun String.splitOutsideQuotes(separator: Char): List<String> {
    if ('"' !in this) return split(separator)
    val fields = mutableListOf<String>()
    var start = 0
    var quoted = false
    var index = 0
    while (index < length) {
        when {
            quoted && this[index] == '\\' -> index++
            this[index] == '"' -> quoted = !quoted
            !quoted && this[index] == separator -> {
                fields += substring(start, index)
                start = index + 1
            }
        }
        index++
    }
    fields += substring(start)
    return fields
}

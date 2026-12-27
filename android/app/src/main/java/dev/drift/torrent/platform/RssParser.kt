package dev.drift.torrent.platform

import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.StringReader

data class ParsedRssEntry(
    val guid: String,
    val title: String,
    val link: String
)

/**
 * Lightweight RSS 2.0 & Atom parser with fail-closed, length-capped regex include/exclude matching.
 */
object RssParser {
    private const val MAX_REGEX_LEN = 200
    private const val MAX_MATCH_TITLE_LEN = 512

    private data class GroupState(
        var hasQuantifier: Boolean = false,
        var hasAlternation: Boolean = false
    )

    fun validateRegex(pattern: String): String? {
        val trimmed = pattern.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.length > MAX_REGEX_LEN) return "Exceeds $MAX_REGEX_LEN characters"
        if (Regex("""\\[1-9]""").containsMatchIn(trimmed)) {
            return "Backreferences not allowed"
        }
        if (trimmed.count { it == '|' } > 10) {
            return "Too many '|' alternations (max 10)"
        }
        val stack = ArrayDeque<GroupState>()
        var inCharClass = false
        var i = 0
        while (i < trimmed.length) {
            val c = trimmed[i]
            if (c == '\\') {
                i += 2
                continue
            }
            if (inCharClass) {
                if (c == ']') inCharClass = false
                i++
                continue
            }
            when (c) {
                '[' -> inCharClass = true
                '(' -> {
                    stack.addLast(GroupState())
                    if (i + 1 < trimmed.length && trimmed[i + 1] == '?') {
                        i += 2
                        if (i < trimmed.length && (trimmed[i] == ':' || trimmed[i] == '=' || trimmed[i] == '!')) {
                            i++
                            continue
                        }
                        if (i + 1 < trimmed.length && trimmed[i] == '<' && (trimmed[i + 1] == '=' || trimmed[i + 1] == '!')) {
                            i += 2
                            continue
                        }
                        continue
                    }
                }
                ')' -> {
                    val group = stack.removeLastOrNull()
                    if (group != null) {
                        val next = trimmed.getOrNull(i + 1)
                        val groupQuantified = next == '*' || next == '+' || next == '?' || next == '{'
                        if (groupQuantified && (group.hasQuantifier || group.hasAlternation)) {
                            return "Nested quantifiers or quantified alternation not allowed"
                        }
                        stack.lastOrNull()?.let { parent ->
                            parent.hasQuantifier = parent.hasQuantifier || group.hasQuantifier || groupQuantified
                            parent.hasAlternation = parent.hasAlternation || group.hasAlternation
                        }
                    }
                }
                '|' -> stack.lastOrNull()?.hasAlternation = true
                '*', '+', '?', '{' -> stack.lastOrNull()?.hasQuantifier = true
            }
            i++
        }
        return runCatching { Regex(trimmed, RegexOption.IGNORE_CASE) }.exceptionOrNull()?.message
    }

    internal fun readElementText(parser: XmlPullParser): String {
        val sb = StringBuilder()
        var depth = 1
        while (depth > 0) {
            when (parser.next()) {
                XmlPullParser.TEXT, XmlPullParser.CDSECT -> sb.append(parser.text.orEmpty())
                XmlPullParser.START_TAG -> depth++
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.DOCDECL -> throw IllegalArgumentException("XML DOCTYPE is not allowed")
                XmlPullParser.END_DOCUMENT -> break
            }
        }
        return sb.toString().trim()
    }

    class CompiledFilter(includeRegex: String, excludeRegex: String) {
        private val inc: Regex? = compileSafe(includeRegex)
        private val incInvalid: Boolean = includeRegex.isNotBlank() && inc == null
        private val exc: Regex? = compileSafe(excludeRegex)
        private val excInvalid: Boolean = excludeRegex.isNotBlank() && exc == null

        fun matches(title: String): Boolean {
            if (incInvalid || excInvalid) return false // fail closed on invalid regex
            val bounded = if (title.length > MAX_MATCH_TITLE_LEN) title.substring(0, MAX_MATCH_TITLE_LEN) else title
            val incOk = inc?.containsMatchIn(bounded) ?: true
            val excBlocked = exc?.containsMatchIn(bounded) ?: false
            return incOk && !excBlocked
        }

        private fun compileSafe(pattern: String): Regex? {
            val trimmed = pattern.trim()
            if (trimmed.isEmpty() || validateRegex(trimmed) != null) return null
            return runCatching { Regex(trimmed, RegexOption.IGNORE_CASE) }.getOrNull()
        }
    }

    fun parse(xml: String): List<ParsedRssEntry> {
        if (xml.contains("<!DOCTYPE", ignoreCase = true)) {
            throw IllegalArgumentException("XML DOCTYPE is not allowed")
        }
        val entries = mutableListOf<ParsedRssEntry>()
        val factory = XmlPullParserFactory.newInstance().apply {
            isNamespaceAware = false
        }
        val parser = factory.newPullParser()
        parser.setInput(StringReader(xml))

        var insideItem = false
        var title = ""
        var link = ""
        var guid = ""
        var enclosureUrl = ""

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.DOCDECL -> throw IllegalArgumentException("XML DOCTYPE is not allowed")
                XmlPullParser.START_TAG -> {
                    val tag = parser.name.lowercase()
                    if (tag == "item" || tag == "entry") {
                        insideItem = true
                        title = ""
                        link = ""
                        guid = ""
                        enclosureUrl = ""
                    } else if (insideItem) {
                        when (tag) {
                            "title" -> title = readElementText(parser)
                            "guid", "id" -> guid = readElementText(parser)
                            "enclosure" -> {
                                val u = parser.getAttributeValue(null, "url").orEmpty().trim()
                                if (u.isNotEmpty()) enclosureUrl = u
                            }
                            "link" -> {
                                val href = parser.getAttributeValue(null, "href").orEmpty().trim()
                                if (href.isNotEmpty()) {
                                    if (link.isEmpty() || href.startsWith("magnet:") || href.endsWith(".torrent")) {
                                        link = href
                                    }
                                } else {
                                    val txt = readElementText(parser)
                                    if (txt.isNotEmpty()) link = txt
                                }
                            }
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    val tag = parser.name.lowercase()
                    if ((tag == "item" || tag == "entry") && insideItem) {
                        val finalLink = when {
                            enclosureUrl.startsWith("magnet:") || enclosureUrl.endsWith(".torrent") -> enclosureUrl
                            link.isNotEmpty() -> link
                            else -> enclosureUrl
                        }
                        if (title.isNotEmpty() && finalLink.isNotEmpty()) {
                            entries.add(
                                ParsedRssEntry(
                                    guid = guid.ifEmpty { finalLink },
                                    title = title,
                                    link = finalLink
                                )
                            )
                        }
                        insideItem = false
                    }
                }
            }
            event = parser.next()
        }
        return entries
    }

    fun matchesFilter(title: String, includeRegex: String, excludeRegex: String): Boolean =
        CompiledFilter(includeRegex, excludeRegex).matches(title)
}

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
        val ffiRes = try {
            Result.success(uniffi.drift_core.validateRssRegex(trimmed))
        } catch (_: LinkageError) {
            null
        }
        if (ffiRes != null) {
            return ffiRes.getOrNull()
        }
        return validateRegexJvmFallback(trimmed)
    }

    internal fun validateRegexJvmFallback(trimmed: String): String? {
        if (trimmed.length > MAX_REGEX_LEN) return "Exceeds $MAX_REGEX_LEN characters"
        if (Regex("""\\[1-9]|\\k<""").containsMatchIn(trimmed)) {
            return "Backreferences not allowed"
        }
        if (Regex("""\(\?(=|!|<=|<!|>|\()""").containsMatchIn(trimmed)) {
            return "Lookarounds and atomic groups not allowed"
        }
        if (trimmed.count { it == '|' } > 10) {
            return "Too many '|' alternations (max 10)"
        }
        val stack = ArrayDeque<GroupState>()
        var inCharClass = false
        var prevUnboundedToken: String? = null
        var currentAtomToken = ""
        var currentAtomCanQuantify = false
        var branchUnboundedCount = 0
        var branchBoundedQuantCount = 0
        var i = 0
        while (i < trimmed.length) {
            val c = trimmed[i]
            if (c == '\\') {
                if (currentAtomCanQuantify) prevUnboundedToken = null
                currentAtomToken = if (i + 1 < trimmed.length) "\\${trimmed[i + 1]}" else "\\"
                currentAtomCanQuantify = true
                i += 2
                continue
            }
            if (inCharClass) {
                if (c == ']') {
                    inCharClass = false
                    currentAtomToken = "class"
                    currentAtomCanQuantify = true
                }
                i++
                continue
            }
            when (c) {
                '[' -> {
                    if (currentAtomCanQuantify) prevUnboundedToken = null
                    inCharClass = true
                    currentAtomToken = "class"
                    currentAtomCanQuantify = false
                }
                '(' -> {
                    if (currentAtomCanQuantify) prevUnboundedToken = null
                    stack.addLast(GroupState())
                    currentAtomToken = ""
                    currentAtomCanQuantify = false
                    if (i + 1 < trimmed.length && trimmed[i + 1] == '?') {
                        i += 2
                        if (i < trimmed.length && trimmed[i] == ':') {
                            i++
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
                        prevUnboundedToken = null
                        currentAtomToken = "group"
                        currentAtomCanQuantify = true
                    }
                }
                '|' -> {
                    stack.lastOrNull()?.hasAlternation = true
                    prevUnboundedToken = null
                    currentAtomToken = ""
                    currentAtomCanQuantify = false
                    if (stack.isEmpty()) {
                        branchUnboundedCount = 0
                        branchBoundedQuantCount = 0
                    }
                }
                '*', '+' -> {
                    if (prevUnboundedToken != null && prevUnboundedToken == currentAtomToken) {
                        return "Adjacent unbounded quantifiers not allowed"
                    }
                    branchUnboundedCount++
                    if (branchUnboundedCount > 3) {
                        return "Too many unbounded quantifiers in one branch (max 3)"
                    }
                    prevUnboundedToken = currentAtomToken.ifEmpty { null }
                    currentAtomCanQuantify = false
                    stack.lastOrNull()?.hasQuantifier = true
                }
                '?' -> {
                    branchBoundedQuantCount++
                    if (branchBoundedQuantCount > 6) {
                        return "Too many optional/bounded quantifiers in one branch (max 6)"
                    }
                    currentAtomCanQuantify = false
                    stack.lastOrNull()?.hasQuantifier = true
                }
                '{' -> {
                    val close = trimmed.indexOf('}', i + 1)
                    if (close > i) {
                        val body = trimmed.substring(i + 1, close)
                        val isUnbounded = body.contains(',') && (body.endsWith(',') || body.substringAfter(',').trim().isEmpty())
                        if (isUnbounded) {
                            if (prevUnboundedToken != null && prevUnboundedToken == currentAtomToken) {
                                return "Adjacent unbounded quantifiers not allowed"
                            }
                            branchUnboundedCount++
                            if (branchUnboundedCount > 3) {
                                return "Too many unbounded quantifiers in one branch (max 3)"
                            }
                            prevUnboundedToken = currentAtomToken.ifEmpty { null }
                        } else {
                            val maxRep = if (body.contains(',')) {
                                body.substringAfter(',').trim().toIntOrNull()
                            } else {
                                body.trim().toIntOrNull()
                            }
                            if (maxRep != null && maxRep > 20) {
                                return "Quantifier upper bound exceeds 20"
                            }
                            branchBoundedQuantCount++
                            if (branchBoundedQuantCount > 6) {
                                return "Too many optional/bounded quantifiers in one branch (max 6)"
                            }
                            prevUnboundedToken = null
                        }
                        currentAtomCanQuantify = false
                        stack.lastOrNull()?.hasQuantifier = true
                        i = close
                    }
                }
                else -> {
                    if (currentAtomCanQuantify) prevUnboundedToken = null
                    currentAtomToken = c.toString()
                    currentAtomCanQuantify = true
                }
            }
            i++
        }
        return runCatching { Regex(trimmed, RegexOption.IGNORE_CASE) }.exceptionOrNull()?.message
    }

    internal fun readElementText(parser: XmlPullParser): String {
        val sb = StringBuilder()
        var depth = 1
        while (depth > 0) {
            when (parser.nextToken()) {
                XmlPullParser.TEXT, XmlPullParser.CDSECT -> sb.append(parser.text.orEmpty())
                XmlPullParser.START_TAG -> depth++
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.DOCDECL -> throw IllegalArgumentException("XML DOCTYPE is not allowed")
                XmlPullParser.ENTITY_REF -> {
                    val name = parser.name
                    val resolved = parser.text
                    if (resolved == null) {
                        throw IllegalArgumentException("External or unresolved XML entity '&$name;' is not allowed")
                    }
                    sb.append(resolved)
                }
                XmlPullParser.END_DOCUMENT -> break
            }
        }
        return sb.toString().trim()
    }

    class CompiledFilter(private val includeRegex: String, private val excludeRegex: String) {
        val validationError: String? =
            validateRegex(includeRegex)?.let { "Invalid include regex: $it" }
                ?: validateRegex(excludeRegex)?.let { "Invalid exclude regex: $it" }

        private val useRustFfi: Boolean by lazy {
            try {
                uniffi.drift_core.validateRssRegex("")
                true
            } catch (_: LinkageError) {
                false
            }
        }

        private val inc: Regex? by lazy { if (useRustFfi) null else compileSafeJvm(includeRegex) }
        private val exc: Regex? by lazy { if (useRustFfi) null else compileSafeJvm(excludeRegex) }

        fun matches(title: String): Boolean {
            if (validationError != null) return false // fail closed on invalid regex
            val bounded = if (title.length > MAX_MATCH_TITLE_LEN) title.substring(0, MAX_MATCH_TITLE_LEN) else title
            if (useRustFfi) {
                return try {
                    uniffi.drift_core.matchesRssFilter(bounded, includeRegex.trim(), excludeRegex.trim())
                } catch (_: Throwable) {
                    false
                }
            }
            val incOk = inc?.containsMatchIn(bounded) ?: true
            val excBlocked = exc?.containsMatchIn(bounded) ?: false
            return incOk && !excBlocked
        }

        fun matchBatch(titles: List<String>): List<Boolean> {
            if (titles.isEmpty()) return emptyList()
            if (validationError != null) return List(titles.size) { false }
            val bounded = titles.map {
                if (it.length > MAX_MATCH_TITLE_LEN) it.substring(0, MAX_MATCH_TITLE_LEN) else it
            }
            if (useRustFfi) {
                return try {
                    uniffi.drift_core.filterRssTitles(bounded, includeRegex.trim(), excludeRegex.trim())
                } catch (_: Throwable) {
                    List(titles.size) { false }
                }
            }
            return bounded.map { t ->
                val incOk = inc?.containsMatchIn(t) ?: true
                val excBlocked = exc?.containsMatchIn(t) ?: false
                incOk && !excBlocked
            }
        }

        private fun compileSafeJvm(pattern: String): Regex? {
            val trimmed = pattern.trim()
            if (trimmed.isEmpty() || validateRegexJvmFallback(trimmed) != null) return null
            return runCatching { Regex(trimmed, RegexOption.IGNORE_CASE) }.getOrNull()
        }
    }

    fun parse(xml: String): List<ParsedRssEntry> {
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
                XmlPullParser.ENTITY_REF -> {
                    if (parser.text == null) {
                        throw IllegalArgumentException("XML entity reference is not allowed")
                    }
                }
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
            event = parser.nextToken()
        }
        return entries
    }

    fun matchesFilter(title: String, includeRegex: String, excludeRegex: String): Boolean =
        CompiledFilter(includeRegex, excludeRegex).matches(title)
}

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
 * Lightweight, zero-dependency RSS 2.0 & Atom feed parser with regex include/exclude matching.
 */
object RssParser {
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
                            "title" -> title = runCatching { parser.nextText().trim() }.getOrDefault("")
                            "guid", "id" -> guid = runCatching { parser.nextText().trim() }.getOrDefault("")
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
                                    val txt = runCatching { parser.nextText().trim() }.getOrDefault("")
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

    fun matchesFilter(title: String, includeRegex: String, excludeRegex: String): Boolean {
        val incOk = if (includeRegex.isBlank()) {
            true
        } else {
            runCatching { Regex(includeRegex, RegexOption.IGNORE_CASE).containsMatchIn(title) }
                .getOrDefault(false)
        }
        val excBlocked = if (excludeRegex.isBlank()) {
            false
        } else {
            runCatching { Regex(excludeRegex, RegexOption.IGNORE_CASE).containsMatchIn(title) }
                .getOrDefault(false)
        }
        return incOk && !excBlocked
    }
}

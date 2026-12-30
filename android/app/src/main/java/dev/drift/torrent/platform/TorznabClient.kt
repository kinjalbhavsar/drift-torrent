package dev.drift.torrent.platform

import dev.drift.torrent.data.db.SearchIndexerEntity
import dev.drift.torrent.data.prefs.KeystoreCrypto
import dev.drift.torrent.engine.EngineClient
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.StringReader
import java.net.URI
import java.net.URLEncoder

data class SearchResultItem(
    val title: String,
    val link: String,
    val sizeBytes: Long,
    val seeders: Int,
    val leechers: Int,
    val indexerName: String,
    val allowPrivateIps: Boolean = false
)

/**
 * Play-safe pluggable search client for user-configured Torznab / Prowlarr / Jackett / OpenSearch
 * endpoints. Zero hardcoded piracy sites; routes all HTTP through Rust `fetchUrlGated`.
 */
object TorznabClient {
    private fun normalizeTemplateUrl(url: String): String =
        url.trim().replace("{searchTerms}", "test")

    fun isPrivateHostUrl(url: String): Boolean {
        val host = runCatching { URI(normalizeTemplateUrl(url)).host }.getOrNull()
            ?.trim()
            ?.trimEnd('.')
            ?.removeSurrounding("[", "]")
            ?.lowercase()
            ?: return false
        if (host.isEmpty()) return false
        if (host == "localhost" || host.endsWith(".local") || host.endsWith(".lan") ||
            host.endsWith(".home") || host.endsWith(".internal")
        ) {
            return true
        }
        // Single-label hostnames (e.g., "prowlarr", "nas") indicate local LAN/Docker networks.
        if (!host.contains('.') && !host.contains(':')) return true

        val v4Parts = host.split('.')
        if (v4Parts.size == 4 && v4Parts.all { p -> p.toIntOrNull() in 0..255 }) {
            val a = v4Parts[0].toInt()
            val b = v4Parts[1].toInt()
            return a == 0 ||
                a == 10 ||
                a == 127 ||
                (a == 100 && b in 64..127) ||
                (a == 169 && b == 254) ||
                (a == 172 && b in 16..31) ||
                (a == 192 && b == 168)
        }

        if (host.contains(':')) {
            if (host == "::1" || host == "::" || host.startsWith("fc") || host.startsWith("fd") ||
                host.startsWith("fe8") || host.startsWith("fe9") || host.startsWith("fea") || host.startsWith("feb")
            ) {
                return true
            }
            if (host.startsWith("::ffff:")) {
                val mapped = host.removePrefix("::ffff:")
                return isPrivateHostUrl("http://$mapped")
            }
        }
        return false
    }

    fun isSameOrigin(baseUrl: String, targetUrl: String): Boolean {
        val a = runCatching { URI(normalizeTemplateUrl(baseUrl)) }.getOrNull() ?: return false
        val b = runCatching { URI(normalizeTemplateUrl(targetUrl)) }.getOrNull() ?: return false
        if (a.port == 0 || b.port == 0) return false
        val sa = a.scheme?.lowercase() ?: return false
        val sb = b.scheme?.lowercase() ?: return false
        if (sa != sb || (sa != "http" && sa != "https")) return false
        val ha = a.host?.trimEnd('.')?.removeSurrounding("[", "]")?.lowercase() ?: return false
        val hb = b.host?.trimEnd('.')?.removeSurrounding("[", "]")?.lowercase() ?: return false
        if (ha != hb) return false
        val pa = if (a.port > 0) a.port else if (sa == "https") 443 else 80
        val pb = if (b.port > 0) b.port else if (sb == "https") 443 else 80
        return pa == pb
    }

    fun buildQueryUrl(
        indexer: SearchIndexerEntity,
        query: String,
        onReencrypted: ((oldEnc: String, newEnc: String) -> Unit)? = null
    ): String {
        val base = indexer.baseUrl.trimEnd('/')
        val encodedQ = URLEncoder.encode(query.trim(), "UTF-8")
        return if (indexer.kind.equals("OPENSEARCH", ignoreCase = true)) {
            if (base.contains("{searchTerms}")) {
                base.replace("{searchTerms}", encodedQ)
            } else {
                val sep = if (base.contains('?')) "&" else "?"
                "$base${sep}q=$encodedQ"
            }
        } else {
            val key = if (indexer.apiKeyEnc.isNotBlank()) {
                val outcome = KeystoreCrypto.decryptWithLegacyFlag(indexer.apiKeyEnc, aad = "indexer_api_key").getOrThrow()
                if (outcome.usedLegacyFallback && outcome.plaintext.isNotEmpty() && onReencrypted != null) {
                    runCatching {
                        val upgraded = KeystoreCrypto.encryptResult(outcome.plaintext, aad = "indexer_api_key").getOrThrow()
                        onReencrypted(indexer.apiKeyEnc, upgraded)
                    }
                }
                outcome.plaintext
            } else {
                ""
            }
            val sep = if (base.contains('?')) "&" else "?"
            val keyParam = if (key.isNotBlank()) "&apikey=${URLEncoder.encode(key, "UTF-8")}" else ""
            "$base${sep}t=search&q=$encodedQ$keyParam"
        }
    }

    fun search(
        engine: EngineClient,
        indexer: SearchIndexerEntity,
        query: String,
        onReencrypted: ((oldEnc: String, newEnc: String) -> Unit)? = null
    ): List<SearchResultItem> {
        if (query.isBlank()) return emptyList()
        val url = buildQueryUrl(indexer, query, onReencrypted = onReencrypted)
        val allowPrivate = isPrivateHostUrl(indexer.baseUrl)
        val raw = engine.fetchUrlGated(
            url = url,
            maxBytes = 4L * 1024L * 1024L,
            blockPrivateIps = !allowPrivate
        )
        return parseTorznabXml(
            xml = String(raw, Charsets.UTF_8),
            indexerName = indexer.name,
            allowPrivateIps = allowPrivate,
            indexerBaseUrl = indexer.baseUrl
        )
    }

    fun parseTorznabXml(
        xml: String,
        indexerName: String,
        allowPrivateIps: Boolean = false,
        indexerBaseUrl: String = ""
    ): List<SearchResultItem> {
        val results = mutableListOf<SearchResultItem>()
        val factory = XmlPullParserFactory.newInstance().apply { isNamespaceAware = false }
        val parser = factory.newPullParser()
        parser.setInput(StringReader(xml))

        var insideItem = false
        var title = ""
        var link = ""
        var enclosure = ""
        var size = 0L
        var seeders = 0
        var leechers = 0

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
                        enclosure = ""
                        size = 0L
                        seeders = 0
                        leechers = 0
                    } else if (insideItem) {
                        when {
                            tag == "title" -> title = RssParser.readElementText(parser)
                            tag == "size" -> size = RssParser.readElementText(parser).toLongOrNull() ?: 0L
                            tag == "enclosure" -> {
                                enclosure = parser.getAttributeValue(null, "url").orEmpty().trim()
                                val len = parser.getAttributeValue(null, "length")?.toLongOrNull() ?: 0L
                                if (len > 0 && size == 0L) size = len
                            }
                            tag == "link" -> {
                                val href = parser.getAttributeValue(null, "href").orEmpty().trim()
                                link = if (href.isNotEmpty()) href else RssParser.readElementText(parser).ifEmpty { link }
                            }
                            tag.endsWith(":attr") || tag == "torznab:attr" -> {
                                val name = parser.getAttributeValue(null, "name").orEmpty().lowercase()
                                val value = parser.getAttributeValue(null, "value").orEmpty()
                                when (name) {
                                    "seeders" -> seeders = value.toIntOrNull() ?: seeders
                                    "peers" -> leechers = value.toIntOrNull() ?: leechers
                                    "size" -> size = value.toLongOrNull() ?: size
                                    "magneturl" -> if (value.startsWith("magnet:")) enclosure = value
                                }
                            }
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    val tag = parser.name.lowercase()
                    if ((tag == "item" || tag == "entry") && insideItem) {
                        val finalLink = enclosure.ifEmpty { link }
                        if (title.isNotEmpty() && finalLink.isNotEmpty()) {
                            val allowPrivateForItem = allowPrivateIps &&
                                indexerBaseUrl.isNotBlank() &&
                                isSameOrigin(indexerBaseUrl, finalLink)
                            results.add(
                                SearchResultItem(
                                    title = title,
                                    link = finalLink,
                                    sizeBytes = size,
                                    seeders = seeders,
                                    leechers = (leechers - seeders).coerceAtLeast(0),
                                    indexerName = indexerName,
                                    allowPrivateIps = allowPrivateForItem
                                )
                            )
                        }
                        insideItem = false
                    }
                }
            }
            event = parser.nextToken()
        }
        return results
    }
}

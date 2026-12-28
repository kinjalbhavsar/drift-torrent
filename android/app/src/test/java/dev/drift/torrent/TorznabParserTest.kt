package dev.drift.torrent

import dev.drift.torrent.data.db.SearchIndexerEntity
import dev.drift.torrent.platform.TorznabClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class TorznabParserTest {
    @Test
    fun parsesTorznabXmlAttributesAndEnclosures() {
        val xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <rss version="2.0" xmlns:torznab="http://torznab.com/schemas/2015/feed">
              <channel>
                <item>
                  <title>Debian 13 Live ISO</title>
                  <enclosure url="magnet:?xt=urn:btih:abcdef0123456789abcdef0123456789abcdef01" type="application/x-bittorrent" length="3000000000" />
                  <torznab:attr name="seeders" value="42" />
                  <torznab:attr name="peers" value="50" />
                  <torznab:attr name="size" value="3145728000" />
                </item>
              </channel>
            </rss>
        """.trimIndent()

        val items = TorznabClient.parseTorznabXml(xml, "MyProwlarr")
        assertEquals(1, items.size)
        assertEquals("Debian 13 Live ISO", items[0].title)
        assertEquals(42, items[0].seeders)
        assertEquals("MyProwlarr", items[0].indexerName)
        assertTrue(items[0].link.startsWith("magnet:"))
    }

    @Test
    fun buildsOpenSearchAndTorznabUrlsSafely() {
        val openSearch = SearchIndexerEntity(
            name = "Custom",
            baseUrl = "https://index.example.org/search?q={searchTerms}&fmt=rss",
            kind = "OPENSEARCH"
        )
        val built = TorznabClient.buildQueryUrl(openSearch, "ubuntu lts")
        assertEquals("https://index.example.org/search?q=ubuntu+lts&fmt=rss", built)

        val torznab = SearchIndexerEntity(
            name = "Prowlarr",
            baseUrl = "http://nas.local:9696/1/api",
            kind = "TORZNAB",
            apiKeyEnc = ""
        )
        assertEquals("http://nas.local:9696/1/api?t=search&q=linux+iso", TorznabClient.buildQueryUrl(torznab, "linux iso"))
    }

    @Test
    fun classifiesPrivateAndPublicIndexerUrls() {
        assertTrue(TorznabClient.isPrivateHostUrl("http://127.0.0.1:9696/1/api"))
        assertTrue(TorznabClient.isPrivateHostUrl("http://192.168.1.10:9696/1/api"))
        assertTrue(TorznabClient.isPrivateHostUrl("http://10.0.0.5:9117/api"))
        assertTrue(TorznabClient.isPrivateHostUrl("http://nas.local:9696/api"))
        assertTrue(TorznabClient.isPrivateHostUrl("http://prowlarr:9696/api"))
        assertTrue(TorznabClient.isPrivateHostUrl("http://[::1]:9696/api"))
        assertTrue(TorznabClient.isPrivateHostUrl("http://[fd00::1]:9696/api"))
        org.junit.Assert.assertFalse(TorznabClient.isPrivateHostUrl("https://index.example.org/torznab"))
        org.junit.Assert.assertFalse(TorznabClient.isPrivateHostUrl("https://1.1.1.1/api"))
    }

    @Test
    fun enforcesSameOriginAllowPrivateIpsAndOpenSearchSeparator() {
        val openSearchWithQuery = SearchIndexerEntity(
            name = "OS",
            baseUrl = "https://index.example.org/search?fmt=rss",
            kind = "OPENSEARCH"
        )
        assertEquals(
            "https://index.example.org/search?fmt=rss&q=debian",
            TorznabClient.buildQueryUrl(openSearchWithQuery, "debian")
        )

        val xml = """
            <rss><channel>
              <item>
                <title>SameOrigin</title>
                <enclosure url="http://192.168.1.10:9696/dl/1.torrent" />
              </item>
              <item>
                <title>CrossOriginSsrf</title>
                <enclosure url="http://127.0.0.1:8080/api/status" />
              </item>
            </channel></rss>
        """.trimIndent()
        val parsed = TorznabClient.parseTorznabXml(
            xml = xml,
            indexerName = "LAN",
            allowPrivateIps = true,
            indexerBaseUrl = "http://192.168.1.10:9696/1/api"
        )
        assertEquals(2, parsed.size)
        assertTrue(parsed[0].allowPrivateIps)
        org.junit.Assert.assertFalse(parsed[1].allowPrivateIps)
    }

    @Test
    fun handlesSearchTermsLanTemplatesAndRejectsPortZero() {
        val template = "http://192.168.1.10:9696/search?q={searchTerms}"
        assertTrue(TorznabClient.isPrivateHostUrl(template))

        val xml = """
            <rss><channel>
              <item>
                <title>SameOriginTemplate</title>
                <enclosure url="http://192.168.1.10:9696/dl/2.torrent" />
              </item>
              <item>
                <title>PortZeroRejected</title>
                <enclosure url="http://192.168.1.10:0/dl.torrent" />
              </item>
            </channel></rss>
        """.trimIndent()
        val parsed = TorznabClient.parseTorznabXml(
            xml = xml,
            indexerName = "LAN",
            allowPrivateIps = true,
            indexerBaseUrl = template
        )
        assertEquals(2, parsed.size)
        assertTrue(parsed[0].allowPrivateIps)
        org.junit.Assert.assertFalse(parsed[1].allowPrivateIps)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsDoctypeXmlInTorznabResponse() {
        TorznabClient.parseTorznabXml(
            """<!DOCTYPE rss [<!ENTITY xxe "bad">]><rss><channel><item><title>&xxe;</title><enclosure url="magnet:?xt=urn:btih:1234"/></item></channel></rss>""",
            "LAN"
        )
    }
}

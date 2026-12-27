package dev.drift.torrent

import dev.drift.torrent.platform.RssParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class RssParserTest {
    @Test
    fun parsesRss2AndPrefersMagnetEnclosure() {
        val xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <rss version="2.0"><channel><title>Linux ISOs</title>
              <item>
                <title>Ubuntu 26.04 LTS x86_64</title>
                <guid>ubuntu-26-04</guid>
                <link>https://example.org/ubuntu</link>
                <enclosure url="magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567" type="application/x-bittorrent" />
              </item>
            </channel></rss>
        """.trimIndent()

        val items = RssParser.parse(xml)
        assertEquals(1, items.size)
        assertEquals("ubuntu-26-04", items[0].guid)
        assertTrue(items[0].link.startsWith("magnet:"))
    }

    @Test
    fun parsesAtomFeed() {
        val xml = """
            <feed xmlns="http://www.w3.org/2005/Atom">
              <entry>
                <id>debian-13</id>
                <title>Debian 13 amd64 netinst</title>
                <link href="https://example.org/debian.torrent" />
              </entry>
            </feed>
        """.trimIndent()

        val items = RssParser.parse(xml)
        assertEquals(1, items.size)
        assertEquals("https://example.org/debian.torrent", items[0].link)
    }

    @Test
    fun regexIncludeAndExcludeFilteringWorks() {
        assertTrue(RssParser.matchesFilter("Ubuntu 26.04 LTS amd64", "ubuntu.*amd64", "beta|rc"))
        assertFalse(RssParser.matchesFilter("Ubuntu 26.04 Beta amd64", "ubuntu.*amd64", "beta|rc"))
        assertFalse(RssParser.matchesFilter("Fedora 44 arm64", "ubuntu", ""))
        assertTrue(RssParser.matchesFilter("Anything Goes", "", ""))
    }
}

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

    @Test
    fun compiledFilterFailsClosedOnInvalidOrReDosRegex() {
        val badInclude = RssParser.CompiledFilter("[unclosed", "")
        assertFalse(badInclude.matches("Ubuntu 26.04"))

        val badExclude = RssParser.CompiledFilter("", "[unclosed")
        assertFalse(badExclude.matches("Ubuntu 26.04"))

        val redos = RssParser.CompiledFilter("(a+)+$", "")
        assertFalse(redos.matches("aaaaaaaaaaaaaaaaaaaa!"))

        assertTrue(RssParser.validateRegex("((a+))+") != null)
        assertTrue(RssParser.validateRegex("""(\w+\s?a)+""") != null)
        assertTrue(RssParser.validateRegex("((a|aa))+") != null)
        assertTrue(RssParser.validateRegex("a*a*a*a*b") != null)
        assertTrue(RssParser.validateRegex(".*.*") != null)
        assertTrue(RssParser.validateRegex("""(?<n>a)\k<n>""") != null)
        assertTrue(RssParser.validateRegex("""(?=a)a""") != null)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsDoctypeXml() {
        RssParser.parse("""<!DOCTYPE rss [<!ENTITY xxe "bad">]><rss><channel><item><title>&xxe;</title><link>magnet:?xt=urn:btih:1234</link></item></channel></rss>""")
    }

    @Test
    fun ignoresDoctypeInsideCdata() {
        val xml = """<rss><channel><item><title><![CDATA[Notes about <!DOCTYPE html>]]></title><link>https://example.org/u.torrent</link></item></channel></rss>"""
        val items = RssParser.parse(xml)
        assertEquals(1, items.size)
        assertTrue(items[0].title.contains("<!DOCTYPE html>"))
    }

    @Test
    fun parsesNestedElementTextInsideTitle() {
        val xml = """<rss><channel><item><title>Ubuntu <b>26.04</b> LTS</title><link>https://example.org/u.torrent</link></item></channel></rss>"""
        val items = RssParser.parse(xml)
        assertEquals(1, items.size)
        assertEquals("Ubuntu 26.04 LTS", items[0].title)
    }

    @Test
    fun acceptsCommonTvAndQuantifiedGroupPatterns() {
        assertEquals(null, RssParser.validateRegex("""S\d+E\d+.*1080p"""))
        assertEquals(null, RssParser.validateRegex("(ab)+"))
        assertEquals(null, RssParser.validateRegex("(ab){2,}"))

        val tv = RssParser.CompiledFilter("""S\d+E\d+.*1080p""", "720p")
        assertEquals(null, tv.validationError)
        assertTrue(tv.matches("Show.S02E05.1080p.WEB"))
        assertFalse(tv.matches("Show.S02E05.720p.WEB"))
        assertFalse(tv.matches("Show.Episode5.1080p.WEB"))

        val grp = RssParser.CompiledFilter("(ab)+", "")
        assertEquals(null, grp.validationError)
        assertTrue(grp.matches("zzababzz"))
        assertFalse(grp.matches("zzcdzz"))

        val grpRange = RssParser.CompiledFilter("(ab){2,}", "")
        assertEquals(null, grpRange.validationError)
        assertTrue(grpRange.matches("abab"))
        assertFalse(grpRange.matches("ab"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsUnresolvedEntityRef() {
        RssParser.parse("""<rss><channel><item><title>Bad &custom;</title><link>https://example.org/u.torrent</link></item></channel></rss>""")
    }

    @Test
    fun acceptsStandardXmlEntities() {
        val xml = """<rss><channel><item><title>A &amp; B &lt;1080p&gt;</title><link>https://example.org/u.torrent</link></item></channel></rss>"""
        val items = RssParser.parse(xml)
        assertEquals(1, items.size)
        assertEquals("A & B <1080p>", items[0].title)
    }

    @Test
    fun matchBatchAndJvmFallbackRejectBacktrackingQuantifiers() {
        val filter = RssParser.CompiledFilter("""S\d+E\d+.*1080p""", "CAM")
        val matches = filter.matchBatch(
            listOf(
                "Show.S01E02.1080p.WEB",
                "Show.S01E02.1080p.CAM",
                "Show.S01E02.720p.WEB"
            )
        )
        assertEquals(listOf(true, false, false), matches)

        // JVM fallback explicitly rejects large bounded quantifiers and >6 optional/bounded quantifiers per branch.
        assertTrue(RssParser.validateRegexJvmFallback("a{0,500}") != null)
        assertTrue(RssParser.validateRegexJvmFallback("a?b?c?d?e?f?g?") != null)
        assertEquals(null, RssParser.validateRegexJvmFallback("a{1,4}b?c?"))
    }
}

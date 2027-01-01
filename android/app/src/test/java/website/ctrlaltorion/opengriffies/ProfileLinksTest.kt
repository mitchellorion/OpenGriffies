package website.ctrlaltorion.opengriffies

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileLinksTest {
    private val sid = "0123456789abcdef01234567"

    @Test fun sniffiesLinks() {
        assertEquals(ProfileRef(Source.sniffies, sid), ProfileLinks.fromLink("sniffies.com/profile/$sid"))
        assertEquals(ProfileRef(Source.sniffies, sid), ProfileLinks.fromLink("https://sniffies.com/profile/$sid"))
        assertEquals(ProfileRef(Source.sniffies, sid), ProfileLinks.fromLink("https://www.sniffies.com/profile/$sid?x=1"))
        assertEquals(ProfileRef(Source.sniffies, sid), ProfileLinks.fromLink("https://sniffies.com/profiles/$sid/"))
        assertNull(ProfileLinks.fromLink("https://sniffies.com/map"))
        assertNull(ProfileLinks.fromLink("https://example.com/profile/$sid"))
    }

    @Test fun grindrLinks() {
        assertEquals(ProfileRef(Source.grindr, "g:123456789"), ProfileLinks.fromLink("https://www.grindr.com/profile/123456789"))
        assertEquals(ProfileRef(Source.grindr, "g:123456789"), ProfileLinks.fromLink("grindr://profile/123456789"))
        assertNull(ProfileLinks.fromLink("https://www.grindr.com/download"))
    }

    @Test fun search() {
        assertEquals(ProfileRef(Source.sniffies, sid), ProfileLinks.fromSearch(sid))
        assertEquals(ProfileRef(Source.sniffies, sid), ProfileLinks.fromSearch("profile/$sid"))
        assertEquals(ProfileRef(Source.grindr, "g:987654"), ProfileLinks.fromSearch("g:987654"))
        assertNull(ProfileLinks.fromSearch("Alex"))
        assertNull(ProfileLinks.fromSearch("12345"))
    }

    @Test fun linksInMessages() {
        val text = "mira sniffies.com/profile/$sid. y https://example.com/a, ok"
        val links = ProfileLinks.linksIn(text)
        assertEquals(2, links.size)
        assertEquals("sniffies.com/profile/$sid", links[0].url)
        assertEquals(ProfileRef(Source.sniffies, sid), links[0].profile)
        assertEquals("https://example.com/a", links[1].url)
        assertNull(links[1].profile)
        assertEquals(text.indexOf("sniffies"), links[0].start)
    }

    @Test fun browserOnlyWeb() {
        assertEquals("https://example.com/a", ProfileLinks.browserUrl("https://example.com/a"))
        assertEquals("https://www.example.com", ProfileLinks.browserUrl("www.example.com"))
        assertNull(ProfileLinks.browserUrl("javascript:alert(1)"))
        assertNull(ProfileLinks.browserUrl("intent://x"))
    }

    @Test fun anonGateNeedsTwoReadyChecks() {
        val gate = AnonSetupGate.Tracker()
        assertFalse(gate.offer("\"ready\""))
        assertFalse(gate.offer("\"wait\""))
        assertFalse(gate.offer("\"ready\""))
        assertTrue(gate.offer("\"ready\""))
        assertFalse(gate.offer(null))
    }

    @Test fun sorting() {
        fun card(id: String, name: String, d: Double?, online: Boolean) =
            Card(id = id, source = Source.sniffies, name = name, distanceMiles = d, online = online)
        val a = card("a", "Zoe", 5.0, false)
        val b = card("b", "amy", 1.0, true)
        val c = card("c", "", 3.0, false)
        val list = listOf(a, b, c)
        assertEquals(listOf(b, c, a), ProfileSorting.sortCards(list, ProfileSort.Distance) { null })
        assertEquals(b, ProfileSorting.sortCards(list, ProfileSort.Online) { null }.first())
        assertEquals(listOf(b, a, c), ProfileSorting.sortCards(list, ProfileSort.Name) { null })
        val chats = mapOf("a" to 10L, "c" to 20L)
        assertEquals(listOf(c, a, b), ProfileSorting.sortCards(list, ProfileSort.RecentChat) { chats[it.id] })
        assertTrue(ProfileSorting.matchesCard(b, "AM"))
        assertFalse(ProfileSorting.matchesCard(b, "zoe"))
        assertEquals(ProfileSort.Saved, ProfileSort.parse("nonsense", ProfileSort.Saved))
    }
}

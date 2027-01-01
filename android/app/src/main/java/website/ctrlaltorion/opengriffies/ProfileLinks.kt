package website.ctrlaltorion.opengriffies

/**
 * Profile links and ids for Sniffies and Grindr.
 *
 * Sniffies links look like `sniffies.com/profile/<userId>` (the id is also kept as the raw id).
 * Grindr ids are stored with a `g:` prefix inside the app; a pasted Grindr link or a bare
 * number is turned into that form.
 */
data class ProfileRef(val source: Source, val userId: String)

data class TextLink(val start: Int, val end: Int, val url: String, val profile: ProfileRef?)

object ProfileLinks {
    private val urlPattern = Regex(
        "(?i)\\b(?:https?://|grindr://)[^\\s<>\"']+|(?:www\\.)?(?:[a-z0-9-]+\\.)*(?:sniffies|grindr)\\.com/[^\\s<>\"']+",
    )

    fun sniffiesLink(userId: String): String = ProfileLink.string(userId)

    /** The reference shown for a saved profile. */
    fun display(source: Source, userId: String): String = when (source) {
        Source.sniffies -> sniffiesLink(userId)
        Source.grindr -> "Grindr profile " + userId.removePrefix("g:")
    }

    private fun sniffiesId(value: String): String? {
        val id = value.trim()
        if (id.length !in 6..64 || !id.all { it.isLetterOrDigit() }) return null
        return id
    }

    private fun grindrId(value: String): String? {
        val id = value.trim().removePrefix("g:")
        if (id.length !in 3..20 || !id.all { it in '0'..'9' }) return null
        return "g:$id"
    }

    private fun hostOf(url: String): String {
        val noScheme = url.substringAfter("://", url)
        return noScheme.substringBefore('/').substringBefore('?').substringBefore('#').lowercase()
    }

    private fun pathOf(url: String): String {
        val noScheme = url.substringAfter("://", url)
        val slash = noScheme.indexOf('/')
        if (slash < 0) return ""
        return noScheme.substring(slash).substringBefore('?').substringBefore('#')
    }

    private fun isHost(host: String, domain: String) = host == domain || host.endsWith(".$domain")

    /** A profile named by one link. Null for links that are not profile links. */
    fun fromLink(raw: String): ProfileRef? {
        val url = raw.trim().trimEnd('.', ',', ';', ':', '!', '?', ')', ']', '}')
        if (url.isEmpty()) return null
        val scheme = if (url.contains("://")) url.substringBefore("://").lowercase() else ""
        if (scheme.isNotEmpty() && scheme != "http" && scheme != "https" && scheme != "grindr") return null
        val host = hostOf(url)
        val segments = pathOf(url).split('/').filter { it.isNotEmpty() }
        if (scheme == "grindr" || isHost(host, "grindr.com")) {
            // grindr://profile/123, https://www.grindr.com/profile/123
            val idx = segments.indexOfFirst { it.equals("profile", true) }
            val id = when {
                idx >= 0 -> segments.getOrNull(idx + 1)
                scheme == "grindr" && host == "profile" -> segments.firstOrNull()
                else -> null
            }
            val gid = id?.let { grindrId(it) } ?: return null
            return ProfileRef(Source.grindr, gid)
        }
        if (isHost(host, "sniffies.com")) {
            val idx = segments.indexOfFirst { it.equals("profile", true) || it.equals("profiles", true) }
            if (idx < 0) return null
            val id = segments.getOrNull(idx + 1)?.let { sniffiesId(it) } ?: return null
            return ProfileRef(Source.sniffies, id)
        }
        return null
    }

    /**
     * What the user typed or pasted in a search box: a profile link, `g:<id>`, a bare Sniffies id
     * (24 hex characters, as Sniffies uses) or null when it is ordinary search text.
     */
    fun fromSearch(text: String): ProfileRef? {
        val raw = text.trim()
        if (raw.isEmpty()) return null
        fromLink(raw)?.let { return it }
        if (raw.startsWith("g:", ignoreCase = true)) return grindrId(raw)?.let { ProfileRef(Source.grindr, it) }
        if (raw.length == 24 && raw.all { it in '0'..'9' || it.lowercaseChar() in 'a'..'f' }) {
            return ProfileRef(Source.sniffies, raw)
        }
        // A bare link copied without the host, e.g. "profile/<id>".
        if (raw.lowercase().startsWith("profile/") || raw.lowercase().startsWith("sniffies.com/profile/")) {
            return ProfileLink.userId(raw)?.let { ProfileRef(Source.sniffies, it) }
        }
        return null
    }

    /** Links inside a chat message, with their character ranges. */
    fun linksIn(text: String): List<TextLink> {
        val out = ArrayList<TextLink>()
        for (m in urlPattern.findAll(text)) {
            var end = m.range.last + 1
            while (end > m.range.first && text[end - 1] in ".,;:!?)]}'\"") end--
            if (end <= m.range.first) continue
            val url = text.substring(m.range.first, end)
            out.add(TextLink(m.range.first, end, url, fromLink(url)))
        }
        return out
    }

    /** The address to hand to the browser for a link that is not a profile. Only web links. */
    fun browserUrl(url: String): String? {
        val lower = url.lowercase()
        if (lower.startsWith("http://") || lower.startsWith("https://")) return url
        if (lower.startsWith("www.") || lower.startsWith("sniffies.com") || lower.startsWith("grindr.com")) return "https://$url"
        return null
    }
}

/** How a profile list is ordered. */
enum class ProfileSort(val label: String) {
    Distance("Distance"),
    Online("Online first"),
    Name("Name"),
    Saved("Recently saved"),
    RecentChat("Recent chat"),
    Default("Default order");

    companion object {
        fun parse(value: String?, fallback: ProfileSort): ProfileSort =
            entries.firstOrNull { it.name == value } ?: fallback
    }
}

object ProfileSorting {
    private fun nameKey(name: String) = name.trim().lowercase().ifEmpty { "\uffff" }

    fun sortCards(
        cards: List<Card>,
        sort: ProfileSort,
        chatAt: (Card) -> Long?,
    ): List<Card> = when (sort) {
        ProfileSort.Distance -> cards.sortedBy { it.distanceMiles ?: Double.POSITIVE_INFINITY }
        ProfileSort.Online -> cards.sortedByDescending { it.online }
        ProfileSort.Name -> cards.sortedBy { nameKey(it.name) }
        ProfileSort.RecentChat -> cards.sortedByDescending { chatAt(it) ?: Long.MIN_VALUE }
        else -> cards
    }

    fun sortHarem(
        items: List<HaremProfile>,
        sort: ProfileSort,
        chatAt: (HaremProfile) -> Long?,
    ): List<HaremProfile> = when (sort) {
        ProfileSort.Distance -> items.sortedBy { it.distanceMiles ?: Double.POSITIVE_INFINITY }
        ProfileSort.Online -> items.sortedByDescending { it.online }
        ProfileSort.Name -> items.sortedBy { nameKey(it.name) }
        ProfileSort.RecentChat -> items.sortedByDescending { chatAt(it) ?: Long.MIN_VALUE }
        else -> items.sortedByDescending { it.savedAt }
    }

    fun matchesCard(card: Card, query: String): Boolean {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return true
        return card.name.lowercase().contains(q) || card.blurb.lowercase().contains(q) ||
            card.id.lowercase().removePrefix("g:").contains(q) || card.age?.toString() == q
    }

    fun matchesHarem(item: HaremProfile, query: String): Boolean {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return true
        return item.name.lowercase().contains(q) || item.blurb.lowercase().contains(q) ||
            item.userId.lowercase().removePrefix("g:").contains(q)
    }

    fun matchesConversation(convo: Conversation, query: String): Boolean {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return true
        return convo.name.lowercase().contains(q) || convo.preview.lowercase().contains(q)
    }
}

/**
 * When the in-app browser may hand over a new anonymous Sniffies session.
 * The burner cookie exists before the age check and the shape captcha, so the page must
 * positively show the loaded map, with no challenge on screen, on two checks in a row.
 */
object AnonSetupGate {
    /**
     * Returns "ready" only when the Sniffies map is showing and no captcha, age check or
     * Cloudflare challenge is visible. Anything else is "wait".
     */
    const val probeJs: String =
        "(function(){try{" +
            "var p=(location.pathname||'').toLowerCase();" +
            "if(!(p==='/map'||p.indexOf('/map/')===0))return 'wait';" +
            "if(document.readyState!=='complete')return 'wait';" +
            "var bad=['i-am-not-a-robot','captcha-shape','captcha-interactive','captcha-onboarding','cf-turnstile'," +
            "'challenges.cloudflare.com','cf-chl','challenge-platform','hcaptcha','recaptcha'];" +
            "var html=((document.documentElement&&document.documentElement.innerHTML)||'').toLowerCase();" +
            "for(var i=0;i<bad.length;i++){if(p.indexOf(bad[i])>=0||html.indexOf(bad[i])>=0)return 'wait';}" +
            "var t=((document.body&&document.body.innerText)||'').toLowerCase();" +
            "var words=['verify you','when were you born','use anonymously','drag and drop','age check','not a robot'," +
            "'checking your browser','just a moment'];" +
            "for(var j=0;j<words.length;j++){if(t.indexOf(words[j])>=0)return 'wait';}" +
            "var frames=document.querySelectorAll('iframe');" +
            "for(var k=0;k<frames.length;k++){var s=((frames[k].getAttribute('src')||'')+' '+(frames[k].getAttribute('title')||'')).toLowerCase();" +
            "if(s.indexOf('captcha')>=0||s.indexOf('challenge')>=0||s.indexOf('turnstile')>=0)return 'wait';}" +
            "return 'ready';}catch(e){return 'wait';}})()"

    const val requiredReadyChecks = 2

    /** Tracks consecutive ready answers. */
    class Tracker {
        var readyStreak = 0
            private set

        fun offer(answer: String?): Boolean {
            readyStreak = if (answer == "ready" || answer == "\"ready\"") readyStreak + 1 else 0
            return readyStreak >= requiredReadyChecks
        }
    }
}

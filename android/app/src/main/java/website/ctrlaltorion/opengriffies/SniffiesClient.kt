package website.ctrlaltorion.opengriffies

import org.json.JSONArray
import org.json.JSONObject
import kotlin.random.Random

class SniffiesSession(
    var jar: MutableMap<String, String>,
    var apiHost: String,
    var email: String,
    /** Account location as Sniffies stores it: [lng, lat]. */
    var ownLoc: List<Double>? = null,
    var country: String = "US",
    var units: String = "imperial",
    var accountType: String? = null,
    /** Your saved chat photos (the Photo drawer), by short file name. */
    var chatPhotos: List<String> = emptyList(),
) {
    val userId: String get() = jar["id"] ?: ""
    val signedIn: Boolean get() = jar["access_token"] != null && IDs.isSniffies(jar["id"])

    /** Account location as (lat, lng). */
    val homeCoords: LatLng?
        get() {
            val loc = ownLoc ?: return null
            if (loc.size < 2) return null
            val lng = loc[0]
            val lat = loc[1]
            if (lat !in -90.0..90.0 || lng !in -180.0..180.0) return null
            return LatLng(lat, lng)
        }

    fun toJson(): JSONObject {
        val jarObj = JSONObject()
        for ((k, v) in jar) jarObj.put(k, v)
        val o = JSONObject()
            .put("jar", jarObj)
            .put("apiHost", apiHost)
            .put("email", email)
            .put("country", country)
            .put("units", units)
            .put("accountType", accountType ?: JSONObject.NULL)
            .put("ownLoc", ownLoc?.let { JSONArray(it) } ?: JSONObject.NULL)
            .put("chatPhotos", JSONArray(chatPhotos))
        return o
    }

    companion object {
        fun fromJson(text: String): SniffiesSession? = try {
            val o = JSONObject(text)
            val jar = LinkedHashMap<String, String>()
            val jo = o.optJSONObject("jar") ?: JSONObject()
            for (k in jo.keys()) jo.optString(k).let { jar[k] = it }
            val loc = o.optJSONArray("ownLoc")?.let { a -> (0 until a.length()).map { a.getDouble(it) } }
            val photos = o.optJSONArray("chatPhotos")?.let { a -> (0 until a.length()).mapNotNull { a.opt(it) as? String } } ?: emptyList()
            SniffiesSession(
                jar = jar,
                apiHost = o.optString("apiHost"),
                email = o.optString("email"),
                ownLoc = loc,
                country = o.optString("country", "US").ifEmpty { "US" },
                units = o.optString("units", "imperial").ifEmpty { "imperial" },
                accountType = o.str("accountType"),
                chatPhotos = photos,
            )
        } catch (e: Exception) {
            null
        }
    }
}

/** Port of the Sniffies half of ctrlaltorion's server.py. */
class SniffiesClient(session: SniffiesSession?, private val persist: (SniffiesSession?) -> Unit) {
    companion object {
        val loginHosts = listOf("uswapi2.sniffies.com", "uswapi.sniffies.com")
        const val blurbMax = 1000
        const val userAgent =
            "Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.0 Mobile/15E148 Safari/604.1"

        /** Online when the connect heartbeat is newer than the disconnect and under 3 minutes old. */
        fun online(person: JSONObject): Boolean {
            val connected = Dates.parse(person.raw("connectUpdateTime")) ?: return false
            val gone = Dates.parse(person.raw("disconnectTime"))
            if (gone != null && connected <= gone) return false
            return connected.time > System.currentTimeMillis() - 180_000
        }

        private fun photoFiles(images: List<JSONObject>): List<JSONObject> = images.filter { image ->
            val path = image.str("path") ?: return@filter false
            if (!IDs.isFileName(path)) return@filter false
            val lower = path.lowercase()
            listOf(".jpg", ".jpeg", ".png", ".webp", ".gif", ".heic").any { lower.endsWith(it) }
        }

        /** Profile photo URLs: the full-size file first, then the thumbnail. */
        fun photoURLs(userId: String, path: String): List<String> {
            val names = ArrayList<String>()
            val idx = path.lastIndexOf("-thumb.")
            if (idx >= 0) names.add(path.substring(0, idx) + "." + path.substring(idx + 7))
            names.add(path)
            return names.map { "https://profile.sniffiesassets.com/$userId/$it" }
        }

        /** The safe-for-work primary photo, like server.py's _sfw_photo. */
        fun primaryPhoto(userId: String, images: List<JSONObject>): List<String> {
            val usable = photoFiles(images)
            fun pick(kind: String): JSONObject? {
                val group = usable.filter { it.str("classification") == kind }
                return group.firstOrNull { it.opt("isPrimary") == true } ?: group.firstOrNull()
            }
            val chosen = pick("SFW") ?: pick("NA") ?: return emptyList()
            val path = chosen.str("path") ?: return emptyList()
            return photoURLs(userId, path)
        }

        fun allPhotos(userId: String, images: List<JSONObject>): List<List<String>> {
            val usable = photoFiles(images).filter { it.str("classification") in listOf("SFW", "NA") }
            val ordered = usable.filter { it.opt("isPrimary") == true } + usable.filter { it.opt("isPrimary") != true }
            val seen = HashSet<String>()
            val out = ArrayList<List<String>>()
            for (image in ordered) {
                val path = image.str("path") ?: continue
                if (!seen.add(path)) continue
                out.add(photoURLs(userId, path))
                if (out.size >= 12) break
            }
            return out
        }
    }

    @Volatile
    private var session: SniffiesSession? = if (session?.signedIn == true) session else null

    // Learned from the inbox: conversation -> other user, and what reads need.
    private val partners = HashMap<String, String>()
    private val partnerAccount = HashMap<String, String>()
    private val partnerRead = HashMap<String, String>()
    private val unflagged = HashSet<String>()

    val signedIn: Boolean get() = session?.signedIn == true
    val email: String? get() = session?.email
    val inboxAccountId: String? get() = session?.takeIf { it.signedIn }?.userId?.takeIf { it.isNotEmpty() }
    val country: String get() = session?.country ?: "US"
    val homeCoords: LatLng? get() = session?.homeCoords

    /** Sniffies Premium accounts can post in the community chat. */
    val isPremium: Boolean
        get() = (session?.accountType ?: "").lowercase() in setOf("paid", "ambassador", "admin")

    // MARK: Requests

    private fun headers(cookie: String, json: Boolean): List<Pair<String, String>> {
        val list = ArrayList<Pair<String, String>>()
        list.add("User-Agent" to userAgent)
        list.add("Accept" to "application/json, text/plain, */*")
        list.add("Accept-Language" to "en-US,en;q=0.9")
        list.add("Referer" to "https://sniffies.com/")
        list.add("Origin" to "https://sniffies.com")
        list.add("ngsw-bypass" to "true")
        list.add("Sec-Fetch-Dest" to "empty")
        list.add("Sec-Fetch-Mode" to "cors")
        list.add("Sec-Fetch-Site" to "same-site")
        if (cookie.isNotEmpty()) list.add("Cookie" to cookie)
        if (json) list.add("Content-Type" to "application/json")
        return list
    }

    private suspend fun api(
        method: String,
        path: String,
        body: JSONObject? = null,
        query: List<Pair<String, String>> = emptyList(),
    ): HttpResult {
        val current = session
        if (current == null || !current.signedIn) throw ApiError(401, "Sign in to Sniffies.")
        val url = HTTP.url("https://${current.apiHost}", path, query)
        val cookie = current.jar.entries.joinToString("; ") { "${it.key}=${it.value}" }
        val payload = body?.toString()?.toByteArray(Charsets.UTF_8)
        val result = HTTP.send(method, url, headers(cookie, payload != null), payload, "Sniffies")
        val fresh = result.cookies()
        if (fresh.isNotEmpty()) {
            synchronized(this) {
                requireCurrentSession(current)
                current.jar.putAll(fresh)
                persist(current)
            }
        }
        requireCurrentSession(current)
        if (result.status == 401) {
            throw ApiError(401, "Sniffies asked you to sign in again.")
        }
        return result
    }

    private fun requireCurrentSession(expected: SniffiesSession?) {
        if (session !== expected) throw ApiError(409, "Sniffies session changed. Reopen this view.")
    }

    private fun errorMessage(result: HttpResult): String {
        if (result.looksBlocked) return "Sniffies blocked the request. Try again."
        val data = result.json()
        if (data != null) {
            for (key in listOf("message", "error", "title")) {
                val text = data.str(key)
                if (!text.isNullOrEmpty() && text.length < 200) return text
            }
        }
        return "Sniffies did not accept the request (${result.status})."
    }

    private fun requireOK(result: HttpResult, ok: Set<Int> = setOf(200)): HttpResult {
        if (!ok.contains(result.status)) {
            throw ApiError(if (result.status == 0) 502 else result.status, errorMessage(result))
        }
        return result
    }

    // MARK: Sign-in

    suspend fun login(email: String, password: String) {
        val clean = email.trim()
        if (!clean.contains("@") || clean.length > 200 || clean.any { it.isWhitespace() }) {
            throw ApiError(400, "Enter the email on the account.")
        }
        if (password.isEmpty() || password.length > 200) {
            throw ApiError(400, "Enter the password.")
        }
        val body = JSONObject()
            .put("email", clean)
            .put("password", password)
            .put("promoName", JSONObject.NULL)
            .put("appVersion", "27")
            .put("voluumCID", JSONObject.NULL)
        var last: HttpResult? = null
        for (host in loginHosts) {
            val url = HTTP.url("https://$host", "/api/authenticate")
            val result = HTTP.send("POST", url, headers("", true), body.toString().toByteArray(), "Sniffies")
            last = result
            if (result.status == 429) {
                var wait = " Wait a while, then try again."
                result.header("Retry-After")?.toIntOrNull()?.let { after ->
                    val minutes = maxOf(1, Math.round(after / 60.0).toInt())
                    wait = " Try again in about $minutes minute${if (minutes == 1) "" else "s"}."
                }
                throw ApiError(429, "Sniffies has paused sign-ins for now after too many attempts.$wait")
            }
            if (result.status != 200) continue
            val jar = result.cookies()
            if (jar["access_token"] == null || !IDs.isSniffies(jar["id"])) {
                throw ApiError(401, "Login did not return a session.")
            }
            val fresh = SniffiesSession(
                jar = LinkedHashMap(jar), apiHost = host, email = clean,
                ownLoc = null, country = "US", units = "imperial",
            )
            result.json()?.let { remember(it, fresh) }
            resetCaches()
            session = fresh
            persist(fresh)
            // The login answer may not carry the account type. Fetch it so Premium is known.
            if (fresh.accountType == null) {
                try { refreshAccount() } catch (e: Exception) { /* best effort */ }
            }
            return
        }
        if (last?.looksBlocked == true) {
            throw ApiError(502, "Sniffies blocked the sign-in from this phone. Try again later, or use Sign in in browser.")
        }
        if (last?.status == 401 || last?.status == 403) {
            throw ApiError(401, "That email or password was not accepted.")
        }
        throw ApiError(502, "Sniffies did not accept the login.")
    }

    /**
     * Adopt the cookies a real browser (the in-app WebView) got at sniffies.com.
     * This is the way past a Cloudflare challenge on the phone.
     */
    suspend fun loginWithCookies(cookies: Map<String, String>, email: String) {
        val jar = LinkedHashMap<String, String>()
        for ((k, v) in cookies) if (k.isNotEmpty() && v.isNotEmpty()) jar[k] = v
        if (jar["access_token"] == null || !IDs.isSniffies(jar["id"])) {
            throw ApiError(401, "Sniffies did not finish the browser sign-in. Try again.")
        }
        val clean = email.trim().takeIf { it.contains("@") && it.length <= 200 && it.none { c -> c.isWhitespace() } }
        val fresh = SniffiesSession(
            jar = jar, apiHost = loginHosts.first(), email = clean ?: "Sniffies account",
            ownLoc = null, country = "US", units = "imperial",
        )
        resetCaches()
        session = fresh
        persist(fresh)
        try {
            refreshAccount()
        } catch (e: ApiError) {
            if (e.status == 401 || e.status == 403) {
                session = null
                persist(null)
                throw ApiError(401, "Sniffies did not accept the browser sign-in. Try again.")
            }
            // Other errors (network) leave the session in place; the grid will retry.
        }
    }

    fun logout() {
        session = null
        resetCaches()
        persist(null)
    }

    /**
     * Check that Sniffies accepts an anonymous burner, without saving anything.
     * Uses a throwaway session whose changes are never persisted. Throws when the server
     * refuses the session, asks for a challenge again, or the answer is not the account.
     */
    suspend fun verifyAnonymousCookies(cookies: Map<String, String>) {
        val jar = LinkedHashMap<String, String>()
        for ((k, v) in cookies) if (k.isNotEmpty() && v.isNotEmpty()) jar[k] = v
        if (jar["access_token"] == null || !IDs.isSniffies(jar["id"])) {
            throw ApiError(401, "Sniffies has not finished creating the anonymous profile. Try again.")
        }
        val previous = session
        val probe = SniffiesSession(
            jar = jar, apiHost = loginHosts.first(), email = "Anonymous",
            ownLoc = null, country = "US", units = "imperial",
        )
        session = probe
        try {
            val result = api("POST", "/api/authenticate/current", JSONObject())
            if (result.status == 205 || result.looksBlocked) {
                throw ApiError(401, "Sniffies has not accepted the anonymous profile yet. Finish the check and try again.")
            }
            requireOK(result)
            val user = result.json()?.obj("user")
                ?: throw ApiError(502, "Sniffies did not confirm the anonymous profile. Try again.")
            val id = user.str("_id") ?: user.obj("data")?.str("_id")
            if (id != null && id != jar["id"]) {
                throw ApiError(401, "Sniffies returned a different profile. Try again.")
            }
        } finally {
            session = previous
        }
    }

    private fun resetCaches() {
        synchronized(this) {
            partners.clear()
            partnerAccount.clear()
            partnerRead.clear()
            unflagged.clear()
        }
    }

    /** Location, units and country from an /api/authenticate answer. */
    private fun remember(data: JSONObject, into: SniffiesSession) {
        val user = data.obj("user") ?: return
        val udata = user.obj("data") ?: JSONObject()
        val coords = udata.obj("location")?.optJSONArray("coordinates") ?: JSONArray()
        if (coords.length() >= 2) {
            val lng = JSONValue.number(coords.opt(0))
            val lat = JSONValue.number(coords.opt(1))
            if (lng != null && lat != null) into.ownLoc = listOf(lng, lat)
        }
        val units = udata.obj("options")?.str("units")
        if (units == "imperial" || units == "metric") into.units = units
        val code = udata.obj("profile")?.str("countryCode")
        if (code != null && code.length == 2 && code.all { it.isLetter() }) into.country = code.uppercase()
        val account = udata.str("accountType")?.lowercase()
        if (account != null && account.length <= 20) into.accountType = account
        val mail = udata.str("email") ?: user.str("email")
        if (mail != null && mail.contains("@") && mail.length <= 200 && mail.none { it.isWhitespace() }) into.email = mail
    }

    // MARK: Location

    /** Move the Sniffies account to this point, as the desktop app does. */
    suspend fun moveAccount(lat: Double, lng: Double) {
        val point = JSONObject().put("lat", lat).put("lng", lng)
        val body = JSONObject()
            .put("physicalLocation", point)
            .put("virtualLocation", point)
            .put("homeDistanceInMiles", JSONObject.NULL)
        val result = api("PUT", "/api/visitor/current/location", body, listOf("state" to "loaded"))
        requireOK(result, setOf(200, 201, 204))
        synchronized(this) {
            session?.let { s ->
                s.ownLoc = listOf(lng, lat)
                persist(s)
            }
        }
    }

    private suspend fun refreshAccount() {
        val result = requireOK(api("POST", "/api/authenticate/current", JSONObject()))
        goAsync {
            result.json()?.let { data ->
                session?.let { s ->
                    remember(data, s)
                    persist(s)
                }
            }
        }
    }

    private fun goAsync(block: () -> Unit) = block()

    // MARK: Grid

    private suspend fun postAuth(center: LatLng): JSONObject {
        val here = JSONObject().put("lat", center.lat).put("lng", center.lng)
        val body = JSONObject()
            .put("countryCode", country)
            .put("physicalLocation", here)
            .put("virtualLocation", here)
            .put("place", JSONObject().put("radius", 20))
            .put("currentConversationUserIds", JSONArray())
            .put("otherConversationUserIds", JSONArray())
            .put("filters", JSONObject())
            .put("privateExtendedProfile", JSONObject())
        val result = api("POST", "/api/post-authentication", body, listOf("timeThreshold" to "0"))
        if (result.status != 200) {
            throw ApiError(if (result.status == 0) 502 else result.status, errorMessage(result))
        }
        return result.json() ?: throw ApiError(502, "Sniffies returned an unreadable map.")
    }

    private suspend fun mapFeed(point: LatLng?): JSONObject {
        if (point == null && homeCoords == null) refreshAccount()
        val center = point ?: homeCoords
            ?: throw ApiError(502, "Your Sniffies profile has no location yet. Turn on Live location.")
        return try {
            postAuth(center)
        } catch (first: Exception) {
            var second: JSONObject? = null
            try {
                refreshAccount()
                val fresh = point ?: homeCoords
                if (fresh != null) second = postAuth(fresh)
            } catch (e: Exception) {
                // Keep the first error: it is the useful one.
            }
            second ?: throw first
        }
    }

    suspend fun grid(at: LatLng?): List<Card> {
        val data = mapFeed(at)
        val chats = HashMap<String, Conversation>()
        try {
            for (convo in conversations()) chats[convo.userId] = convo
        } catch (e: Exception) {
            // The grid still works without the inbox.
        }
        val cards = ArrayList<Card>()
        for (raw in data.obj("nearbyVisitors")?.objs("visitors") ?: emptyList()) {
            val userId = raw.str("_id") ?: continue
            if (!IDs.isSniffies(userId)) continue
            val person = raw.obj("data") ?: JSONObject()
            if (person.opt("isSuspended") == true || person.opt("isHidden") == true) continue
            val profile = person.obj("profile") ?: JSONObject()
            var blurb = profile.str("blurb") ?: ""
            if (profile.str("blurbClassification") == "NSFW") blurb = ""
            val chat = chats[userId]
            val age = JSONValue.age(profile.obj("extended")?.obj("stats")?.raw("age"))
            val online = online(person)
            val photo = primaryPhoto(userId, profile.objs("images"))
            val distance = JSONValue.bounded(raw.raw("distance"), 0.0, 20000.0)?.let { Math.round(it * 10) / 10.0 }
            cards.add(
                Card(
                    id = userId,
                    source = Source.sniffies,
                    name = "",
                    age = age,
                    distanceMiles = distance,
                    online = online,
                    photo = photo,
                    blurb = blurb.trim().take(400),
                    conversationId = chat?.conversationId,
                    unread = chat?.unread ?: 0,
                    traits = TraitParsing.sniffies(person),
                ),
            )
        }
        return cards
    }

    // MARK: Inbox

    suspend fun conversations(): List<Conversation> {
        val result = requireOK(api("GET", "/api/v2/post-authentication/chat-data"))
        val payload = result.json() ?: throw ApiError(502, "Sniffies returned an unreadable inbox.")
        val me = session?.userId ?: throw ApiError(502, "Sniffies returned an unreadable inbox.")
        val people = HashMap<String, JSONObject>()
        for (entry in payload.objs("partialVisitorData")) {
            val id = entry.str("_id") ?: continue
            people[id] = entry.obj("data") ?: JSONObject()
        }
        val items = ArrayList<Conversation>()
        for (convo in payload.obj("conversationData")?.objs("conversations") ?: emptyList()) {
            val other = otherId(convo, me) ?: continue
            val convoId = convo.str("id") ?: convo.str("_id") ?: continue
            val person = people[other] ?: JSONObject()
            val profile = person.obj("profile") ?: JSONObject()
            val last = convo.obj("lastSentMessage") ?: JSONObject()
            synchronized(this) {
                partners[convoId] = other
                person.str("accountType")?.let { partnerAccount[other] = it }
                theirReadId(convo, other)?.let { partnerRead[convoId] = it }
            }
            var preview = last.str("body") ?: ""
            if (preview.isEmpty() && (JSONValue.number(last.raw("filesCount")) ?: 0.0) > 0) preview = "Photo"
            val age = JSONValue.age(profile.obj("extended")?.obj("stats")?.raw("age"))
            val online = online(person)
            val photo = primaryPhoto(other, profile.objs("images"))
            items.add(
                Conversation(
                    conversationId = convoId,
                    userId = other,
                    source = Source.sniffies,
                    name = "",
                    age = age,
                    photo = photo,
                    online = online,
                    unread = (JSONValue.number(convo.raw("unreadCount")) ?: 0.0).toInt(),
                    preview = preview,
                    lastAt = Dates.parse(last.raw("createdAt"))?.time,
                    mine = last.str("author") == me,
                ),
            )
        }
        return items
    }

    private fun otherId(convo: JSONObject, me: String): String? {
        for (key in listOf("author1", "author2", "participants")) {
            val value = convo.str(key)
            if (IDs.isSniffies(value) && value != me) return value
        }
        val list = convo.optJSONArray("participants") ?: return null
        for (i in 0 until list.length()) {
            val id = list.opt(i) as? String
            if (IDs.isSniffies(id) && id != me) return id
        }
        return null
    }

    private fun theirReadId(convo: JSONObject, other: String): String? {
        convo.obj("lastReadMessageIds")?.let { ids ->
            ids.str(other)?.takeIf { IDs.isSniffies(it) }?.let { return it }
            ids.obj(other)?.let { nested ->
                (nested.str("messageId") ?: nested.str("id") ?: nested.str("_id"))
                    ?.takeIf { IDs.isSniffies(it) }?.let { return it }
            }
        }
        convo.obj("lastReadMessage")?.let { last ->
            (last.str("id") ?: last.str("_id") ?: last.str("messageId"))
                ?.takeIf { IDs.isSniffies(it) }?.let { return it }
        }
        convo.str("lastReadMessageId")?.takeIf { IDs.isSniffies(it) }?.let { return it }
        return null
    }

    // MARK: Threads

    /** Sniffies hides a thread it flagged as spam until the website clears the flag. */
    private suspend fun releaseSpamFlag(conversationId: String, force: Boolean = false) {
        if (!IDs.isSniffies(conversationId)) return
        if (!force && synchronized(this) { unflagged.contains(conversationId) }) return
        val result = try {
            api("PUT", "/api/v2/conversations/not-spam/$conversationId", JSONObject())
        } catch (e: Exception) {
            return
        }
        if (result.status in listOf(200, 201, 204, 403, 404, 409)) {
            synchronized(this) { unflagged.add(conversationId) }
        }
    }

    suspend fun thread(conversationId: String): Thread {
        if (!IDs.isSniffies(conversationId)) throw ApiError(400, "Unknown conversation.")
        releaseSpamFlag(conversationId)
        val result = requireOK(
            api(
                "GET", "/api/messages",
                query = listOf("conversationId" to conversationId, "earliestLoadedMessageId" to "null"),
            ),
        )
        val payload = result.json() ?: throw ApiError(502, "Sniffies returned an unreadable chat.")
        val me = session?.userId ?: ""
        val messages = ArrayList<Message>()
        for (raw in payload.objs("messages")) {
            val id = raw.str("id") ?: raw.str("_id") ?: continue
            val author = raw.str("author") ?: ""
            messages.add(
                Message(
                    id = id,
                    text = raw.str("body"),
                    image = chatFile(raw.raw("file"), author),
                    mine = author == me,
                    at = Dates.parse(raw.raw("createdAt"))?.time,
                ),
            )
        }
        messages.sortBy { it.at ?: Long.MIN_VALUE }
        return Thread(messages, synchronized(this) { partnerRead[conversationId] })
    }

    private fun chatFile(value: Any?, author: String): List<String> {
        if (!IDs.isSniffies(author)) return emptyList()
        if (value is JSONArray) {
            for (i in 0 until value.length()) {
                val urls = chatFile(value.opt(i), author)
                if (urls.isNotEmpty()) return urls
            }
            return emptyList()
        }
        var name = when (value) {
            is String -> value
            is JSONObject -> value.str("path") ?: value.str("name") ?: value.str("fileName") ?: ""
            else -> ""
        }
        if (name.isEmpty()) return emptyList()
        if (name.contains("://")) {
            val host = try { java.net.URL(name).host } catch (e: Exception) { null }
            if (host != "chat.sniffiesassets.com" && host != "sniffies-chat-photos.s3.us-west-2.amazonaws.com") {
                return emptyList()
            }
            name = try { java.net.URL(name).path } catch (e: Exception) { return emptyList() }
        }
        name = name.trim('/', ' ')
        if (name.startsWith("tmp/")) name = name.removePrefix("tmp/")
        val slash = name.indexOf('/')
        if (slash >= 0) {
            if (name.substring(0, slash) != author) return emptyList()
            name = name.substring(slash + 1)
        }
        if (!IDs.isFileName(name)) return emptyList()
        return listOf(
            "https://chat.sniffiesassets.com/$author/$name",
            "https://sniffies-chat-photos.s3.us-west-2.amazonaws.com/tmp/$author/$name",
        )
    }

    /** Send a text. Returns the conversation id, which is new for a first message. */
    suspend fun send(conversationId: String?, userId: String, text: String): String? {
        val clean = text.trim()
        if (clean.isEmpty()) throw ApiError(400, "Message is empty.")
        if (clean.length > 2000) throw ApiError(400, "Message is too long.")
        return deliver(conversationId, userId, clean, null)
    }

    private fun resolveConversation(conversationId: String?, userId: String): String? = synchronized(this) {
        if (conversationId != null && partners[conversationId] == userId) return conversationId
        partners.entries.firstOrNull { it.value == userId }?.key?.let { return it }
        if (conversationId != null && !partners.containsKey(conversationId) && IDs.isSniffies(conversationId)) {
            return conversationId
        }
        null
    }

    private suspend fun deliver(conversationId: String?, userId: String, body: String, file: String?): String? {
        if (!IDs.isSniffies(userId)) throw ApiError(400, "Unknown profile.")
        val fileValue: Any = file ?: JSONObject.NULL
        val convoId = resolveConversation(conversationId, userId)
        if (convoId == null) {
            val payload = JSONObject()
                .put("userIdTo", userId)
                .put("global", false)
                .put("conversationId", JSONObject.NULL)
                .put("file", fileValue)
                .put("body", body)
                .put("forcePhoneMessage", false)
            val result = requireOK(api("POST", "/api/conversation/new", payload), setOf(200, 201))
            val data = result.json() ?: JSONObject()
            val convo = data.obj("conversation") ?: JSONObject()
            val newId = convo.str("id") ?: convo.str("_id") ?: data.str("conversationId")
            if (newId != null && IDs.isSniffies(newId)) {
                synchronized(this) { partners[newId] = userId }
                releaseSpamFlag(newId, force = true)
            }
            return newId
        }
        val chatObj = JSONObject()
            .put("userIdTo", userId)
            .put("global", false)
            .put("conversationId", convoId)
            .put("file", fileValue)
            .put("body", body)
            .put("forcePhoneMessage", false)
        val payload = JSONObject().put("conversationId", convoId).put("chatObj", chatObj)
        requireOK(api("POST", "/api/conversation/newMessage", payload), setOf(200, 201))
        synchronized(this) {
            partners[convoId] = userId
            unflagged.remove(convoId)
        }
        // A send can flag the thread as spam. Clear it so Sniffies keeps the chat.
        releaseSpamFlag(convoId, force = true)
        return convoId
    }

    suspend fun markRead(conversationId: String, userId: String, messageId: String) {
        val known = synchronized(this) { partners[conversationId] == userId }
        if (!known || !IDs.isSniffies(messageId)) return
        val account = synchronized(this) { partnerAccount[userId] } ?: "paid"
        val payload = JSONObject()
            .put("conversationId", conversationId)
            .put("userId", userId)
            .put("accountType", account)
            .put("lastReadMessageId", messageId)
        try {
            api("PUT", "/api/message/read", payload)
        } catch (e: Exception) {
            // Read receipts are best effort.
        }
    }

    fun conversationId(with: String): String? = synchronized(this) { partners.entries.firstOrNull { it.value == with }?.key }

    // MARK: Profiles

    suspend fun profile(userId: String, distance: Double?): Profile {
        if (!IDs.isSniffies(userId)) throw ApiError(400, "Unknown profile.")
        val result = requireOK(api("POST", "/api/user/full", JSONObject().put("userId", userId)))
        val data = result.json() ?: throw ApiError(502, "Sniffies returned an unreadable profile.")
        val node = data.obj("user") ?: data
        val person = node.obj("data") ?: JSONObject()
        val profile = person.obj("profile") ?: JSONObject()
        var blurb = profile.str("blurb") ?: ""
        if (profile.str("blurbClassification") == "NSFW") blurb = ""
        val extended = profile.obj("extended") ?: JSONObject()
        val stats = ArrayList(statRows(extended))
        Units.miles(distance)?.let { stats.add(StatRow("Distance", it)) }
        val loc = profile.obj("location") ?: person.obj("location") ?: JSONObject()
        val neighborhood = ProfileGeo.label(
            hood = listOf(
                loc.raw("neighbourhood"), loc.raw("neighborhood"), loc.raw("borough"), loc.raw("suburb"),
                loc.raw("district"), loc.raw("area"), profile.raw("neighbourhood"), profile.raw("neighborhood"),
                person.raw("neighbourhood"), person.raw("neighborhood"),
            ),
            city = listOf(loc.raw("city"), loc.raw("town"), loc.raw("municipality"), profile.raw("city"), person.raw("city")),
            name = listOf(loc.raw("name"), profile.raw("locationName"), person.raw("locationName"), loc.raw("borough"), loc.raw("neighbourhood"), loc.raw("city")),
        )
        val point = ProfileGeo.point(loc) ?: ProfileGeo.point(profile) ?: ProfileGeo.point(person)
        return Profile(
            id = userId,
            source = Source.sniffies,
            name = "",
            age = JSONValue.age(extended.obj("stats")?.raw("age")),
            distanceMiles = distance,
            online = online(person),
            photos = allPhotos(userId, profile.objs("images")),
            blurb = blurb.take(400),
            stats = stats,
            conversationId = conversationId(with = userId),
            neighborhood = neighborhood,
            latitude = point?.lat,
            longitude = point?.lng,
        )
    }

    private fun statRows(extended: JSONObject): List<StatRow> {
        val rows = ArrayList<StatRow>()
        val stats = extended.obj("stats") ?: JSONObject()
        JSONValue.age(stats.raw("age"))?.let { rows.add(StatRow("Age", it.toString())) }
        JSONValue.bounded(stats.raw("heightInCm"), 120.0, 230.0)?.let { rows.add(StatRow("Height", Units.height(it))) }
        JSONValue.bounded(stats.raw("weightInKg"), 40.0, 320.0)?.let { rows.add(StatRow("Weight", Units.weight(it))) }
        val skip = setOf("stats.age", "stats.heightInCm", "stats.weightInKg")
        for (section in extended.keys().asSequence().toList().sorted()) {
            val block = extended.obj(section) ?: continue
            for (key in block.keys().asSequence().toList().sorted()) {
                if (skip.contains("$section.$key")) continue
                val text = format(block.opt(key)) ?: continue
                rows.add(StatRow(pretty(key), text))
            }
        }
        return rows
    }

    private fun format(value: Any?): String? {
        if (value == null || value == JSONObject.NULL) return null
        if (value is String) {
            val clean = value.trim()
            return if (clean.isEmpty()) null else pretty(clean)
        }
        if (value is Boolean) return if (value) "Yes" else null
        if (value is Number) {
            val d = value.toDouble()
            return if (d == Math.floor(d) && !d.isInfinite()) d.toLong().toString() else value.toString()
        }
        if (value is JSONArray) {
            val parts = ArrayList<String>()
            for (i in 0 until value.length()) {
                (value.opt(i) as? String)?.takeIf { it.isNotEmpty() }?.let { parts.add(pretty(it)) }
            }
            return if (parts.isEmpty()) null else parts.joinToString(", ")
        }
        return null
    }

    /** "lookingFor" -> "Looking for", "vers_top" -> "Vers top". */
    private fun pretty(key: String): String {
        val out = StringBuilder()
        for (ch in key) {
            if (ch == '_' || ch == '-') out.append(' ')
            else if (ch.isUpperCase() && out.isNotEmpty() && out.last().isLowerCase()) {
                out.append(' ').append(ch.lowercaseChar())
            } else out.append(ch)
        }
        val text = out.toString().trim()
        return text.replaceFirstChar { it.uppercaseChar() }
    }

    suspend fun block(userId: String) {
        if (!IDs.isSniffies(userId)) throw ApiError(400, "Unknown profile.")
        requireOK(api("POST", "/api/blocking/block-user", JSONObject().put("userId", userId)), setOf(200, 201, 204))
    }

    /** Log out on Sniffies too, then forget the session. Anonymous profiles are deleted on log out. */
    suspend fun endSession() {
        val expected = session
        if (expected?.signedIn == true) {
            try {
                api("PUT", "/api/user/logout", JSONObject())
            } catch (e: Exception) {
                // Best effort: always forget the local session.
            }
        }
        if (session === expected) logout()
    }

    /**
     * The blocked-pair list (blocked user ids) for this account, from /api/blocking/get-batch.
     * Sniffies calls these records blocked user pairs. Paginates with each batch's newest timestamp.
     */
    suspend fun blockedUserIds(): List<String> {
        val ids = LinkedHashSet<String>()
        fun addId(value: Any?) {
            val text = value as? String ?: return
            if (IDs.isSniffies(text)) ids.add(text)
        }
        var earliest = utcNow()
        var pages = 0
        while (pages < 60) {
            val result = requireOK(
                api("POST", "/api/blocking/get-batch", JSONObject().put("earliestLoadedTimestamp", earliest)),
            )
            val data = result.json() ?: break
            val pairs = data.obj("blockedUserPairs") ?: data.obj("blockedVisitorPairs")
            val direct = pairs?.optJSONArray("blockedUserList")
            if (direct != null) {
                for (i in 0 until direct.length()) {
                    val item = direct.opt(i)
                    if (item is JSONObject) addId(item.str("userId") ?: item.str("_id") ?: item.str("blockedUserId")) else addId(item)
                }
            }
            val batch = data.obj("blockedUserList")
            val items = batch?.objs("blockedUserItems") ?: emptyList()
            for (item in items) addId(item.str("userId") ?: item.str("_id") ?: item.str("blockedUserId"))
            val partials = batch?.objs("partialUsers") ?: emptyList()
            for (person in partials) addId(person.str("_id") ?: person.str("userId"))
            if (batch?.opt("allBlockedUsersFetched") == true || items.isEmpty()) break
            val last = items.last().str("createdAt") ?: break
            if (last == earliest) break
            earliest = last
            pages++
        }
        if (ids.isEmpty()) {
            // Fallback: the inbox payload also carries the blocked pair list.
            try {
                val result = requireOK(api("GET", "/api/v2/post-authentication/chat-data"))
                val data = result.json()
                val pairs = data?.obj("blockedVisitorPairs") ?: data?.obj("blockedUserPairs")
                val list = pairs?.optJSONArray("blockedUserList")
                if (list != null) {
                    for (i in 0 until list.length()) {
                        val item = list.opt(i)
                        if (item is JSONObject) addId(item.str("userId") ?: item.str("_id") ?: item.str("blockedUserId")) else addId(item)
                    }
                }
            } catch (e: Exception) {
                // Keep the empty list.
            }
        }
        return ids.toList()
    }

    private fun utcNow(): String {
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", java.util.Locale.US)
        fmt.timeZone = java.util.TimeZone.getTimeZone("UTC")
        return fmt.format(java.util.Date())
    }

    // MARK: Photo drawer and chat photos

    private fun randomName(): String {
        val chars = "abcdefghijklmnopqrstuvwxyz0123456789"
        return (0 until 32).map { chars[Random.nextInt(chars.length)] }.joinToString("")
    }

    private suspend fun s3Upload(group: String, fileName: String, jpeg: ByteArray) {
        val signed = requireOK(api("POST", "/api/upload-signature", JSONObject().put("fileName", fileName).put("photoGroup", group)))
        val meta = signed.json() ?: throw ApiError(502, "Sniffies did not accept the photo upload.")
        val target = meta.str("url")
        val key = meta.str("key")
        val ok = target != null && key != null &&
            runCatching { java.net.URL(target).let { it.protocol == "https" && it.host == "sniffies-chat-photos.s3.us-west-2.amazonaws.com" } }.getOrDefault(false) &&
            key.endsWith("/$fileName")
        if (!ok) throw ApiError(502, "Sniffies did not accept the photo upload.")
        val put = HTTP.send("PUT", target!!, listOf("Content-Type" to "image/jpeg"), jpeg, "Sniffies")
        if (put.status !in listOf(200, 201, 204)) throw ApiError(502, "Photo upload failed.")
    }

    private fun noteChatPhoto(name: String) {
        if (!IDs.isFileName(name)) return
        synchronized(this) {
            val current = session ?: return
            val list = ArrayList(current.chatPhotos)
            list.removeAll { it == name }
            list.add(0, name)
            current.chatPhotos = list.take(200)
            persist(current)
        }
    }

    /** Upload a JPEG to Sniffies chat media, register it, and remember it in your saved chat photos. */
    suspend fun uploadChatPhoto(jpeg: ByteArray): String {
        val fileName = randomName() + "-chat-pic.jpeg"
        val expected = session
        s3Upload("chat", fileName, jpeg)
        requireCurrentSession(expected)
        requireOK(api("POST", "/api/visitor/current/set-chat-photo", JSONObject().put("fileName", fileName)), setOf(200, 201))
        noteChatPhoto(fileName)
        return fileName
    }

    /** Upload a JPEG and send it. */
    suspend fun sendPhoto(conversationId: String?, userId: String, jpeg: ByteArray): String? {
        if (!IDs.isSniffies(userId)) throw ApiError(400, "Unknown profile.")
        val fileName = uploadChatPhoto(jpeg)
        return deliver(conversationId, userId, "", fileName)
    }

    /** Your saved chat photos from the account, newest first. */
    suspend fun savedChatPhotos(): List<DrawerPhoto> {
        val me = session?.userId ?: throw ApiError(401, "Sign in to Sniffies.")
        if (!IDs.isSniffies(me)) throw ApiError(401, "Sign in to Sniffies.")
        if (session?.chatPhotos.isNullOrEmpty()) {
            try { refreshAccount() } catch (e: Exception) { /* best effort */ }
        }
        val names = session?.chatPhotos ?: emptyList()
        return names.mapIndexedNotNull { index, name ->
            val urls = chatFile(name, me)
            if (urls.isEmpty()) null else DrawerPhoto("sniffies:$name:$index", Source.sniffies, urls, sniffiesFile = name)
        }
    }

    /** Re-send one of your saved chat photos without uploading it again. */
    suspend fun sendSavedPhoto(conversationId: String?, userId: String, fileName: String): String? {
        if (!IDs.isFileName(fileName)) throw ApiError(400, "Unknown photo.")
        return deliver(conversationId, userId, "", fileName)
    }

    // MARK: Places

    private fun placeRef(value: Any?): String? {
        val text = (value as? String)?.trim() ?: return null
        if (text.isEmpty() || text.contains("..")) return null
        var path = text
        if (text.startsWith("http")) {
            val url = try { java.net.URL(text) } catch (e: Exception) { return null }
            if (url.protocol != "https" || url.host != "place.sniffiesassets.com") return null
            path = url.path.trim('/')
        }
        path = path.trim('/')
        if (path.isEmpty() || path.length > 240) return null
        return path
    }

    private fun placeURL(ref: String): String? {
        val encoded = ref.split("/").joinToString("/") {
            java.net.URLEncoder.encode(it, "UTF-8").replace("+", "%20")
        }
        return "https://place.sniffiesassets.com/$encoded"
    }

    private fun placeType(raw: Any?): String {
        val text = raw as? String ?: return "Place"
        if (text.isEmpty()) return "Place"
        val clean = text.replace('_', ' ').trim()
        if (clean.isEmpty()) return "Place"
        return clean.split(" ").joinToString(" ") { it.replaceFirstChar { c -> c.uppercaseChar() } }.take(40)
    }

    private fun placeAddress(value: Any?): String {
        if (value is String) return value.trim().take(200)
        val dict = value as? JSONObject ?: return ""
        val bits = ArrayList<String>()
        for (key in listOf("road", "neighbourhood", "city", "county", "state")) {
            val text = dict.str(key)?.trim() ?: continue
            if (text.isNotEmpty() && !bits.contains(text)) bits.add(text)
        }
        return bits.joinToString(", ").take(200)
    }

    private fun placePoint(info: JSONObject?): LatLng? {
        if (info == null) return null
        fun fromCoords(value: Any?): LatLng? {
            val a = value as? JSONArray ?: return null
            if (a.length() < 2) return null
            val lng = JSONValue.number(a.opt(0)) ?: return null
            val lat = JSONValue.number(a.opt(1)) ?: return null
            if (lat !in -90.0..90.0 || lng !in -180.0..180.0) return null
            return LatLng(lat, lng)
        }
        for (key in listOf("location", "geo", "point")) {
            val block = info.obj(key)
            fromCoords(block?.opt("coordinates") ?: block?.opt("coords"))?.let { return it }
        }
        fromCoords(info.opt("coordinates") ?: info.opt("coords"))?.let { return it }
        val lat = JSONValue.number(info.raw("lat") ?: info.raw("latitude"))
        val lng = JSONValue.number(info.raw("lng") ?: info.raw("longitude"))
        if (lat != null && lng != null && lat in -90.0..90.0 && lng in -180.0..180.0) return LatLng(lat, lng)
        return null
    }

    private fun placePhotos(info: JSONObject): List<List<String>> {
        val refs = ArrayList<String>()
        for (image in info.objs("images")) {
            val kind = image.str("classification")
            if (kind != null && kind !in listOf("SFW", "NA")) continue
            val ref = placeRef(image.raw("path")) ?: continue
            if (refs.contains(ref)) continue
            refs.add(ref)
            if (refs.size >= 12) break
        }
        placeRef(info.raw("photoPath"))?.let { if (!refs.contains(it)) refs.add(it) }
        return refs.mapNotNull { placeURL(it) }.map { listOf(it) }
    }

    private fun normalizePlaces(data: JSONObject): List<Place> {
        val block = data.obj("places") ?: return emptyList()
        val counts = HashMap<String, Int>()
        for (visit in block.objs("activeVisits")) {
            val pid = visit.str("placeId")
            if (IDs.isSniffies(pid)) counts[pid!!] = (counts[pid] ?: 0) + 1
        }
        val items = ArrayList<Place>()
        for (raw in block.objs("places")) {
            val id = raw.str("_id") ?: raw.str("id") ?: continue
            if (!IDs.isSniffies(id)) continue
            val info = raw.obj("data") ?: JSONObject()
            val name = (info.str("name") ?: "").trim()
            val distance = JSONValue.bounded(raw.raw("distance"), 0.0, 19999.999)?.let { Math.round(it * 10) / 10.0 }
            val refs = ArrayList<String>()
            for (image in info.objs("images")) {
                val kind = image.str("classification")
                if (kind != null && kind !in listOf("SFW", "NA")) continue
                val ref = placeRef(image.raw("path")) ?: continue
                if (refs.contains(ref)) continue
                refs.add(ref)
                if (refs.size >= 12) break
            }
            placeRef(info.raw("photoPath"))?.let { if (!refs.contains(it)) refs.add(it) }
            val point = placePoint(info) ?: placePoint(raw)
            items.add(
                Place(
                    id = id,
                    name = if (name.isEmpty()) "Place" else name.take(80),
                    type = placeType(info.raw("type")),
                    distanceMiles = distance,
                    photo = refs.firstOrNull()?.let { placeURL(it) }?.let { listOf(it) } ?: emptyList(),
                    visitors = counts[id] ?: 0,
                    visits = info.objs("visits").size,
                    campus = info.opt("isCampus") == true,
                    darkroom = info.opt("hasDarkroom") == true,
                    address = placeAddress(info.raw("address") ?: raw.raw("address")),
                    latitude = point?.lat,
                    longitude = point?.lng,
                ),
            )
        }
        items.sortWith(compareByDescending<Place> { it.visitors }.thenBy { it.distanceMiles ?: Double.POSITIVE_INFINITY })
        return items
    }

    suspend fun places(at: LatLng?): List<Place> = normalizePlaces(mapFeed(at))

    suspend fun place(placeId: String): PlaceDetail {
        if (!IDs.isSniffies(placeId)) throw ApiError(400, "Unknown place.")
        val result = requireOK(api("GET", "/api/place/metadata", query = listOf("placeId" to placeId)))
        val data = result.json() ?: throw ApiError(502, "Sniffies returned an unreadable place.")
        val info = data.obj("place")?.obj("data") ?: JSONObject()
        val me = session?.userId ?: ""
        val point = placePoint(info) ?: placePoint(data)
        val people = ArrayList<PlacePerson>()
        for (visit in data.objs("activeVisits")) {
            val userId = visit.str("userId") ?: continue
            if (!IDs.isSniffies(userId) || people.any { it.id == userId }) continue
            people.add(PlacePerson(userId, emptyList(), null, false))
        }
        val posts = ArrayList<CommunityPost>()
        val seen = HashSet<String>()
        for (msg in data.objs("messages")) {
            val author = msg.str("author") ?: continue
            val id = msg.str("_id") ?: msg.str("id") ?: continue
            if (!IDs.isSniffies(author) || !IDs.isSniffies(id) || !seen.add(id)) continue
            val body = (msg.str("body") ?: "").take(4000)
            posts.add(
                CommunityPost(
                    id = id, author = author, mine = author == me, body = body, image = emptyList(),
                    at = Dates.parse(msg.raw("createdAt"))?.time, deleted = false,
                    photo = emptyList(), age = null, online = false,
                ),
            )
        }
        posts.sortBy { it.at ?: Long.MIN_VALUE }
        var summary = ""
        info.obj("aiSummary")?.str("text")?.let { summary = it.trim().take(800) }
        val name = (info.str("name") ?: "").trim()
        return PlaceDetail(
            id = placeId,
            name = if (name.isEmpty()) "Place" else name.take(80),
            type = placeType(info.raw("type")),
            photos = placePhotos(info),
            address = placeAddress(info.raw("address")),
            description = (info.str("description") ?: "").trim().take(800),
            summary = summary,
            campus = info.opt("isCampus") == true,
            darkroom = info.opt("hasDarkroom") == true,
            visitors = people.size,
            visits = info.objs("visits").size,
            latitude = point?.lat,
            longitude = point?.lng,
            people = people,
            messages = posts,
        )
    }

    suspend fun sendPlaceMessage(placeId: String, text: String): PlaceDetail {
        val clean = text.trim()
        if (!IDs.isSniffies(placeId)) throw ApiError(400, "Unknown place.")
        if (clean.isEmpty()) throw ApiError(400, "Message is empty.")
        if (clean.length > 2000) throw ApiError(400, "Message is too long.")
        val body = JSONObject().put("placeId", placeId).put("body", clean).put("parentPlaceMessageId", JSONObject.NULL)
        requireOK(api("PUT", "/api/place/submit-message", body), setOf(200, 201))
        return place(placeId)
    }

    // MARK: Community chat

    private suspend fun ensureCoords(): LatLng {
        homeCoords?.let { return it }
        refreshAccount()
        return homeCoords ?: throw ApiError(502, "Your Sniffies profile has no location yet. Turn on Live location.")
    }

    suspend fun community(): List<CommunityPost> {
        val point = ensureCoords()
        val body = JSONObject().put("lng", point.lng).put("lat", point.lat).put("timeThreshold", false)
        val result = requireOK(api("POST", "/api/global-message/fetch", body))
        val data = result.json() ?: throw ApiError(502, "Sniffies returned an unreadable community chat.")
        val me = session?.userId ?: ""
        val rawMessages = ArrayList<JSONObject>()
        rawMessages.addAll(data.objs("messages"))
        rawMessages.addAll(data.objs("otherMessages"))
        val posts = ArrayList<CommunityPost>()
        val seen = HashSet<String>()
        for (msg in rawMessages) {
            val author = msg.str("author") ?: continue
            if (!IDs.isSniffies(author)) continue
            val id = msg.str("_id") ?: msg.str("id") ?: continue
            if (!IDs.isSniffies(id) || !seen.add(id)) continue
            val deleted = msg.opt("isDeleted") == true
            val bodyText = if (deleted) "" else (msg.str("body") ?: "").take(4000)
            val image = if (deleted) emptyList() else chatFile(msg.raw("file"), author)
            posts.add(
                CommunityPost(
                    id = id, author = author, mine = author == me, body = bodyText, image = image,
                    at = Dates.parse(msg.raw("createdAt"))?.time, deleted = deleted,
                    photo = emptyList(), age = null, online = false,
                ),
            )
        }
        posts.sortBy { it.at ?: Long.MIN_VALUE }
        return posts
    }

    private fun globalError(result: HttpResult): String {
        if (result.looksBlocked) return "Sniffies blocked the request. Try again."
        val data = result.json()
        if (data != null) {
            if (data.str("error") == "phone-detected") return "That looks like a phone number, which Sniffies blocks."
            if (data.str("label") != null || data.str("shortReasonKey") != null) return "Sniffies rejected that community post."
            if (data.opt("hasNotAcceptedPolicies") == true) return "Accept the current Sniffies policies in the browser, then try again."
        }
        if (result.status == 401 || result.status == 403) return "Session expired. Log in again."
        return "Sniffies returned ${result.status}."
    }

    /** Sniffies allows 8 visible community posts on paid accounts and 1 otherwise. */
    private suspend fun trimOwnGlobal() {
        val me = session?.userId ?: return
        if (me.isEmpty()) return
        val account = (session?.accountType ?: "").lowercase()
        val limit = if (account in listOf("paid", "ambassador", "admin")) 8 else 1
        val point = ensureCoords()
        val body = JSONObject().put("lng", point.lng).put("lat", point.lat).put("timeThreshold", false)
        val result = requireOK(api("POST", "/api/global-message/fetch", body))
        val data = result.json() ?: return
        val own = ArrayList<JSONObject>()
        for (msg in data.objs("messages") + data.objs("otherMessages")) {
            if (msg.str("author") != me || msg.opt("isDeleted") == true) continue
            val id = msg.str("_id") ?: msg.str("id")
            if (IDs.isSniffies(id)) own.add(msg)
        }
        own.sortBy { it.str("createdAt") ?: "" }
        while (own.size >= limit) {
            val oldest = own.removeAt(0)
            val chatId = oldest.str("_id") ?: oldest.str("id") ?: continue
            val rawCoords = oldest.obj("location")?.optJSONArray("coordinates")
            val coords = JSONArray()
            if (rawCoords != null && rawCoords.length() >= 2) {
                coords.put(JSONValue.number(rawCoords.opt(0)) ?: point.lng)
                coords.put(JSONValue.number(rawCoords.opt(1)) ?: point.lat)
            } else {
                coords.put(point.lng).put(point.lat)
            }
            val del = api("PUT", "/api/global-message/delete", JSONObject().put("chatId", chatId).put("coordinates", coords))
            if (del.status !in listOf(200, 201, 204)) {
                throw ApiError(409, "Community chat is full. Remove an older post on Sniffies, then try again.")
            }
        }
    }

    private suspend fun saveGlobal(text: String, file: String?) {
        trimOwnGlobal()
        val point = ensureCoords()
        val chatObj = JSONObject()
            .put("userIdTo", JSONObject.NULL)
            .put("global", true)
            .put("conversationId", "global")
            .put("coordinates", JSONArray().put(point.lng).put(point.lat))
            .put("file", file ?: JSONObject.NULL)
            .put("body", text)
        val result = api("POST", "/api/global-message/save", JSONObject().put("chatObj", chatObj))
        if (result.status !in listOf(200, 201)) {
            throw ApiError(if (result.status == 0) 502 else result.status, globalError(result))
        }
    }

    suspend fun sendCommunity(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) throw ApiError(400, "Message is empty.")
        if (clean.length > 2000) throw ApiError(400, "Message is too long.")
        saveGlobal(clean, null)
    }

    suspend fun sendCommunityPhoto(jpeg: ByteArray, caption: String) {
        val text = caption.trim()
        if (text.length > 2000) throw ApiError(400, "Message is too long.")
        val me = session?.userId ?: throw ApiError(401, "Sign in to Sniffies.")
        if (!IDs.isSniffies(me)) throw ApiError(401, "Sign in to Sniffies.")
        val fileName = uploadChatPhoto(jpeg)
        saveGlobal(text, "https://chat.sniffiesassets.com/$me/$fileName")
    }

    suspend fun sendSavedCommunityPhoto(fileName: String, caption: String) {
        if (!IDs.isFileName(fileName)) throw ApiError(400, "Unknown photo.")
        val text = caption.trim()
        if (text.length > 2000) throw ApiError(400, "Message is too long.")
        val me = session?.userId ?: throw ApiError(401, "Sign in to Sniffies.")
        if (!IDs.isSniffies(me)) throw ApiError(401, "Sign in to Sniffies.")
        saveGlobal(text, "https://chat.sniffiesassets.com/$me/$fileName")
        noteChatPhoto(fileName)
    }

    // MARK: Your profile (fetch and update)

    private suspend fun currentUser(): JSONObject {
        val result = api("POST", "/api/authenticate/current", JSONObject())
        if (result.status == 205 || session?.jar?.get("access_token") == null) {
            throw ApiError(401, "Your Sniffies login has expired. Sign in again.")
        }
        requireOK(result)
        val user = result.json()?.obj("user") ?: throw ApiError(502, "Sniffies returned an unreadable profile.")
        synchronized(this) {
            session?.let { s ->
                result.json()?.let { remember(it, s) }
                persist(s)
            }
        }
        return user
    }

    private fun extendedBlocks(user: JSONObject): Pair<JSONObject, JSONObject> {
        val priv = user.obj("private")?.obj("profile")?.obj("extended") ?: JSONObject()
        val pub = user.obj("data")?.obj("profile")?.obj("extended") ?: JSONObject()
        return priv to pub
    }

    private fun valueAt(key: String, block: JSONObject): Any? {
        val idx = key.indexOf('.')
        if (idx <= 0) return null
        return block.obj(key.substring(0, idx))?.opt(key.substring(idx + 1))
    }

    private fun setValue(value: Any, key: String, block: JSONObject) {
        val idx = key.indexOf('.')
        if (idx <= 0) return
        val section = key.substring(0, idx)
        val name = key.substring(idx + 1)
        val obj = block.obj(section) ?: JSONObject()
        obj.put(name, value)
        block.put(section, obj)
    }

    private fun ownPhotos(user: JSONObject, userId: String): List<OwnPhoto> {
        val images = user.obj("private")?.obj("profile")?.optJSONArray("images")
            ?: user.obj("data")?.obj("profile")?.optJSONArray("images")
            ?: JSONArray()
        val photos = ArrayList<OwnPhoto>()
        for (i in 0 until images.length()) {
            val image = images.optJSONObject(i) ?: continue
            val path = image.str("path") ?: continue
            if (!IDs.isFileName(path)) continue
            photos.add(
                OwnPhoto(
                    path = path,
                    isPrimary = image.opt("isPrimary") == true,
                    pending = (image.str("status") ?: "").lowercase().contains("pending"),
                    urls = photoURLs(userId, path),
                ),
            )
        }
        return photos.filter { it.isPrimary } + photos.filter { !it.isPrimary }
    }

    suspend fun myProfile(): SniffiesMyProfile {
        val user = currentUser()
        val userId = user.str("_id") ?: session?.userId ?: ""
        val privateProfile = user.obj("private")?.obj("profile") ?: JSONObject()
        val blurb = privateProfile.str("blurb") ?: user.obj("data")?.obj("profile")?.str("blurb") ?: ""
        val (priv, pub) = extendedBlocks(user)
        val values = HashMap<String, FieldValue>()
        val visible = HashMap<String, Boolean>()
        for (field in SniffiesField.all) {
            val value = FieldValue.read(valueAt(field.key, priv), field.kind)
            values[field.key] = value
            if (value.isSet) {
                visible[field.key] = FieldValue.read(valueAt(field.key, pub), field.kind).isSet
            }
        }
        return SniffiesMyProfile(userId, blurb, values, visible, ownPhotos(user, userId))
    }

    /** Save About me (when given) and any changed fields. */
    suspend fun saveProfile(aboutMe: String?, changes: Map<String, FieldValue>, visible: Map<String, Boolean>) {
        if (aboutMe != null) {
            val blurb = aboutMe.trim()
            if (blurb.length > blurbMax) throw ApiError(400, "About me must be under $blurbMax characters.")
            val result = requireOK(api("PUT", "/api/visitor/current/blurb", JSONObject().put("blurb", blurb)), setOf(200, 201))
            if (result.json()?.opt("isBlurbSpam") == true) {
                throw ApiError(400, "Sniffies flagged that text as spam. Try different wording.")
            }
        }
        if (changes.isEmpty()) return
        val (priv, pub) = extendedBlocks(currentUser())
        for ((key, value) in changes) {
            setValue(value.json, key, priv)
            setValue(if (visible[key] == false) value.unsetJson else value.json, key, pub)
        }
        val body = JSONObject().put("publicExtendedProfile", pub).put("privateExtendedProfile", priv)
        requireOK(api("POST", "/api/profile/update", body), setOf(200, 201))
    }

    suspend fun setPrimaryPhoto(path: String) {
        if (!IDs.isFileName(path)) throw ApiError(400, "Unknown photo.")
        requireOK(api("POST", "/api/v2/visitor/set-primary-photo", JSONObject().put("photoToSet", path)), setOf(200, 201))
    }

    suspend fun deletePhoto(path: String) {
        if (!IDs.isFileName(path)) throw ApiError(400, "Unknown photo.")
        requireOK(api("POST", "/api/v2/visitor/current/unset-profile-photo", JSONObject().put("photoToUnset", path)), setOf(200, 201))
    }

    /** Sniffies keeps a 120×120 thumbnail beside every profile photo: upload both, then register the main file. */
    suspend fun addProfilePhoto(jpeg: ByteArray, thumbnail: ByteArray) {
        val base = randomName()
        val main = "$base-profile-pic.jpeg"
        s3Upload("profile", main, jpeg)
        s3Upload("profile", "$base-profile-pic-thumb.jpeg", thumbnail)
        val user = currentUser()
        val hasPrimary = ownPhotos(user, session?.userId ?: "").any { it.isPrimary }
        val body = JSONObject()
            .put("fileName", main)
            .put("isPrimaryPhoto", !hasPrimary)
            .put("photoToUnset", JSONObject.NULL)
            .put("isPending", false)
        requireOK(api("POST", "/api/v2/visitor/current/set-profile-photo", body), setOf(200, 201))
    }
}

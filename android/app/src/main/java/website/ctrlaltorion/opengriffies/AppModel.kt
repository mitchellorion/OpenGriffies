package website.ctrlaltorion.opengriffies

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import androidx.compose.ui.graphics.Color

enum class LocationMode { home, live, pin }

private const val ANONYMOUS_EMAIL = "Anonymous burner"
const val MAX_SNIFFIES_ACCOUNTS = 7
const val MAX_DEFAULT_PHOTOS = 25
private const val COLORS_KEY = "sniffiesAccountColors"
private const val DEFAULT_PHOTOS_KEY = "defaultProfilePhotos"
private const val INCOMING_PHOTOS_KEY = "incomingProfilePhotos.v1"

class AppModel(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("opengriffies", Context.MODE_PRIVATE)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** Up to 7 Sniffies logins. Slot 1 keeps the old storage key "sniffies". */
    private val sniffiesClients: List<SniffiesClient> = (1..MAX_SNIFFIES_ACCOUNTS).map { slot ->
        val storageKey = if (slot == 1) "sniffies" else "sniffies$slot"
        SniffiesClient(prefs.getString(storageKey, null)?.let { SniffiesSession.fromJson(it) }) {
            save(storageKey, it?.toJson()?.toString())
        }
    }
    private val sniffies: SniffiesClient get() = sniffiesClients[0]

    /** Temporary anonymous Sniffies burner. Kept apart from the main session. */
    private val sniffiesAnon = SniffiesClient(
        prefs.getString("sniffiesAnon", null)?.let { SniffiesSession.fromJson(it) },
    ) { save("sniffiesAnon", it?.toJson()?.toString()) }

    private val grindr = GrindrClient(
        prefs.getString("grindr", null)?.let { GrindrSession.fromJson(it) },
    ) { save("grindr", it?.toJson()?.toString()) }

    /** Signed-in main Sniffies accounts. */
    var sniffiesAccounts by mutableStateOf<List<SniffiesAccountInfo>>(emptyList())
        private set
    /** Chosen palette id per account key (s1..s7, anon). */
    var accountColors by mutableStateOf(emptyMap<String, String>())
        private set
    var anonymousMode by mutableStateOf(prefs.getBoolean("anonymousMode", false) && sniffiesAnon.signedIn)
        private set
    val hasAnonymousBurner: Boolean get() = sniffiesAnon.signedIn

    /** Photos chosen in Settings for profiles that have no photo (absolute paths). */
    var defaultPhotos by mutableStateOf<List<String>>(emptyList())
        private set

    private var incomingPhotos: Map<String, List<String>> = emptyMap()

    val primarySniffiesKey: String?
        get() = sniffiesAccounts.firstOrNull()?.key ?: if (anonymousMode && sniffiesAnon.signedIn) "anon" else null

    /** The client used for places, community reading and location defaults. */
    val activeSniffies: SniffiesClient
        get() = when (val key = primarySniffiesKey) {
            "anon" -> sniffiesAnon
            null -> sniffiesClients[0]
            else -> sniffiesClients[key.removePrefix("s").toIntOrNull()?.minus(1)?.takeIf { it in sniffiesClients.indices } ?: 0]
        }

    fun sniffiesClient(): SniffiesClient = activeSniffies

    fun sniffiesClientForKey(key: String?): SniffiesClient? {
        if (key == null) return null
        if (key == "anon") return sniffiesAnon.takeIf { it.signedIn }
        if (!key.startsWith("s")) return null
        val index = (key.removePrefix("s").toIntOrNull() ?: return null) - 1
        return sniffiesClients.getOrNull(index)?.takeIf { it.signedIn }
    }

    /** Client for the edit-profile screen. Falls back to the active account. */
    fun sniffiesClientForEdit(key: String?): SniffiesClient = sniffiesClientForKey(key) ?: activeSniffies

    /** Main accounts plus the anonymous profile when it is summoned. */
    fun sendableSniffiesAccounts(): List<SniffiesAccountInfo> =
        sniffiesAccounts + listOfNotNull(
            if (anonymousMode && sniffiesAnon.signedIn) {
                SniffiesAccountInfo("anon", ANONYMOUS_EMAIL, premium = false, isAnon = true)
            } else null,
        )

    /** Signed-in clients, main accounts first, then the anon burner when summoned. */
    private fun activeSniffiesAccounts(): List<Pair<SniffiesAccountInfo, SniffiesClient>> {
        val out = ArrayList<Pair<SniffiesAccountInfo, SniffiesClient>>()
        for (info in sniffiesAccounts) {
            val slot = info.key.removePrefix("s").toIntOrNull() ?: continue
            val client = sniffiesClients.getOrNull(slot - 1) ?: continue
            if (client.signedIn) out.add(info to client)
        }
        if (anonymousMode && sniffiesAnon.signedIn) {
            out.add(SniffiesAccountInfo("anon", ANONYMOUS_EMAIL, premium = false, isAnon = true) to sniffiesAnon)
        }
        return out
    }

    /** True when at least one linked Sniffies account is Premium. */
    val hasPremiumSniffies: Boolean get() = sniffiesClients.any { it.signedIn && it.isPremium }

    fun accountColorKey(key: String?): String {
        val resolved = key?.takeIf { it.isNotEmpty() } ?: primarySniffiesKey ?: "s1"
        return accountColors[resolved] ?: AccountPalette.defaultId(resolved)
    }

    fun accountColor(key: String?): Color = AccountPalette.color(accountColorKey(key))

    fun setAccountColor(key: String, colorId: String) {
        val ok = AccountPalette.all.any { it.id == colorId } ||
            (AccountPalette.isCustom(colorId) && colorId.length == 7 && colorId.drop(1).all { it.isDigit() || it.lowercaseChar() in 'a'..'f' })
        if (!ok) return
        accountColors = accountColors + (key to colorId)
        val o = JSONObject()
        for ((k, v) in accountColors) o.put(k, v)
        prefs.edit().putString(COLORS_KEY, o.toString()).apply()
    }

    private fun loadAccountColors(): Map<String, String> {
        val out = HashMap<String, String>()
        val raw = prefs.getString(COLORS_KEY, null) ?: return out
        try {
            val o = JSONObject(raw)
            for (k in o.keys()) out[k] = o.str(k) ?: continue
        } catch (e: Exception) {
            // Ignore unreadable saved colors.
        }
        return out
    }

    /** Short account name for labels: email local part or "Anon". */
    fun accountShortName(key: String?): String {
        if (key == "anon") return "Anon"
        val email = sniffiesAccounts.firstOrNull { it.key == key }?.email ?: return "Account"
        return email.substringBefore('@').ifEmpty { email }
    }

    var sniffiesEmail by mutableStateOf<String?>(null)
        private set
    var grindrEmail by mutableStateOf(grindr.email?.takeIf { grindr.signedIn })

    // Blocked pairs screen
    var blockedPairs by mutableStateOf<List<BlockedPairProfile>>(emptyList())
        private set
    var blockedPairsLoading by mutableStateOf(false)
        private set
    var blockedPairsWarning by mutableStateOf<String?>(null)
        private set
    /** Sort choice for Nearby, kept between launches. */
    var nearbySort by mutableStateOf(ProfileSort.parse(prefs.getString("nearbySort", null), ProfileSort.Distance))
        private set

    /** Sort choice for the Harem, kept between launches. */
    var haremSort by mutableStateOf(ProfileSort.parse(prefs.getString("haremSort", null), ProfileSort.Saved))
        private set

    fun updateNearbySort(sort: ProfileSort) {
        nearbySort = sort
        prefs.edit().putString("nearbySort", sort.name).apply()
    }

    fun updateHaremSort(sort: ProfileSort) {
        haremSort = sort
        prefs.edit().putString("haremSort", sort.name).apply()
    }

    /** When the last chat with this person happened, for the "Recent chat" order. */
    fun lastChatAt(source: Source, userId: String): Long? =
        conversations.filter { it.source == source && it.userId == userId }.mapNotNull { it.lastAt }.maxOrNull()

    /** A card for a saved Harem profile, so it can open the live profile inside the app. */
    fun cardForHarem(item: HaremProfile): Card {
        if (item.source == Source.sniffies) return cardForSniffiesId(item.userId)
        conversations.firstOrNull { it.source == Source.grindr && it.userId == item.userId }?.let { return cardFor(it) }
        cards.firstOrNull { it.source == Source.grindr && it.id == item.userId }?.let { return it }
        return Card(
            id = item.userId, source = Source.grindr, name = item.name, age = item.age,
            distanceMiles = item.distanceMiles, online = item.online, photo = emptyList(), blurb = item.blurb,
            conversationId = null, unread = 0, accountKey = "grindr",
        )
    }

    /** A card for a profile reference (link or id) that the user searched for. */
    fun cardForRef(ref: ProfileRef): Card {
        if (ref.source == Source.sniffies) return cardForSniffiesId(ref.userId)
        conversations.firstOrNull { it.source == Source.grindr && it.userId == ref.userId }?.let { return cardFor(it) }
        cards.firstOrNull { it.source == Source.grindr && it.id == ref.userId }?.let { return it }
        harem.firstOrNull { it.source == Source.grindr && it.userId == ref.userId }?.let { return cardForHarem(it) }
        return Card(
            id = ref.userId, source = Source.grindr, name = "", age = null, distanceMiles = null, online = false,
            photo = emptyList(), blurb = "", conversationId = null, unread = 0, accountKey = "grindr",
        )
    }

    var cards by mutableStateOf<List<Card>>(emptyList())
    var conversations by mutableStateOf<List<Conversation>>(emptyList())
    private val inboxPinsKey = "localInboxPins.v1"
    var inboxPins by mutableStateOf(prefs.getStringSet(inboxPinsKey, emptySet()).orEmpty().toSet())
        private set
    // Main-dispatcher generation; switching away and back still invalidates an old pass.
    var sniffiesInboxGeneration by mutableStateOf(0L)
        private set
    private var fetchedInboxAccounts by mutableStateOf<Map<String, String>>(emptyMap())
    var gridWarnings by mutableStateOf<List<String>>(emptyList())
    var chatWarnings by mutableStateOf<List<String>>(emptyList())
    var loadingGrid by mutableStateOf(false)
    var loadingChats by mutableStateOf(false)
    var gridLoadedOnce by mutableStateOf(false)
    var updatingLocation by mutableStateOf(false)
    var notice by mutableStateOf<String?>(null)

    var communityPosts by mutableStateOf<List<CommunityPost>>(emptyList())
    var communityWarnings by mutableStateOf<List<String>>(emptyList())
    var loadingCommunity by mutableStateOf(false)

    var places by mutableStateOf<List<Place>>(emptyList())
    var placeWarnings by mutableStateOf<List<String>>(emptyList())
    var loadingPlaces by mutableStateOf(false)

    var grindrViews by mutableStateOf<GrindrViews?>(null)
    var loadingViews by mutableStateOf(false)
    var viewsWarning by mutableStateOf<String?>(null)
    private var rawViews: GrindrViews? = null
    private var viewsFetchedAt: Long = 0L

    // Grindr Right Now and shared albums
    var rightNowPost by mutableStateOf<RightNowPost?>(null)
        private set
    var rightNowRemaining by mutableStateOf<Int?>(null)
        private set
    var rightNowBusy by mutableStateOf(false)
        private set
    var sharedAlbums by mutableStateOf<List<SharedAlbum>>(emptyList())
        private set
    var loadingAlbums by mutableStateOf(false)
        private set

    var harem by mutableStateOf<List<HaremProfile>>(emptyList())
        private set

    var filters by mutableStateOf(GridFilters.fromJson(prefs.getString("gridFilters", null)))
        private set
    private var grindrFilterKey = filters.grindrKey
    private var filterJob: kotlinx.coroutines.Job? = null

    // Settings
    var privacyMode by mutableStateOf(prefs.getBoolean("privacyMode", false))
        private set
    var networkLogos by mutableStateOf(prefs.getBoolean("networkLogos", true))
        private set
    var backgroundActive by mutableStateOf(prefs.getBoolean("backgroundActive", true))
        private set
    var widgetTheme by mutableStateOf(prefs.getString("widgetTheme", "cyan") ?: "cyan")
        private set
    var barkEnabled by mutableStateOf(prefs.getBoolean("barkEnabled", true))
        private set
    var barkShowPreview by mutableStateOf(prefs.getBoolean("barkShowPreview", true))
        private set
    var barkKey by mutableStateOf(prefs.getString("barkKey", "") ?: "")
        private set
    var barkServer by mutableStateOf(prefs.getString("barkServer", "") ?: "")
        private set
    var awayEnabled by mutableStateOf(prefs.getBoolean("awayEnabled", false))
        private set
    var individualAIEnabled by mutableStateOf(prefs.getBoolean("individualAIEnabled", false))
        private set
    /** Conversation ids with their own AI auto-reply switch turned on. */
    var individualChats by mutableStateOf(prefs.getStringSet("individualAIOn", emptySet())?.toSet() ?: emptySet())
        private set
    var awayProvider by mutableStateOf(
        runCatching { AwayProvider.valueOf(prefs.getString("awayProvider", "auto") ?: "auto") }.getOrDefault(AwayProvider.auto),
    )
        private set
    var awayPrompt by mutableStateOf(prefs.getString("awayPrompt", "") ?: "")
        private set
    var awayModel by mutableStateOf(prefs.getString("awayModel", "") ?: "")
        private set
    var awayBase by mutableStateOf(prefs.getString("awayBase", "") ?: "")
        private set
    var awayKey by mutableStateOf(prefs.getString("awayKey", "") ?: "")
        private set

    var locationMode by mutableStateOf(
        runCatching { LocationMode.valueOf(prefs.getString("locationMode", "home") ?: "home") }.getOrDefault(LocationMode.home),
    )
        private set
    var livePoint by mutableStateOf(
        run {
            if (prefs.contains("liveLat") && prefs.contains("liveLng")) {
                LatLng(prefs.getFloat("liveLat", 0f).toDouble(), prefs.getFloat("liveLng", 0f).toDouble())
            } else {
                null
            }
        },
    )
        private set

    private var gridAgain = false
    private var awayInFlight = HashSet<String>()

    init {
        if (prefs.getBoolean("anonymousMode", false) && !sniffiesAnon.signedIn) {
            prefs.edit().putBoolean("anonymousMode", false).apply()
        }
        anonymousMode = prefs.getBoolean("anonymousMode", false) && sniffiesAnon.signedIn
        accountColors = loadAccountColors()
        syncAccounts()
        loadHarem()
        loadDefaultPhotos()
        incomingPhotos = loadIncomingPhotos()
        WidgetSync.sync(appContext, this)
    }

    private fun save(key: String, value: String?) {
        prefs.edit().apply {
            if (value == null) remove(key) else putString(key, value)
        }.apply()
    }

    val signedInAnywhere: Boolean get() = sniffiesEmail != null || grindrEmail != null
    val unreadTotal: Int get() = conversations.sumOf { it.unread }
    val visibleCards: List<Card> get() = cards.filter { filters.matches(it) }
    val hasAIKey: Boolean get() = awayKey.trim().isNotEmpty()

    private fun syncAccounts() {
        sniffiesAccounts = sniffiesClients.mapIndexedNotNull { index, client ->
            if (!client.signedIn) return@mapIndexedNotNull null
            SniffiesAccountInfo(
                key = "s${index + 1}",
                email = client.email ?: "Sniffies account ${index + 1}",
                premium = client.isPremium,
            )
        }
        sniffiesEmail = when {
            anonymousMode && sniffiesAnon.signedIn -> ANONYMOUS_EMAIL
            else -> sniffiesAccounts.firstOrNull()?.email
        }
        grindrEmail = if (grindr.signedIn) grindr.email else null
    }

    private fun regularInboxAccount(conversation: Conversation): String? = when (conversation.source) {
        Source.sniffies -> {
            if (conversation.accountKey.isEmpty() || conversation.accountKey == "anon") null
            else sniffiesClientForKey(conversation.accountKey)?.inboxAccountId
        }
        Source.grindr -> grindr.profileId.takeIf { grindrEmail != null && grindr.signedIn && it.isNotEmpty() }
    }

    private fun inboxAccountKey(conversation: Conversation): String =
        if (conversation.source == Source.grindr) "grindr" else conversation.accountKey

    fun inboxPinKey(conversation: Conversation): String? {
        val accountKey = inboxAccountKey(conversation)
        if (accountKey.isEmpty()) return null
        val account = regularInboxAccount(conversation) ?: return null
        if (fetchedInboxAccounts[accountKey] != account || conversation.conversationId.isEmpty()) return null
        return "${conversation.source.name}:$accountKey:${account.toByteArray(Charsets.UTF_8).size}:$account${conversation.conversationId}"
    }

    fun setInboxPinned(pinned: Boolean, conversation: Conversation, expectedKey: String) {
        if (inboxPinKey(conversation) != expectedKey || conversations.none {
                it.source == conversation.source && it.conversationId == conversation.conversationId &&
                    it.accountKey == conversation.accountKey
            }) return
        inboxPins = if (pinned) inboxPins + expectedKey else inboxPins - expectedKey
        prefs.edit().putStringSet(inboxPinsKey, inboxPins).apply()
    }

    /** A call that came back 401 means that one account's session is gone. */
    private fun noteAuthFailure(error: Throwable, source: Source, client: SniffiesClient? = null) {
        if (error !is ApiError || error.status != 401) return
        if (source == Source.grindr) {
            grindr.logout()
            syncAccounts()
            return
        }
        val failed = client ?: sniffies
        if (failed === sniffiesAnon) {
            // The burner ended. Keep the linked main accounts.
            val was = anonymousMode
            anonymousMode = false
            prefs.edit().putBoolean("anonymousMode", false).apply()
            invalidateSniffiesInbox()
            sniffiesAnon.logout()
            syncAccounts()
            if (was) notice = "The anonymous session ended."
            return
        }
        val slot = sniffiesClients.indexOf(failed)
        if (slot < 0) return
        val mail = failed.email
        invalidateSniffiesInbox()
        failed.logout()
        syncAccounts()
        if (mail != null) notice = "Sniffies signed out $mail. Add it again when you can."
    }

    // MARK: Settings

    fun updatePrivacyMode(on: Boolean) {
        privacyMode = on
        prefs.edit().putBoolean("privacyMode", on).apply()
    }

    fun updateBarkEnabled(on: Boolean) {
        barkEnabled = on
        prefs.edit().putBoolean("barkEnabled", on).apply()
    }

    fun updateBarkShowPreview(on: Boolean) {
        barkShowPreview = on
        prefs.edit().putBoolean("barkShowPreview", on).apply()
    }

    fun updateNetworkLogos(on: Boolean) {
        networkLogos = on
        prefs.edit().putBoolean("networkLogos", on).apply()
        WidgetSync.sync(appContext, this)
    }

    fun updateBackgroundActive(on: Boolean) {
        backgroundActive = on
        prefs.edit().putBoolean("backgroundActive", on).apply()
    }

    fun updateWidgetTheme(theme: String) {
        widgetTheme = theme
        prefs.edit().putString("widgetTheme", theme).apply()
        WidgetSync.sync(appContext, this)
    }

    fun updateBarkKey(value: String) {
        barkKey = value
        prefs.edit().putString("barkKey", value).apply()
    }

    fun updateBarkServer(value: String) {
        barkServer = value
        prefs.edit().putString("barkServer", value).apply()
    }

    fun updateAwayEnabled(on: Boolean) {
        awayEnabled = on
        prefs.edit().putBoolean("awayEnabled", on).apply()
        if (on) armAway() else disarmAway()
    }

    fun updateIndividualAIEnabled(on: Boolean) {
        individualAIEnabled = on
        prefs.edit().putBoolean("individualAIEnabled", on).apply()
        if (on) rearmIndividualAI()
    }

    fun updateAwayProvider(provider: AwayProvider) {
        awayProvider = provider
        prefs.edit().putString("awayProvider", provider.name).apply()
    }

    fun updateAwayKey(value: String) {
        awayKey = value.trim()
        prefs.edit().putString("awayKey", awayKey).apply()
    }

    fun updateAwayPrompt(value: String) {
        awayPrompt = value
        prefs.edit().putString("awayPrompt", value).apply()
    }

    fun updateAwayModel(value: String) {
        awayModel = value
        prefs.edit().putString("awayModel", value).apply()
    }

    fun updateAwayBase(value: String) {
        awayBase = value
        prefs.edit().putString("awayBase", value).apply()
    }

    // MARK: Filters

    fun updateFilters(new: GridFilters) {
        val old = filters
        if (new == old) return
        val updated = new.withKey()
        filters = updated
        prefs.edit().putString("gridFilters", updated.toJson().toString()).apply()
        if (updated.grindrKey != grindrFilterKey && grindrEmail != null) {
            filterJob?.cancel()
            filterJob = scope.launch {
                delay(600)
                refreshGrid()
            }
        }
    }

    fun resetFilters() = updateFilters(GridFilters())

    // MARK: Accounts

    /** Add a Sniffies account to the first free slot. Returns its key ("s1".."s7"). */
    suspend fun signInSniffies(email: String, password: String): String {
        val clean = email.trim().lowercase()
        if (clean.isNotEmpty() && sniffiesAccounts.any { it.email.lowercase() == clean }) {
            throw ApiError(400, "That Sniffies account is already linked.")
        }
        val index = sniffiesClients.indexOfFirst { !it.signedIn }
        if (index < 0) throw ApiError(400, "You can link up to 7 Sniffies accounts.")
        invalidateSniffiesInbox()
        sniffiesClients[index].login(email, password)
        invalidateSniffiesInbox()
        syncAccounts()
        refreshAll()
        return "s${index + 1}"
    }

    suspend fun signIn(source: Source, email: String, password: String) {
        when (source) {
            Source.sniffies -> signInSniffies(email, password)
            Source.grindr -> {
                grindr.login(email, password)
                syncAccounts()
                if (locationMode != LocationMode.home) {
                    livePoint?.let { point ->
                        try { moveGrindr(point.lat, point.lng) } catch (e: Exception) { /* best effort */ }
                    }
                }
                refreshAll()
            }
        }
    }

    suspend fun sendGrindrCode(countryCode: String, phoneNumber: String): String =
        grindr.sendVerificationCode(countryCode, phoneNumber)

    suspend fun verifyGrindrCode(countryCode: String, phoneNumber: String, code: String) {
        grindr.verifyCode(countryCode, phoneNumber, code)
        syncAccounts()
        refreshAll()
    }

    fun cancelGrindrVerification() {
        grindr.clearVerification()
    }

    /** Finish a Sniffies sign-in with cookies from the in-app browser and link it. */
    suspend fun signInSniffiesWithCookies(cookies: Map<String, String>, email: String) {
        val clean = email.trim().lowercase()
        if (clean.isNotEmpty() && sniffiesAccounts.any { it.email.lowercase() == clean }) {
            throw ApiError(400, "That Sniffies account is already linked.")
        }
        val index = sniffiesClients.indexOfFirst { !it.signedIn }
        if (index < 0) throw ApiError(400, "You can link up to 7 Sniffies accounts.")
        invalidateSniffiesInbox()
        sniffiesClients[index].loginWithCookies(cookies, email)
        invalidateSniffiesInbox()
        syncAccounts()
        refreshAll()
    }

    // MARK: Anonymous mode

    /** Save the anonymous burner from the browser setup. Does not summon it by itself. */
    suspend fun saveAnonymousBurner(cookies: Map<String, String>) {
        // Ask Sniffies first, with a throwaway session, so a burner caught before its captcha
        // is never stored and never used by the saved anonymous client.
        SniffiesClient(null) { }.verifyAnonymousCookies(cookies)
        if (anonymousMode) invalidateSniffiesInbox()
        sniffiesAnon.loginWithCookies(cookies, ANONYMOUS_EMAIL)
        if (anonymousMode) invalidateSniffiesInbox()
        if (!sniffiesAnon.signedIn) throw ApiError(502, "Sniffies did not accept the anonymous burner.")
        syncAccounts()
    }

    /** Summon the anonymous profile alongside the linked accounts. */
    suspend fun enableAnonymousMode() {
        if (!sniffiesAnon.signedIn) throw ApiError(400, "Create the anonymous burner first.")
        if (anonymousMode) return
        anonymousMode = true
        prefs.edit().putBoolean("anonymousMode", true).apply()
        invalidateSniffiesInbox()
        syncAccounts()
        refreshAll()
    }

    /** Save the burner from the browser, then summon it. */
    suspend fun enableAnonymousWithCookies(cookies: Map<String, String>) {
        saveAnonymousBurner(cookies)
        enableAnonymousMode()
    }

    /** Terminate the anonymous profile and delete the burner. Messages in it are lost. */
    suspend fun disableAnonymousMode() {
        val wasOn = anonymousMode
        anonymousMode = false
        prefs.edit().putBoolean("anonymousMode", false).apply()
        clearSniffiesData()
        sniffiesAnon.endSession()
        syncAccounts()
        if (wasOn && signedInAnywhere) refreshAll()
    }

    /** Delete the burner without changing Anonymous mode (used if it is no longer needed). */
    suspend fun forgetAnonymousBurner() {
        if (anonymousMode) {
            disableAnonymousMode()
            return
        }
        sniffiesAnon.endSession()
        syncAccounts()
    }

    private fun invalidateSniffiesInbox() {
        sniffiesInboxGeneration++
        communityPosts = emptyList()
        communityWarnings = emptyList()
        fetchedInboxAccounts = fetchedInboxAccounts.filterKeys { it == "grindr" }
        conversations = conversations.filter { it.source != Source.sniffies }
        chatWarnings = chatWarnings.filterNot { it.startsWith("Sniffies") }
    }

    private fun clearSniffiesData() {
        invalidateSniffiesInbox()
        cards = cards.filter { it.source != Source.sniffies }
        gridWarnings = emptyList()
        chatWarnings = emptyList()
        places = emptyList()
        placeWarnings = emptyList()
        communityPosts = emptyList()
        communityWarnings = emptyList()
        gridLoadedOnce = false
        blockedPairs = emptyList()
        blockedPairsWarning = null
        blockedPairsLoading = false
        WidgetSync.sync(appContext, this)
    }

    // MARK: Blocked pairs

    /**
     * Blocked pairs from every linked Sniffies account. Profile info is tried with the
     * anonymous profile first, then each linked account that can still see the person.
     */
    suspend fun loadBlockedPairs() {
        val accounts = activeSniffiesAccounts().filter { !it.first.isAnon }
        if (accounts.isEmpty()) {
            blockedPairs = emptyList()
            blockedPairsWarning = "Sign in to your Sniffies account to see blocked pairs."
            return
        }
        if (blockedPairsLoading) return
        blockedPairsLoading = true
        blockedPairsWarning = null
        try {
            val ids = LinkedHashSet<String>()
            var blockedFailures = 0
            for ((_, client) in accounts) {
                try {
                    ids += client.blockedUserIds()
                } catch (e: Exception) {
                    blockedFailures++
                    if (e is ApiError && e.status == 401) noteAuthFailure(e, Source.sniffies, client)
                }
            }
            if (ids.isEmpty()) {
                blockedPairs = emptyList()
                if (blockedFailures == accounts.size) blockedPairsWarning = "Could not load blocked pairs."
                return
            }
            val candidates = ArrayList<Pair<String, SniffiesClient>>()
            if (sniffiesAnon.signedIn) candidates.add("anon" to sniffiesAnon)
            for ((info, client) in activeSniffiesAccounts()) {
                if (!info.isAnon) candidates.add(info.key to client)
            }
            val gate = Semaphore(3)
            val results = coroutineScope {
                ids.map { id ->
                    async {
                        gate.withPermit {
                            var found: BlockedPairProfile? = null
                            var lastError: String? = null
                            for ((key, client) in candidates) {
                                try {
                                    found = BlockedPairProfile(id, client.profile(id, null), null, key)
                                    break
                                } catch (e: Exception) {
                                    lastError = e.message ?: "Could not load this profile."
                                    if (e is ApiError && e.status == 401) noteAuthFailure(e, Source.sniffies, client)
                                }
                            }
                            found ?: BlockedPairProfile(id, null, lastError ?: "No linked account can see this profile.")
                        }
                    }
                }.map { it.await() }
            }
            blockedPairs = results
            if (results.any { it.profile == null }) {
                blockedPairsWarning = "Some blocked profiles could not be loaded."
            }
        } catch (e: Exception) {
            blockedPairsWarning = e.message ?: "Could not load blocked pairs."
            if (e is ApiError) noteAuthFailure(e, Source.sniffies)
        } finally {
            blockedPairsLoading = false
        }
    }

    suspend fun signOut(source: Source) {
        when (source) {
            Source.grindr -> {
                grindr.logout()
                syncAccounts()
                cards = cards.filter { it.source != source }
                conversations = conversations.filter { it.source != source }
                rawViews = null
                grindrViews = null
                viewsWarning = null
                viewsFetchedAt = 0L
                rightNowPost = null
                rightNowRemaining = null
                sharedAlbums = emptyList()
                WidgetSync.sync(appContext, this)
            }
            Source.sniffies -> {
                if (anonymousMode) disableAnonymousMode()
                invalidateSniffiesInbox()
                for (client in sniffiesClients) if (client.signedIn) client.logout()
                syncAccounts()
                cards = cards.filter { it.source != Source.sniffies }
                places = emptyList()
                communityPosts = emptyList()
                WidgetSync.sync(appContext, this)
            }
        }
    }

    /** Sign out one linked Sniffies account ("s1".."s7") or terminate the anon profile ("anon"). */
    suspend fun signOutSniffies(key: String) {
        if (key == "anon") {
            disableAnonymousMode()
            return
        }
        val slot = key.removePrefix("s").toIntOrNull() ?: return
        val client = sniffiesClients.getOrNull(slot - 1) ?: return
        invalidateSniffiesInbox()
        client.logout()
        syncAccounts()
        cards = cards.filter { it.source != Source.sniffies }
        places = emptyList()
        communityPosts = emptyList()
        if (signedInAnywhere) refreshAll() else gridLoadedOnce = false
        WidgetSync.sync(appContext, this)
    }

    // MARK: Location

    private fun gridPoint(): LatLng? {
        if (locationMode != LocationMode.home) livePoint?.let { return it }
        return activeSniffies.homeCoords
    }

    private fun grindrGeohash(): String {
        val point = gridPoint()
        if (point != null) {
            if (activeSniffies.country == "GB" || Geohash.inUK(point.lat, point.lng)) {
                throw ApiError(400, "Grindr locks accounts when a location is set in the UK, so those profiles stay off this grid.")
            }
            return Geohash.encode(point.lat, point.lng)
        }
        grindr.savedGeohash?.let { return it }
        throw ApiError(400, "Turn on Live location so Grindr knows where you are.")
    }

    private suspend fun moveGrindr(lat: Double, lng: Double): String? {
        if (!grindr.signedIn) return null
        if (activeSniffies.country == "GB" || Geohash.inUK(lat, lng)) {
            return "Grindr locks accounts when a location is set in the UK, so Grindr stays where it was."
        }
        grindr.moveAccount(Geohash.encode(lat, lng))
        return null
    }

    /** Move every linked Sniffies account (and the anon profile when summoned). */
    private suspend fun moveSniffiesAccounts(lat: Double, lng: Double): String? {
        val warnings = ArrayList<String>()
        for ((info, client) in activeSniffiesAccounts()) {
            try {
                client.moveAccount(lat, lng)
            } catch (e: Exception) {
                if (e is ApiError && e.status == 401) noteAuthFailure(e, Source.sniffies, client)
                else warnings.add("${info.email}: ${e.message}")
            }
        }
        return warnings.firstOrNull()
    }

    /** Move all accounts to a point and centre the grid there. */
    suspend fun usePoint(lat: Double, lng: Double, mode: LocationMode) {
        if (lat !in -90.0..90.0 || lng !in -180.0..180.0) {
            notice = "That point is not on the map."
            return
        }
        updatingLocation = true
        try {
            val sniffiesWarning = moveSniffiesAccounts(lat, lng)
            val grindrWarning = try { moveGrindr(lat, lng) } catch (e: Exception) {
                if (e is ApiError && e.status == 401) noteAuthFailure(e, Source.grindr)
                "Grindr: ${e.message}"
            }
            livePoint = LatLng(lat, lng)
            locationMode = mode
            prefs.edit()
                .putString("locationMode", mode.name)
                .putFloat("liveLat", lat.toFloat())
                .putFloat("liveLng", lng.toFloat())
                .apply()
            notice = listOfNotNull(sniffiesWarning, grindrWarning).joinToString(" ").ifEmpty { null }
            syncAccounts()
            refreshGrid()
        } catch (e: Exception) {
            notice = e.message
        } finally {
            updatingLocation = false
        }
    }

    /** Use a point chosen on the map; throws ApiError on failure. */
    suspend fun usePinnedLocation(lat: Double, lng: Double) {
        if (lat !in -90.0..90.0 || lng !in -180.0..180.0) throw ApiError(400, "That point is not on the map.")
        updatingLocation = true
        try {
            val sniffiesWarning = moveSniffiesAccounts(lat, lng)
            val grindrWarning = try { moveGrindr(lat, lng) } catch (e: Exception) {
                if (e is ApiError && e.status == 401) noteAuthFailure(e, Source.grindr)
                "Grindr: ${e.message}"
            }
            livePoint = LatLng(lat, lng)
            locationMode = LocationMode.pin
            prefs.edit()
                .putString("locationMode", LocationMode.pin.name)
                .putFloat("liveLat", lat.toFloat())
                .putFloat("liveLng", lng.toFloat())
                .apply()
            notice = listOfNotNull(sniffiesWarning, grindrWarning).joinToString(" ").ifEmpty { null }
            syncAccounts()
            refreshGrid()
        } finally {
            updatingLocation = false
        }
    }

    /** Where the map should open: the current point, else the account location. */
    suspend fun mapStart(): LatLng? {
        gridPoint()?.let { return it }
        return activeSniffies.homeCoords
    }

    /** Go back to the Sniffies account's own location. */
    suspend fun useHomeLocation() {
        locationMode = LocationMode.home
        livePoint = null
        prefs.edit().remove("locationMode").remove("liveLat").remove("liveLng").apply()
        activeSniffies.homeCoords?.let { home ->
            notice = try { moveGrindr(home.lat, home.lng) } catch (e: Exception) { null }
        }
        refreshGrid()
    }

    // MARK: Grid and chats

    suspend fun refreshAll() {
        val grid = scope.async { refreshGridSuspend() }
        val chats = scope.async { refreshChatsSuspend() }
        grid.await()
        chats.await()
        refreshGrindrViews()
    }

    /** One inbox pass, for the background keeper service. */
    suspend fun pollInboxNow() {
        refreshChatsSuspend()
    }

    fun refreshGrid() {
        scope.launch { refreshGridSuspend() }
    }

    fun refreshChats() {
        scope.launch { refreshChatsSuspend() }
    }

    private suspend fun refreshGridSuspend() {
        if (!signedInAnywhere) return
        if (loadingGrid) {
            gridAgain = true
            return
        }
        var again = true
        while (again) {
            gridAgain = false
            loadGrid()
            again = gridAgain
        }
    }

    private suspend fun loadGrid() {
        loadingGrid = true
        val previous = cards
        try {
            val warnings = ArrayList<String>()
            val point = gridPoint()
            val fresh = ArrayList<Card>()
            val fallback = ArrayList<Card>()
            val accounts = activeSniffiesAccounts()
            for ((info, client) in accounts) {
                try {
                    fresh += client.grid(point).map { applyIncomingPhoto(it.copy(accountKey = info.key)) }
                } catch (e: Exception) {
                    warnings += "Sniffies (${info.email}): ${e.message}"
                    noteAuthFailure(e, Source.sniffies, client)
                    fallback += previous.filter { it.source == Source.sniffies && it.accountKey == info.key }
                }
            }
            val merged = LinkedHashMap<String, Card>()
            for (card in fresh + fallback) {
                val have = merged[card.id]
                if (have == null || (have.photo.isEmpty() && card.photo.isNotEmpty())) merged[card.id] = card
            }
            // Every Sniffies account failed: keep the last grid instead of clearing it.
            if (accounts.isNotEmpty() && fresh.isEmpty() && merged.isEmpty()) {
                for (card in previous.filter { it.source == Source.sniffies }) merged.putIfAbsent(card.id, card)
            }
            if (grindr.signedIn) {
                val wanted = filters
                try {
                    val got = grindr.grid(grindrGeohash(), wanted).map { applyIncomingPhoto(it.copy(accountKey = "grindr")) }
                    grindrFilterKey = wanted.grindrKey
                    for (card in got) merged.putIfAbsent(card.id, card)
                } catch (e: Exception) {
                    warnings += "Grindr: ${e.message}"
                    noteAuthFailure(e, Source.grindr)
                    for (card in previous.filter { it.source == Source.grindr }) merged.putIfAbsent(card.id, card)
                }
            }
            cards = merged.values.sortedBy { it.distanceMiles ?: Double.POSITIVE_INFINITY }
            gridWarnings = warnings
            regrindViews()
        } finally {
            loadingGrid = false
            gridLoadedOnce = true
            WidgetSync.sync(appContext, this)
        }
    }

    private suspend fun refreshChatsSuspend() {
        if (!signedInAnywhere || loadingChats) return
        loadingChats = true
        try {
            // If a mode switch hit the busy guard, refresh the new session now.
            do {
                val generation = sniffiesInboxGeneration
                loadChats(generation)
            } while (generation != sniffiesInboxGeneration && signedInAnywhere)
        } finally {
            loadingChats = false
        }
    }

    private suspend fun loadChats(generation: Long) {
        val all = ArrayList<Conversation>()
        val warnings = ArrayList<String>()
        val fetchedAccounts = mutableMapOf<String, String>()
        for ((info, client) in activeSniffiesAccounts()) {
            if (generation != sniffiesInboxGeneration) return
            val accountId = client.inboxAccountId
            try {
                val got = client.conversations().map { applyIncomingPhoto(it.copy(accountKey = info.key)) }
                all += got
                if (accountId != null && client.inboxAccountId == accountId) fetchedAccounts[info.key] = accountId
            } catch (e: Exception) {
                if (generation != sniffiesInboxGeneration) return
                warnings += "Sniffies (${info.email}): ${e.message}"
                noteAuthFailure(e, Source.sniffies, client)
            }
        }
        if (generation != sniffiesInboxGeneration) return
        if (grindr.signedIn) {
            val account = grindr.profileId.takeIf { grindrEmail != null && it.isNotEmpty() }
            try {
                all += grindr.conversations().map { applyIncomingPhoto(it.copy(accountKey = "grindr")) }
                if (account != null && grindr.profileId == account) fetchedAccounts["grindr"] = account
            } catch (e: Exception) {
                warnings += "Grindr: ${e.message}"
                noteAuthFailure(e, Source.grindr)
            }
        }
        if (generation != sniffiesInboxGeneration) return
        fetchedInboxAccounts = fetchedAccounts
        all.sortByDescending { it.lastAt ?: Long.MIN_VALUE }
        conversations = all
        chatWarnings = warnings
        regrindViews()
        notifyNewMessages(all, generation)
        checkAway(all, generation)
        if (generation != sniffiesInboxGeneration) return
        WidgetSync.handle(appContext, this, all)
    }

    // MARK: Places and community

    fun refreshPlaces() {
        scope.launch { refreshPlacesSuspend() }
    }

    suspend fun refreshPlacesSuspend() {
        val client = activeSniffies
        if (!client.signedIn) {
            places = emptyList()
            placeWarnings = emptyList()
            return
        }
        if (loadingPlaces) return
        loadingPlaces = true
        try {
            places = client.places(gridPoint())
            placeWarnings = emptyList()
        } catch (e: Exception) {
            placeWarnings = listOf("Sniffies: ${e.message}")
            noteAuthFailure(e, Source.sniffies, client)
        } finally {
            loadingPlaces = false
        }
    }

    fun refreshCommunity() {
        scope.launch { refreshCommunitySuspend() }
    }

    suspend fun refreshCommunitySuspend() {
        val generation = sniffiesInboxGeneration
        val client = communityClient()
        if (!client.signedIn) {
            communityPosts = emptyList()
            communityWarnings = emptyList()
            return
        }
        if (loadingCommunity) return
        loadingCommunity = true
        try {
            val fetched = client.community()
            if (generation != sniffiesInboxGeneration) return
            // Keep the last two hours of posts we already showed too.
            val cutoff = System.currentTimeMillis() - 2 * 60 * 60 * 1000
            val byId = LinkedHashMap<String, CommunityPost>()
            for (post in communityPosts) if ((post.at ?: Long.MIN_VALUE) >= cutoff) byId[post.id] = post
            for (post in fetched) byId[post.id] = post
            communityPosts = byId.values.sortedBy { it.at ?: Long.MIN_VALUE }
            communityWarnings = emptyList()
        } catch (e: Exception) {
            if (generation != sniffiesInboxGeneration) return
            communityWarnings = listOf("Sniffies: ${e.message}")
            noteAuthFailure(e, Source.sniffies, client)
        } finally {
            loadingCommunity = false
        }
    }

    /**
     * The account used for the community chat: the primary account when it is
     * Premium, else the first Premium account, else the primary account.
     * Reading and posting use the same account, so a sent post shows at once.
     */
    val communityAccountKey: String?
        get() {
            val accounts = activeSniffiesAccounts()
            val primaryKey = primarySniffiesKey
            val picked = accounts.firstOrNull { it.first.key == primaryKey && it.first.premium }
                ?: accounts.firstOrNull { it.first.premium }
                ?: accounts.firstOrNull()
            return picked?.first?.key
        }

    private fun communityClient(): SniffiesClient =
        communityAccountKey?.let { sniffiesClientForKey(it) } ?: activeSniffies

    /** The account that posts in the community chat: a Premium linked account. */
    private fun communitySender(): SniffiesClient {
        val accounts = activeSniffiesAccounts()
        val primaryKey = primarySniffiesKey
        val picked = accounts.firstOrNull { it.first.key == primaryKey && it.first.premium }
            ?: accounts.firstOrNull { it.first.premium }
            ?: throw ApiError(403, "Community sending needs a Sniffies Premium account.")
        return picked.second
    }

    suspend fun sendCommunity(text: String, generation: Long) {
        if (generation != sniffiesInboxGeneration) throw ApiError(409, "Sniffies session changed. Reopen this view.")
        communitySender().sendCommunity(text)
        if (generation == sniffiesInboxGeneration) refreshCommunitySuspend()
    }

    suspend fun place(id: String): PlaceDetail = activeSniffies.place(id)

    suspend fun sendPlaceMessage(placeId: String, text: String): PlaceDetail {
        val fresh = activeSniffies.sendPlaceMessage(placeId, text)
        refreshPlaces()
        return fresh
    }

    // MARK: Right Now and albums (Grindr)

    /** True when a Right Now post is up, not hidden or expired. */
    val rightNowActive: Boolean get() = rightNowPost?.active == true

    suspend fun refreshRightNow() {
        if (!grindr.signedIn) {
            rightNowPost = null
            rightNowRemaining = null
            return
        }
        try {
            rightNowPost = grindr.activeRightNowPost()
            rightNowRemaining = grindr.rightNowEntitlements()
        } catch (e: Exception) {
            // Keep the last known post so the card can still offer End post.
        }
    }

    private fun jpegSize(data: ByteArray): Pair<Int, Int>? {
        if (data.isEmpty()) return null
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
        return if (bounds.outWidth > 0 && bounds.outHeight > 0) bounds.outWidth to bounds.outHeight else null
    }

    /** Create or edit your Right Now post. `hosting` adds the purple house emblem. */
    suspend fun saveRightNow(text: String, hosting: Boolean, jpeg: ByteArray?) {
        if (rightNowBusy) return
        rightNowBusy = true
        try {
            var mediaId: Long? = null
            if (jpeg != null && jpeg.isNotEmpty()) {
                val size = jpegSize(jpeg) ?: throw ApiError(400, "That photo couldn't be read.")
                mediaId = grindr.uploadRightNowMedia(jpeg, size.first, size.second).mediaId
            }
            val current = rightNowPost
            if (current != null) {
                grindr.updateRightNowPost(
                    id = current.id,
                    text = text,
                    hosting = hosting,
                    mediaId = mediaId,
                    hidden = if (current.active) null else false,
                )
            } else {
                grindr.createRightNowPost(text, hosting, mediaId)
            }
            refreshRightNow()
        } finally {
            rightNowBusy = false
        }
    }

    suspend fun endRightNow() {
        val current = rightNowPost ?: return
        if (rightNowBusy) return
        rightNowBusy = true
        try {
            grindr.updateRightNowPost(current.id, current.text, current.hosting, null, hidden = true)
            refreshRightNow()
        } finally {
            rightNowBusy = false
        }
    }

    suspend fun setRightNowHosting(hosting: Boolean) {
        val current = rightNowPost ?: return
        if (rightNowBusy) return
        rightNowBusy = true
        try {
            grindr.updateRightNowPost(current.id, current.text, hosting, null)
            refreshRightNow()
        } finally {
            rightNowBusy = false
        }
    }

    /** Refresh the list of albums other people shared with you. */
    suspend fun ownGrindrAlbums(account: String): List<OwnedAlbum> = grindr.ownedAlbums(account)

    suspend fun ownGrindrAlbumPhotos(account: String): List<DrawerPhoto> = grindr.drawerPhotos(account)

    suspend fun createGrindrAlbum(name: String, account: String) = grindr.createOwnedAlbum(name, account)

    suspend fun addGrindrAlbumPhoto(photo: DrawerPhoto, album: OwnedAlbum, account: String) {
        val id = photo.grindrMediaId?.toLongOrNull()?.takeIf { photo.source == Source.grindr }
            ?: throw ApiError(400, "Choose a photo from your Grindr drawer.")
        grindr.addOwnedAlbumPhoto(id, album.id, account)
    }

    suspend fun shareGrindrAlbum(album: OwnedAlbum, target: ChatTarget, expiry: AlbumShareExpiry, account: String) {
        val recipient = target.userId.toLongOrNull()?.takeIf { album.shareable && target.source == Source.grindr }
            ?: throw ApiError(400, "This album cannot be shared in this chat.")
        grindr.shareOwnedAlbum(album.id, recipient, expiry, account)
        refreshChats()
    }

    suspend fun loadAlbums() {
        if (!grindr.signedIn) {
            sharedAlbums = emptyList()
            return
        }
        loadingAlbums = true
        try {
            sharedAlbums = grindr.sharedAlbums()
        } finally {
            loadingAlbums = false
        }
    }

    /** Open a shared album. Falls back to blurred previews when the album is locked. */
    suspend fun openAlbum(item: SharedAlbum): AlbumDetail {
        var album: AlbumDetail? = null
        if (item.viewable) {
            album = try {
                grindr.album(item.albumId)
            } catch (e: ApiError) {
                if (e.status == 403) null else throw e
            }
        }
        if (album != null && album.content.isNotEmpty()) {
            grindr.markAlbumViewed(item.albumId)
            return album
        }
        val preview = grindr.paywallAlbum(item.albumId, item.ownerId)
        if (preview != null && preview.content.isNotEmpty()) return preview
        throw ApiError(404, "This album is locked or has expired.")
    }

    // MARK: Views (Viewed Me)

    /** Refresh button in the views screen. */
    fun refreshViews() {
        scope.launch { refreshGrindrViews(force = true) }
    }

    /** Load Grindr's Recent Views list. Cached for 30 seconds unless forced. */
    suspend fun refreshGrindrViews(force: Boolean = false) {
        if (!grindr.signedIn) {
            rawViews = null
            grindrViews = null
            viewsWarning = null
            viewsFetchedAt = 0L
            return
        }
        if (!force && rawViews != null && System.currentTimeMillis() - viewsFetchedAt < 30_000) {
            regrindViews()
            return
        }
        if (loadingViews) {
            for (i in 0 until 40) {
                if (!loadingViews) break
                delay(150)
            }
            regrindViews()
            return
        }
        loadingViews = true
        try {
            rawViews = grindr.views()
            viewsFetchedAt = System.currentTimeMillis()
            viewsWarning = null
            regrindViews()
        } catch (e: Exception) {
            viewsWarning = e.message ?: "Could not load recent views."
            noteAuthFailure(e, Source.grindr)
        } finally {
            loadingViews = false
            WidgetSync.sync(appContext, this)
        }
    }

    /** Re-run matching when the grid or chats change. */
    private fun regrindViews() {
        val raw = rawViews ?: return
        grindrViews = matchedViews(raw)
    }

    /** Match locked viewers to Grindr profiles already loaded in the grid or chats. */
    private fun matchedViews(views: GrindrViews): GrindrViews {
        if (views.locked.isEmpty()) return views
        val byHash = HashMap<String, Card>()
        val byId = HashMap<String, Card>()
        val chatCards = conversations.filter { it.source == Source.grindr }.map { cardFor(it) }
        val known = cards.filter { it.source == Source.grindr } + chatCards
        for (card in known) {
            byId[card.id] = card
            for (url in card.photo) {
                val hash = url.substringAfterLast('/')
                if (hash.isNotEmpty() && !byHash.containsKey(hash)) byHash[hash] = card
            }
        }
        if (byHash.isEmpty() && byId.isEmpty()) return views
        val unlocked = views.unlocked.toMutableList()
        val stillLocked = ArrayList<ViewCard>()
        for (viewer in views.locked) {
            val card = (viewer.photoHash?.let { byHash[it] })
                ?: if (viewer.id.startsWith("g:")) byId[viewer.id] else null
            if (card == null) {
                stillLocked.add(viewer)
                continue
            }
            unlocked.add(
                ViewCard(
                    id = card.id,
                    locked = false,
                    name = card.name,
                    photo = if (viewer.photo.isEmpty()) card.photo else viewer.photo,
                    distanceMiles = card.distanceMiles ?: viewer.distanceMiles,
                    online = card.online,
                    viewedAt = viewer.viewedAt,
                    viewedCount = viewer.viewedCount,
                    secret = viewer.secret,
                    age = card.age,
                    photoHash = viewer.photoHash,
                    matched = true,
                ),
            )
        }
        return GrindrViews(views.total, unlocked, stillLocked)
    }

    // MARK: Away messages

    private fun armAway() {
        prefs.edit()
            .putString("awayStart", (System.currentTimeMillis() / 1000.0).toString())
            .remove("awayHandled")
            .remove("awayStamps")
            .apply()
    }

    private fun disarmAway() {
        prefs.edit().remove("awayStart").remove("awayHandled").remove("awayStamps").apply()
    }

    private fun awaySettings(enabledOnly: Boolean = true): AwaySettings? {
        if (enabledOnly && !awayEnabled) return null
        val key = awayKey.trim()
        if (key.isEmpty()) return null
        return AwaySettings(
            key = key,
            provider = awayProvider,
            model = awayModel.trim(),
            customBase = awayBase.trim(),
            prompt = awayPrompt.trim(),
        )
    }

    private fun awayStart(): Long? {
        if (awaySettings() == null) return null
        val raw = prefs.getString("awayStart", null) ?: run {
            // First check after turning away mode on: start now, never answer old mail.
            prefs.edit()
                .putString("awayStart", (System.currentTimeMillis() / 1000.0).toString())
                .remove("awayHandled")
                .remove("awayStamps")
                .apply()
            return null
        }
        return (raw.toDoubleOrNull() ?: return null).let { (it * 1000).toLong() }
    }

    suspend fun testAway() {
        val settings = awaySettings(enabledOnly = false)
        if (settings == null) {
            notice = "Add your AI API key first."
            return
        }
        try {
            val reply = AwayAI.reply(listOf(AwayTurn("user", "Hello")), settings)
            notice = "AI reply works: $reply"
        } catch (e: Exception) {
            notice = "AI reply failed: ${e.message}"
        }
    }

    // MARK: Individual AI toggle

    /** True when this chat's own AI switch is on. The individual master
     *  switch only shows the per-chat switches; this remembers each one. */
    fun isIndividualAI(conversationId: String?): Boolean {
        if (conversationId == null) return false
        return individualChats.contains(conversationId)
    }

    /** Turn the per-chat AI switch on or off for one conversation. */
    fun toggleIndividualAI(conversationId: String) {
        val on = individualChats.toMutableSet()
        val starts = loadMap("individualAIStart")
        val handled = loadMap("awayHandled")
        if (on.contains(conversationId)) {
            on.remove(conversationId)
            starts.remove(conversationId)
        } else {
            on.add(conversationId)
            // Start from now: do not answer old mail in this chat.
            starts[conversationId] = (System.currentTimeMillis() / 1000.0).toString()
            handled.remove(conversationId)
        }
        individualChats = on
        prefs.edit().putStringSet("individualAIOn", HashSet(on)).apply()
        saveMap("individualAIStart", starts)
        saveMap("awayHandled", handled)
    }

    /** Restart the clock for every per-chat AI switch when the individual
     *  master switch is turned on. Old messages stay unanswered. */
    fun rearmIndividualAI() {
        val now = (System.currentTimeMillis() / 1000.0).toString()
        val starts = loadMap("individualAIStart")
        val handled = loadMap("awayHandled")
        for (id in individualChats) {
            starts[id] = now
            handled.remove(id)
        }
        saveMap("individualAIStart", starts)
        saveMap("awayHandled", handled)
    }

    private fun individualAwayStart(conversationId: String): Long? {
        if (!individualAIEnabled || !isIndividualAI(conversationId)) return null
        val raw = loadMap("individualAIStart")[conversationId] ?: run {
            // No timestamp: start now, never answer old mail.
            val starts = loadMap("individualAIStart")
            starts[conversationId] = (System.currentTimeMillis() / 1000.0).toString()
            saveMap("individualAIStart", starts)
            return null
        }
        return (raw.toDoubleOrNull() ?: return null).let { (it * 1000).toLong() }
    }

    private val individualAIOn: Boolean
        get() = individualAIEnabled && awaySettings(enabledOnly = false) != null

    private fun stamp(convo: Conversation): String =
        "${convo.lastAt ?: 0}|${convo.preview}|${convo.unread}|${convo.mine}"

    /** Check the inbox for new incoming messages and let the AI answer them. */
    private suspend fun checkAway(list: List<Conversation>, generation: Long) {
        val globalOn = awaySettings() != null
        val individualOn = individualAIOn
        if (!globalOn && !individualOn) return
        if (globalOn && awayStart() == null) return
        val stamps = loadMap("awayStamps")
        var changed = false
        for (convo in list) {
            if (generation != sniffiesInboxGeneration) return
            val convoId = convo.conversationId
            val individual = individualOn && isIndividualAI(convoId)
            if (!individual && !globalOn) continue
            val st = stamp(convo)
            if (stamps[convoId] == st) continue
            stamps[convoId] = st
            changed = true
            if (convo.mine) continue
            val target = chatTargetFor(convo)
            try {
                val thread = thread(target)
                if (generation != sniffiesInboxGeneration) return
                awayReply(convoId, target, thread.messages, generation)
            } catch (e: Exception) {
                stamps.remove(convoId)
                changed = true
            }
        }
        if (changed && generation == sniffiesInboxGeneration) saveMap("awayStamps", stamps)
    }

    /** Called by an open chat too, so a reply goes out without waiting for the inbox poll. */
    suspend fun awayRespond(target: ChatTarget, messages: List<Message>) {
        if (!isCurrentChat(target)) return
        val convoId = target.conversationId ?: return
        val individual = individualAIOn && isIndividualAI(convoId)
        if (!individual && awaySettings() == null) return
        awayReply(convoId, target, messages)
    }

    private suspend fun awayReply(conversationId: String, target: ChatTarget, messages: List<Message>, inboxGeneration: Long? = null) {
        val individual = individualAIOn && isIndividualAI(conversationId)
        val settings: AwaySettings?
        val start: Long?
        if (individual) {
            // Per-chat AI works even when Away messages is off. It uses the
            // same provider, key, model and custom prompt.
            settings = awaySettings(enabledOnly = false)
            start = individualAwayStart(conversationId)
        } else {
            settings = awaySettings()
            start = awayStart()
        }
        if (settings == null || start == null) return
        if (awayInFlight.contains(conversationId)) return
        val lastIncoming = messages.lastOrNull { !it.mine } ?: return
        if (lastIncoming.at != null && lastIncoming.at < start) return
        val handled = loadMap("awayHandled")
        if (handled[conversationId] == lastIncoming.id) return
        val turns = AwayAI.turns(messages)
        if (turns.isEmpty()) return
        awayInFlight.add(conversationId)
        try {
            val reply = AwayAI.reply(turns, settings)
            if (!isCurrentChat(target) || inboxGeneration != null && inboxGeneration != sniffiesInboxGeneration) return
            send(target, reply)
            if (!isCurrentChat(target) || inboxGeneration != null && inboxGeneration != sniffiesInboxGeneration) return
            val updated = loadMap("awayHandled")
            updated[conversationId] = lastIncoming.id
            saveMap("awayHandled", updated)
            conversations = conversations.map {
                if (it.conversationId == conversationId) {
                    it.copy(preview = reply, lastAt = System.currentTimeMillis(), mine = true, unread = 0)
                } else it
            }
        } catch (e: Exception) {
            if (!isCurrentChat(target) || inboxGeneration != null && inboxGeneration != sniffiesInboxGeneration) return
            notice = "Away reply failed: ${e.message}"
        } finally {
            awayInFlight.remove(conversationId)
        }
    }

    private fun loadMap(key: String): HashMap<String, String> {
        val out = HashMap<String, String>()
        val raw = prefs.getString(key, null) ?: return out
        try {
            val o = JSONObject(raw)
            for (k in o.keys()) out[k] = o.str(k) ?: ""
        } catch (e: Exception) {
            // Ignore unreadable saved state.
        }
        return out
    }

    private fun saveMap(key: String, map: Map<String, String>) {
        val o = JSONObject()
        for ((k, v) in map) o.put(k, v)
        prefs.edit().putString(key, o.toString()).apply()
    }

    fun chatTargetFor(convo: Conversation): ChatTarget {
        val title = if (convo.name.isEmpty()) (convo.age?.toString() ?: convo.source.label) else convo.name
        val key = when {
            convo.source == Source.grindr -> "grindr"
            convo.accountKey.isNotEmpty() -> convo.accountKey
            else -> null
        }
        return ChatTarget(
            convo.conversationId, convo.userId, convo.source, title, withIncomingPhoto(convo.source, convo.userId, convo.photo),
            chatGeneration(convo.source), key,
        )
    }

    // MARK: Bark alerts

    private fun notifyNewMessages(list: List<Conversation>, generation: Long) {
        val seen = loadMap("barkSeen")
        val seeded = prefs.getBoolean("barkSeeded", false)
        var changed = false
        val fresh = ArrayList<Conversation>()
        for (convo in list) {
            val st = stamp(convo)
            if (seen[convo.conversationId] == st) continue
            if (seeded && !convo.mine && convo.unread > 0) fresh.add(convo)
            seen[convo.conversationId] = st
            changed = true
        }
        if (changed) saveMap("barkSeen", seen)
        if (!seeded) {
            prefs.edit().putBoolean("barkSeeded", true).apply()
            return
        }
        val key = barkKey.trim()
        if (!barkEnabled || key.isEmpty()) return
        for (convo in fresh) {
            val title = if (convo.name.isEmpty()) {
                if (convo.age != null) "${convo.age} · ${convo.source.label}" else convo.source.label
            } else convo.name
            val preview = convo.preview.trim()
            val body = if (barkShowPreview && preview.isNotEmpty()) preview else "New message"
            scope.launch {
                if (generation == sniffiesInboxGeneration) sendBark(key, barkServer, title, body)
            }
        }
    }

    suspend fun testBark() {
        val key = barkKey.trim()
        if (key.isEmpty()) {
            notice = "Enter your Bark push key first."
            return
        }
        val result = sendBark(key, barkServer, "OpenGriffies", "Message alerts are working.")
        notice = result.second
    }

    /** Bark push API v2: POST <server>/push with a JSON body. */
    private suspend fun sendBark(key: String, server: String, title: String, body: String): Pair<Boolean, String> {
        val input = key.trim()
        if (input.isEmpty()) return false to "Enter your Bark push key first."
        var base = "https://api.day.app"
        var deviceKey = input
        val parsedInput = runCatching { java.net.URI(input) }.getOrNull()
        if (parsedInput != null && (parsedInput.scheme == "http" || parsedInput.scheme == "https") && !parsedInput.host.isNullOrEmpty()) {
            base = "${parsedInput.scheme}://${parsedInput.host}" + (if (parsedInput.port != -1) ":${parsedInput.port}" else "")
            deviceKey = parsedInput.path?.split("/")?.firstOrNull { it.isNotEmpty() } ?: ""
        } else {
            var candidate = server.trim()
            if (candidate.isEmpty()) candidate = "https://api.day.app"
            if (!candidate.contains("://")) candidate = "https://$candidate"
            val u = runCatching { java.net.URI(candidate) }.getOrNull()
            if (u == null || (u.scheme != "http" && u.scheme != "https") || u.host.isNullOrEmpty()) {
                return false to "Enter a valid Bark server URL, such as https://api.day.app."
            }
            val port = if (u.port != -1) ":${u.port}" else ""
            val path = (u.path ?: "").trimEnd('/')
            base = "${u.scheme}://${u.host}$port$path"
        }
        if (deviceKey.isEmpty()) return false to "Paste the Bark push key or the example URL from the Bark home screen."
        if (deviceKey.length >= 32 && deviceKey.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }) {
            return false to "That looks like the Device Token from Bark settings. Use the push key or example URL from the Bark home screen instead."
        }
        val encodedKey = java.net.URLEncoder.encode(deviceKey, "UTF-8").replace("+", "%20")
        val payload = JSONObject()
            .put("title", title)
            .put("body", body)
            .put("group", "OpenGriffies")
        return try {
            val result = HTTP.send(
                "POST", base.trimEnd('/') + "/" + encodedKey,
                listOf("Content-Type" to "application/json; charset=utf-8"),
                payload.toString().toByteArray(Charsets.UTF_8), "Bark",
            )
            val json = result.json()
            val code = json?.optInt("code", -1)?.takeIf { it != -1 }
            if (result.status == 200 && (code == null || code == 200)) {
                true to "Sent a test alert to Bark."
            } else {
                val message = (json?.str("message") ?: "").trim()
                if (message.contains("device token from database") || result.status == 404) {
                    false to "Bark did not recognize this push key. Copy the push key or example URL from the Bark home screen. Do not use the Device Token from Bark settings."
                } else if (message.isNotEmpty()) {
                    false to "Bark error: $message"
                } else {
                    false to "Could not send the Bark alert (HTTP ${result.status}). Check the push key and server."
                }
            }
        } catch (e: Exception) {
            false to "Could not reach the Bark server: ${e.message}"
        }
    }

    // MARK: Cards, profiles and chat

    fun cardFor(convo: Conversation): Card = Card(
        id = convo.userId, source = convo.source, name = convo.name, age = convo.age,
        distanceMiles = null, online = convo.online, photo = withIncomingPhoto(convo.source, convo.userId, convo.photo), blurb = "",
        conversationId = convo.conversationId, unread = convo.unread, accountKey = convo.accountKey,
    )

    /** A card for an open chat header, so tapping it opens that profile. */
    fun cardFor(target: ChatTarget): Card {
        val convo = conversations.firstOrNull {
            it.source == target.source && it.userId == target.userId &&
                (target.accountKey == null || it.accountKey == target.accountKey)
        } ?: conversations.firstOrNull {
            it.source == target.source && (it.conversationId == target.conversationId || it.userId == target.userId)
        }
        val name = if (target.title == target.source.label) "" else target.title
        return Card(
            id = target.userId, source = target.source, name = name, age = convo?.age,
            distanceMiles = null, online = convo?.online ?: false,
            photo = withIncomingPhoto(target.source, target.userId, target.photo.ifEmpty { convo?.photo ?: emptyList() }), blurb = "",
            conversationId = target.conversationId ?: convo?.conversationId, unread = 0,
            accountKey = target.accountKey ?: convo?.accountKey ?: "",
        )
    }

    fun onlineFor(target: ChatTarget): Boolean = conversations.firstOrNull {
        it.source == target.source && it.userId == target.userId && (target.accountKey == null || it.accountKey == target.accountKey)
    }?.online ?: conversations.firstOrNull {
        it.source == target.source && (it.conversationId == target.conversationId || it.userId == target.userId)
    }?.online ?: false

    /** Photo for a chat header, using a photo the person sent if they had none. */
    fun photoFor(target: ChatTarget): List<String> = withIncomingPhoto(target.source, target.userId, target.photo)

    fun cardFor(post: CommunityPost): Card = Card(
        id = post.author, source = Source.sniffies, name = "", age = post.age,
        distanceMiles = null, online = post.online, photo = withIncomingPhoto(Source.sniffies, post.author, post.photo), blurb = "",
        conversationId = conversations.firstOrNull { it.source == Source.sniffies && it.userId == post.author }?.conversationId,
        unread = 0,
        accountKey = conversations.firstOrNull { it.source == Source.sniffies && it.userId == post.author }?.accountKey ?: "",
    )

    /** A card for a blocked pair, using the account that could still load it. */
    fun cardForBlockedPair(pair: BlockedPairProfile): Card {
        val p = pair.profile
        val convo = conversations.firstOrNull { it.source == Source.sniffies && it.userId == pair.userId }
        return Card(
            id = pair.userId, source = Source.sniffies, name = p?.name ?: "", age = p?.age,
            distanceMiles = p?.distanceMiles, online = p?.online ?: false,
            photo = withIncomingPhoto(Source.sniffies, pair.userId, p?.photos?.firstOrNull() ?: emptyList()),
            blurb = p?.blurb ?: "", conversationId = p?.conversationId ?: convo?.conversationId, unread = 0,
            accountKey = pair.accountKey ?: "",
        )
    }

    /** Build a card from a Sniffies user id (for example from a pasted link). */
    fun cardForSniffiesId(id: String): Card {
        communityPosts.lastOrNull { it.author == id }?.let { return cardFor(it) }
        conversations.firstOrNull { it.source == Source.sniffies && it.userId == id }?.let { return cardFor(it) }
        cards.firstOrNull { it.source == Source.sniffies && it.id == id }?.let { return applyIncomingPhoto(it) }
        harem.firstOrNull { it.source == Source.sniffies && it.userId == id }?.let { saved ->
            return Card(
                id = saved.userId, source = Source.sniffies, name = saved.name, age = saved.age,
                distanceMiles = saved.distanceMiles, online = saved.online,
                photo = withIncomingPhoto(Source.sniffies, id, emptyList()), blurb = saved.blurb,
                conversationId = conversations.firstOrNull { it.source == Source.sniffies && it.userId == id }?.conversationId,
                unread = 0,
                accountKey = conversations.firstOrNull { it.source == Source.sniffies && it.userId == id }?.accountKey ?: "",
            )
        }
        return Card(
            id = id, source = Source.sniffies, name = "", age = null, distanceMiles = null, online = false,
            photo = withIncomingPhoto(Source.sniffies, id, emptyList()), blurb = "",
            conversationId = conversations.firstOrNull { it.source == Source.sniffies && it.userId == id }?.conversationId,
            unread = 0,
            accountKey = conversations.firstOrNull { it.source == Source.sniffies && it.userId == id }?.accountKey ?: "",
        )
    }

    suspend fun profile(card: Card): Profile {
        val p = when (card.source) {
            Source.sniffies -> profileWithFallback(card.id, card.distanceMiles, card.accountKey)
            Source.grindr -> {
                val got = grindr.profile(card.id, card)
                val pid = card.id.removePrefix("g:")
                if (pid.isNotEmpty() && pid.all { it in '0'..'9' }) grindr.recordView(pid)
                got
            }
        }
        return mergeIncomingPhotos(p)
    }

    /** Try the preferred account, then every linked account and the anon burner. */
    private suspend fun profileWithFallback(userId: String, distance: Double?, preferredKey: String?): Profile {
        val candidates = ArrayList<SniffiesClient>()
        fun add(client: SniffiesClient?) {
            if (client != null && client.signedIn && candidates.none { it === client }) candidates.add(client)
        }
        if (!preferredKey.isNullOrBlank() && preferredKey != "grindr") add(sniffiesClientForKey(preferredKey))
        for (info in sniffiesAccounts) add(sniffiesClientForKey(info.key))
        add(sniffiesAnon.takeIf { it.signedIn })
        if (candidates.isEmpty()) add(activeSniffies.takeIf { it.signedIn })
        var last: Exception = ApiError(401, "Sign in to Sniffies.")
        for (client in candidates) {
            try {
                return client.profile(userId, distance)
            } catch (e: Exception) {
                last = e
                if (e is ApiError && e.status == 401) noteAuthFailure(e, Source.sniffies, client)
            }
        }
        throw last
    }

    private fun mergeIncomingPhotos(p: Profile): Profile {
        val incoming = incomingPhotoURLs(p.source, p.id)
        if (incoming.isEmpty()) return p
        val groups = incoming.map { listOf(it) }
        if (p.photos.isEmpty()) return p.copy(photos = groups)
        val seen = p.photos.mapNotNull { it.firstOrNull() }.toSet()
        return p.copy(photos = p.photos + groups.filter { it.first() !in seen })
    }

    /** An existing chat with this person, so a profile can open it. */
    fun chatTargetFor(card: Card, profile: Profile?): ChatTarget {
        val convo = conversations.firstOrNull {
            it.source == card.source && it.userId == card.id && (card.accountKey.isEmpty() || it.accountKey == card.accountKey)
        } ?: conversations.firstOrNull { it.source == card.source && it.userId == card.id }
        val convoId = profile?.conversationId ?: card.conversationId ?: convo?.conversationId
        val title = if (card.name.isEmpty()) (card.age?.toString() ?: card.source.label) else card.name
        val key = card.accountKey.ifEmpty { convo?.accountKey ?: "" }.ifEmpty {
            if (card.source == Source.sniffies) "" else "grindr"
        }.ifEmpty { null }
        return ChatTarget(
            convoId, card.id, card.source, title,
            withIncomingPhoto(card.source, card.id, card.photo), chatGeneration(card.source), key,
        )
    }

    /** Switch the sending account for an open Sniffies chat. */
    fun switchAccount(target: ChatTarget, key: String): ChatTarget? {
        if (target.source != Source.sniffies) return target
        if (sendableSniffiesAccounts().none { it.key == key }) return null
        val convo = conversations.firstOrNull {
            it.source == Source.sniffies && it.userId == target.userId && it.accountKey == key
        }
        return target.copy(
            conversationId = convo?.conversationId,
            photo = convo?.photo?.takeIf { it.isNotEmpty() } ?: target.photo,
            sniffiesGeneration = sniffiesInboxGeneration,
            accountKey = key,
        )
    }

    private fun chatGeneration(source: Source): Long? = sniffiesInboxGeneration.takeIf { source == Source.sniffies }

    fun isCurrentChat(target: ChatTarget): Boolean =
        target.source != Source.sniffies || target.sniffiesGeneration == sniffiesInboxGeneration

    private fun sniffiesFor(generation: Long?, accountKey: String? = null): SniffiesClient {
        if (generation != sniffiesInboxGeneration) throw ApiError(409, "Sniffies session changed. Reopen this view.")
        sniffiesClientForKey(accountKey)?.let { return it }
        return activeSniffies
    }

    suspend fun thread(target: ChatTarget): Thread {
        val result = when (target.source) {
            Source.sniffies -> {
                val client = sniffiesFor(target.sniffiesGeneration, target.accountKey)
                val convoId = target.conversationId ?: return Thread(emptyList(), null)
                client.thread(convoId)
            }
            Source.grindr -> {
                val convoId = target.conversationId ?: return Thread(emptyList(), null)
                grindr.thread(convoId)
            }
        }
        recordIncomingPhotos(target, result.messages)
        return result
    }

    suspend fun send(target: ChatTarget, text: String): String? = when (target.source) {
        Source.sniffies -> sniffiesFor(target.sniffiesGeneration, target.accountKey).send(target.conversationId, target.userId, text)
        Source.grindr -> grindr.send(target.conversationId, target.userId, text)
    }

    suspend fun sendPhoto(context: Context, uri: android.net.Uri, target: ChatTarget, takenOnGrindr: Boolean = false): String? {
        val jpeg = ImagePrep.jpeg(context, uri)
        return when (target.source) {
            Source.sniffies -> sniffiesFor(target.sniffiesGeneration, target.accountKey).sendPhoto(target.conversationId, target.userId, jpeg)
            Source.grindr -> grindr.sendPhoto(target.conversationId, target.userId, jpeg, takenOnGrindr)
        }
    }

    suspend fun sendPhotoBytes(data: ByteArray, target: ChatTarget, takenOnGrindr: Boolean = false): String? {
        val jpeg = ImagePrep.jpeg(data)
        return when (target.source) {
            Source.sniffies -> sniffiesFor(target.sniffiesGeneration, target.accountKey).sendPhoto(target.conversationId, target.userId, jpeg)
            Source.grindr -> grindr.sendPhoto(target.conversationId, target.userId, jpeg, takenOnGrindr)
        }
    }

    suspend fun markRead(target: ChatTarget, incoming: Message) {
        val convoId = target.conversationId ?: return
        val key = target.accountKey
        when (target.source) {
            Source.sniffies -> {
                if (!isCurrentChat(target)) return
                sniffiesFor(target.sniffiesGeneration, target.accountKey).markRead(convoId, target.userId, incoming.id)
            }
            Source.grindr -> grindr.markRead(convoId, incoming.id)
        }
        if (!isCurrentChat(target)) return
        conversations = conversations.map {
            if (it.source == target.source && it.conversationId == convoId && (key == null || it.accountKey == key)) it.copy(unread = 0) else it
        }
    }

    suspend fun block(card: Card) {
        when (card.source) {
            Source.sniffies -> {
                val client = sniffiesClientForKey(card.accountKey.takeIf { it.isNotEmpty() }) ?: activeSniffies
                client.block(card.id)
            }
            Source.grindr -> grindr.block(card.id)
        }
        cards = cards.filterNot { it.id == card.id && it.source == card.source }
    }

    // MARK: Photo drawer

    suspend fun drawerPhotos(): List<DrawerPhoto> {
        val generation = sniffiesInboxGeneration
        val client = activeSniffies
        val all = ArrayList<DrawerPhoto>()
        if (client.signedIn) {
            try { all += client.savedChatPhotos().map { it.copy(sniffiesGeneration = generation) } } catch (e: Exception) { /* best effort */ }
        }
        if (grindr.signedIn) {
            try { all += grindr.drawerPhotos() } catch (e: Exception) { /* best effort */ }
        }
        return if (generation == sniffiesInboxGeneration) all else all.filter { it.source != Source.sniffies }
    }

    suspend fun sendDrawerPhoto(photo: DrawerPhoto, target: ChatTarget): String? {
        if (photo.source == Source.sniffies && photo.sniffiesGeneration != sniffiesInboxGeneration) {
            throw ApiError(409, "Sniffies session changed. Reopen this view.")
        }
        if (target.source == Source.sniffies && photo.sniffiesFile != null) {
            return sniffiesFor(target.sniffiesGeneration, target.accountKey)
                .sendSavedPhoto(target.conversationId, target.userId, photo.sniffiesFile)
        }
        if (target.source == Source.grindr && photo.grindrMediaId != null) {
            return grindr.sendDrawerPhoto(target.conversationId, target.userId, photo.grindrMediaId)
        }
        val url = photo.urls.firstOrNull() ?: throw ApiError(400, "That photo is unavailable.")
        val data = fetchPhotoData(url)
        return sendPhotoBytes(data, target)
    }

    suspend fun sendCommunityPhoto(context: Context, uri: android.net.Uri, caption: String, generation: Long) {
        if (generation != sniffiesInboxGeneration) throw ApiError(409, "Sniffies session changed. Reopen this view.")
        val jpeg = ImagePrep.jpeg(context, uri)
        communitySender().sendCommunityPhoto(jpeg, caption)
        if (generation == sniffiesInboxGeneration) refreshCommunitySuspend()
    }

    suspend fun sendCommunityPhotoBytes(data: ByteArray, caption: String, generation: Long) {
        if (generation != sniffiesInboxGeneration) throw ApiError(409, "Sniffies session changed. Reopen this view.")
        val jpeg = ImagePrep.jpeg(data)
        communitySender().sendCommunityPhoto(jpeg, caption)
        if (generation == sniffiesInboxGeneration) refreshCommunitySuspend()
    }

    suspend fun sendDrawerPhotoToCommunity(photo: DrawerPhoto, caption: String, generation: Long) {
        if (generation != sniffiesInboxGeneration) throw ApiError(409, "Sniffies session changed. Reopen this view.")
        if (photo.source == Source.sniffies && photo.sniffiesGeneration != null && photo.sniffiesGeneration != sniffiesInboxGeneration) {
            throw ApiError(409, "Sniffies session changed. Reopen this view.")
        }
        val sender = communitySender()
        if (photo.sniffiesFile != null) {
            sender.sendSavedCommunityPhoto(photo.sniffiesFile, caption)
        } else {
            val url = photo.urls.firstOrNull() ?: throw ApiError(400, "That photo is unavailable.")
            val data = fetchPhotoData(url)
            sender.sendCommunityPhoto(ImagePrep.jpeg(data), caption)
        }
        if (generation == sniffiesInboxGeneration) refreshCommunitySuspend()
    }

    // MARK: Default photos and received chat photos

    private fun defaultPhotosDir(): File = File(appContext.filesDir, "DefaultPhotos").apply { mkdirs() }

    private fun defaultPhotoNames(): List<String> {
        val raw = prefs.getString(DEFAULT_PHOTOS_KEY, null) ?: return emptyList()
        val out = ArrayList<String>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotEmpty() }?.let { out.add(it) }
        } catch (e: Exception) {
            // Ignore unreadable saved list.
        }
        return out
    }

    private fun applyDefaultPhotos(names: List<String>) {
        val kept = names.filter { File(defaultPhotosDir(), it).exists() }.take(MAX_DEFAULT_PHOTOS)
        prefs.edit().putString(DEFAULT_PHOTOS_KEY, JSONArray(kept).toString()).apply()
        defaultPhotos = kept.map { File(defaultPhotosDir(), it).absolutePath }
        DefaultPhotoState.files = defaultPhotos
    }

    private fun loadDefaultPhotos() {
        applyDefaultPhotos(defaultPhotoNames())
    }

    /** Add gallery photos to the pool used on profiles without a photo. */
    suspend fun addDefaultPhotos(context: Context, uris: List<android.net.Uri>) {
        if (uris.isEmpty()) return
        val names = defaultPhotoNames().toMutableList()
        var failed: String? = null
        for (uri in uris) {
            if (names.size >= MAX_DEFAULT_PHOTOS) {
                notice = "You can keep up to $MAX_DEFAULT_PHOTOS default photos."
                break
            }
            try {
                val jpeg = ImagePrep.jpeg(context, uri, maxSide = 1400, quality = 85)
                val name = "default-${System.currentTimeMillis()}-${java.util.UUID.randomUUID().toString().take(8)}.jpg"
                File(defaultPhotosDir(), name).writeBytes(jpeg)
                names.add(name)
            } catch (e: Exception) {
                failed = e.message ?: "Could not add that photo."
            }
        }
        applyDefaultPhotos(names)
        if (failed != null) notice = failed
    }

    fun removeDefaultPhoto(path: String) {
        val name = File(path).name
        runCatching { File(defaultPhotosDir(), name).delete() }
        applyDefaultPhotos(defaultPhotoNames().filterNot { it == name })
    }

    fun clearDefaultPhotos() {
        for (name in defaultPhotoNames()) runCatching { File(defaultPhotosDir(), name).delete() }
        applyDefaultPhotos(emptyList())
    }

    private fun incomingKey(source: Source, userId: String): String = "${source.name}:$userId"

    fun incomingPhotoURLs(source: Source, userId: String): List<String> =
        incomingPhotos[incomingKey(source, userId)] ?: emptyList()

    private fun loadIncomingPhotos(): Map<String, List<String>> {
        val raw = prefs.getString(INCOMING_PHOTOS_KEY, null) ?: return emptyMap()
        val out = HashMap<String, List<String>>()
        try {
            val o = JSONObject(raw)
            for (k in o.keys()) {
                val arr = o.optJSONArray(k) ?: continue
                val list = ArrayList<String>()
                for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotEmpty() }?.let { list.add(it) }
                if (list.isNotEmpty()) out[k] = list
            }
        } catch (e: Exception) {
            // Ignore unreadable saved state.
        }
        return out
    }

    private fun saveIncomingPhotos() {
        val o = JSONObject()
        for ((k, list) in incomingPhotos) o.put(k, JSONArray(list))
        prefs.edit().putString(INCOMING_PHOTOS_KEY, o.toString()).apply()
    }

    private fun withIncomingPhoto(source: Source, userId: String, photo: List<String>): List<String> {
        if (photo.isNotEmpty()) return photo
        return incomingPhotoURLs(source, userId).firstOrNull()?.let { listOf(it) } ?: emptyList()
    }

    private fun applyIncomingPhoto(card: Card): Card =
        if (card.photo.isEmpty()) card.copy(photo = withIncomingPhoto(card.source, card.id, card.photo)) else card

    private fun applyIncomingPhoto(convo: Conversation): Conversation =
        if (convo.photo.isEmpty()) convo.copy(photo = withIncomingPhoto(convo.source, convo.userId, convo.photo)) else convo

    /** Remember photos a person sends in chat and use the first one as their profile photo. */
    private fun recordIncomingPhotos(target: ChatTarget, messages: List<Message>) {
        val fresh = ArrayList<String>()
        for (m in messages) if (!m.mine) m.image.firstOrNull()?.takeIf { it.isNotEmpty() }?.let { fresh.add(it) }
        if (fresh.isEmpty()) return
        val key = incomingKey(target.source, target.userId)
        val existing = incomingPhotos[key] ?: emptyList()
        val merged = (fresh.reversed() + existing).distinct()
        if (merged == existing) return
        incomingPhotos = incomingPhotos + (key to merged)
        saveIncomingPhotos()
        val primary = merged.first()
        cards = cards.map {
            if (it.source == target.source && it.id == target.userId && it.photo.isEmpty()) it.copy(photo = listOf(primary)) else it
        }
        conversations = conversations.map {
            if (it.source == target.source && it.userId == target.userId && it.photo.isEmpty()) it.copy(photo = listOf(primary)) else it
        }
    }

    // MARK: Place AI

    suspend fun askAboutPlace(detail: PlaceDetail, place: Place, question: String, history: List<AwayTurn>): String {
        val base = awaySettings(enabledOnly = false)
            ?: throw ApiError(400, "Add your AI API key in Accounts to ask about places.")
        val system = """
            You are a helpful local guide inside a dating app. Answer only from the venue details below. Be concise and friendly. Do not invent facts. If the details do not answer a question, say so.

            Venue details:
            ${placeContext(detail, place)}
        """.trimIndent()
        val settings = AwaySettings(base.key, base.provider, base.model, base.customBase, system)
        val trimmed = question.trim()
        val turns = ArrayList(history)
        turns.add(AwayTurn("user", if (trimmed.isEmpty()) "Summarize this venue." else trimmed))
        return AwayAI.reply(turns, settings, maxTokens = 700)
    }

    private fun placeContext(detail: PlaceDetail, place: Place): String {
        val lines = ArrayList<String>()
        lines.add("Name: " + (if (detail.name.isEmpty()) place.name else detail.name))
        val type = if (detail.type.isEmpty()) place.type else detail.type
        if (type.isNotEmpty()) lines.add("Type: $type")
        if (detail.address.isNotEmpty()) lines.add("Address: ${detail.address}")
        Units.miles(place.distanceMiles)?.let { lines.add("Distance from you: $it") }
        if (detail.description.isNotEmpty()) lines.add("Description: ${detail.description}")
        if (detail.summary.isNotEmpty()) lines.add("Summary: ${detail.summary}")
        if (detail.campus) lines.add("Campus venue: yes")
        if (detail.darkroom) lines.add("Has a darkroom: yes")
        if (detail.visitors > 0) lines.add("People checked in now: ${detail.visitors}")
        if (detail.visits > 0) lines.add("Recorded visits: ${detail.visits}")
        val recent = detail.messages.filter { !it.deleted && it.body.isNotEmpty() }.takeLast(8)
        if (recent.isNotEmpty()) {
            lines.add("Recent place chat:")
            for (post in recent) lines.add("- ${post.body}")
        }
        return lines.joinToString("\n")
    }

    // MARK: Harem

    private val haremDir: File get() = File(appContext.filesDir, "Harem").apply { mkdirs() }
    private val haremIndex: File get() = File(haremDir, "harem.json")

    fun haremPhotoPath(name: String): String = File(haremDir, name).absolutePath

    private fun loadHarem() {
        val text = try { haremIndex.readText() } catch (e: Exception) { return }
        harem = parseHarem(text)
    }

    private fun parseHarem(text: String): List<HaremProfile> {
        return try {
            val arr = JSONArray(text)
            val out = ArrayList<HaremProfile>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val source = Source.entries.firstOrNull { it.name == o.str("source") } ?: continue
                val statsArr = o.optJSONArray("stats")
                val stats = ArrayList<StatRow>()
                if (statsArr != null) {
                    for (j in 0 until statsArr.length()) {
                        val s = statsArr.optJSONObject(j) ?: continue
                        stats.add(StatRow(s.str("label") ?: "", s.str("value") ?: ""))
                    }
                }
                val photosArr = o.optJSONArray("photos")
                val photos = ArrayList<String>()
                if (photosArr != null) {
                    for (j in 0 until photosArr.length()) photosArr.optString(j).takeIf { it.isNotEmpty() }?.let { photos.add(it) }
                }
                out.add(
                    HaremProfile(
                        userId = o.str("userId") ?: "",
                        source = source,
                        name = o.str("name") ?: "",
                        age = JSONValue.age(o.raw("age")),
                        distanceMiles = JSONValue.number(o.raw("distanceMiles")),
                        online = o.optBoolean("online", false),
                        blurb = o.str("blurb") ?: "",
                        stats = stats,
                        photos = photos,
                        savedAt = (JSONValue.number(o.raw("savedAt")) ?: 0.0).toLong(),
                    ),
                )
            }
            out
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun saveHarem() {
        val arr = JSONArray()
        for (item in harem) {
            val o = JSONObject()
                .put("userId", item.userId)
                .put("source", item.source.name)
                .put("name", item.name)
                .put("age", item.age ?: JSONObject.NULL)
                .put("distanceMiles", item.distanceMiles ?: JSONObject.NULL)
                .put("online", item.online)
                .put("blurb", item.blurb)
                .put("savedAt", item.savedAt)
            val statsArr = JSONArray()
            for (s in item.stats) statsArr.put(JSONObject().put("label", s.label).put("value", s.value))
            o.put("stats", statsArr)
            val photosArr = JSONArray()
            for (p in item.photos) photosArr.put(p)
            o.put("photos", photosArr)
            arr.put(o)
        }
        try {
            haremIndex.writeText(arr.toString())
        } catch (e: Exception) {
            // Ignore disk write errors.
        }
    }

    fun isHared(card: Card): Boolean = harem.any { it.userId == card.id && it.source == card.source }

    fun isHared(userId: String, source: Source): Boolean = harem.any { it.userId == userId && it.source == source }

    /** Heart or un-heart a profile. Hearting saves a local copy of the photo and profile details. */
    suspend fun toggleHarem(card: Card, profile: Profile?) {
        val existing = harem.firstOrNull { it.userId == card.id && it.source == card.source }
        if (existing != null) {
            harem = harem.filter { it.id != existing.id }
            deleteHaremPhotos(existing)
            saveHarem()
            return
        }
        var detail = profile
        if (detail == null) {
            try { detail = profile(card) } catch (e: Exception) { /* keep card data */ }
        }
        val groups: List<List<String>> = if (!detail?.photos.isNullOrEmpty()) {
            detail!!.photos
        } else {
            if (card.photo.isEmpty()) emptyList() else listOf(card.photo)
        }
        val safeId = card.id.filter { it.isLetterOrDigit() }
        val files = ArrayList<String>()
        for ((index, group) in groups.take(8).withIndex()) {
            for (url in group) {
                val data = try { fetchPhotoData(url) } catch (e: Exception) { null }
                if (data == null || data.isEmpty()) continue
                val name = "${card.source.name}-$safeId-$index.jpg"
                val file = File(haremDir, name)
                if (runCatching { file.writeBytes(data) }.isSuccess) {
                    files.add(name)
                    break
                }
            }
        }
        val item = HaremProfile(
            userId = card.id,
            source = card.source,
            name = (detail?.name ?: card.name).trim(),
            age = detail?.age ?: card.age,
            distanceMiles = detail?.distanceMiles ?: card.distanceMiles,
            online = detail?.online ?: card.online,
            blurb = detail?.blurb ?: card.blurb,
            stats = detail?.stats ?: emptyList(),
            photos = files,
            savedAt = System.currentTimeMillis(),
        )
        harem = listOf(item) + harem
        saveHarem()
    }

    fun removeHared(item: HaremProfile) {
        harem = harem.filter { it.id != item.id }
        deleteHaremPhotos(item)
        saveHarem()
    }

    private fun deleteHaremPhotos(item: HaremProfile) {
        for (name in item.photos) runCatching { File(haremDir, name).delete() }
    }

    /** Download a photo with a simple user agent. */
    suspend fun fetchPhotoData(url: String): ByteArray {
        val (status, bytes) = HTTP.getBytes(url, listOf("User-Agent" to "opengriffies/1.0", "Accept" to "image/*,*/*"), "photo")
        if (status !in 200..299 || bytes.isEmpty()) throw ApiError(502, "Could not load that photo.")
        return bytes
    }
}

// xcode: set sdk=iOS

import Foundation
import SwiftUI

enum LocationMode: String {
    case home   // The Sniffies account's saved location.
    case live   // This phone's GPS, also written to both accounts.
    case pin    // A point chosen on the map, also written to both accounts.
}

/// One linked Sniffies account, or the summoned anonymous profile.
struct SniffiesAccountInfo: Identifiable, Hashable {
    let key: String       // "s1"..."s7", or "anon"
    let slot: Int         // 1...7, or 0 for the anonymous profile
    let email: String
    let premium: Bool
    let isAnon: Bool
    var id: String { key }

    /// Short label for the chat account switch: the email name, or "Anon".
    var shortName: String {
        if isAnon { return "Anon" }
        let local = email.split(separator: "@").first.map(String.init) ?? email
        return local.isEmpty ? email : local
    }
}

@MainActor
final class AppModel: ObservableObject {
    static let maxSniffiesAccounts = 7
    static let anonymousEmail = "Anonymous burner"

    @Published private(set) var sniffiesEmail: String?
    @Published private(set) var grindrEmail: String?

    /// True while the temporary anonymous Sniffies burner is summoned.
    @Published private(set) var anonymousMode = false
    @Published private(set) var hasAnonymousBurner = false
    /// Signed-in Sniffies accounts (slots 1...7). The anonymous profile is separate.
    @Published private(set) var sniffiesAccounts: [SniffiesAccountInfo] = []
    /// Chosen palette id per account key, saved in UserDefaults.
    @Published private(set) var accountColors: [String: String] = [:]
    /// Photos received in chat, keyed "<source>:<userId>", newest first. Used
    /// as a profile photo when the person has none, and added to their gallery.
    @Published private(set) var incomingPhotos: [String: [String]] = [:]

    // Blocked pairs screen
    @Published private(set) var blockedPairs: [BlockedPairProfile] = []
    @Published private(set) var blockedPairsLoading = false
    @Published private(set) var blockedPairsWarning: String?

    @Published private(set) var cards: [Card] = []
    @Published private(set) var conversations: [Conversation] = []
    @Published private(set) var inboxPins: Set<String> = []
    // Main-actor generation; switching away and back still invalidates an old pass.
    @Published private(set) var sniffiesInboxGeneration: UInt64 = 0
    /// Inbox account id last fetched for each account key ("s1"..."s7", "anon", "grindr").
    private var fetchedInboxAccounts: [String: String] = [:]
    private static let inboxPinsKey = "localInboxPins.v1"
    private static let accountColorsKey = "sniffiesAccountColors"
    private static let incomingPhotosKey = "incomingProfilePhotos.v1"
    @Published private(set) var gridWarnings: [String] = []
    @Published private(set) var chatWarnings: [String] = []
    @Published private(set) var loadingGrid = false
    @Published private(set) var loadingChats = false
    @Published private(set) var gridLoadedOnce = false
    @Published private(set) var communityPosts: [CommunityPost] = []
    @Published private(set) var communityWarnings: [String] = []
    @Published private(set) var loadingCommunity = false
    @Published private(set) var places: [Place] = []
    @Published private(set) var placeWarnings: [String] = []
    @Published private(set) var loadingPlaces = false
    @Published private(set) var harem: [HaremProfile] = []
    @Published private(set) var grindrViews: GrindrViews?
    @Published private(set) var loadingViews = false
    @Published private(set) var viewsWarning: String?
    private var rawViews: GrindrViews?
    private var viewsFetchedAt: Date?
    private var viewsTask: Task<Void, Never>?
    // Grindr Right Now and shared albums
    @Published private(set) var rightNowPost: RightNowPost?
    @Published private(set) var rightNowRemaining: Int?
    @Published private(set) var rightNowBusy = false
    @Published private(set) var sharedAlbums: [SharedAlbum] = []
    @Published private(set) var loadingAlbums = false
    /// Conversation ids with their own AI auto-reply switch turned on.
    @Published private(set) var individualChats: Set<String> = []

    @Published private(set) var locationMode: LocationMode
    /// The live or pinned point. nil in home mode.
    @Published private(set) var livePoint: (lat: Double, lng: Double)?
    @Published private(set) var updatingLocation = false
    @Published var notice: String?
    /// A chat that a widget link asked the app to open.
    @Published var pendingChat: ChatTarget?
    @Published var filters: GridFilters {
        didSet { filtersChanged(from: oldValue) }
    }
    private var grindrFilterKey = GridFilters().grindrKey
    private var filterRefetch: Task<Void, Never>?

    /// One client per Sniffies account slot. Slot 1 keeps the old "sniffies" key.
    let sniffiesClients: [SniffiesClient]
    /// Slot 1 alias, kept for existing call sites.
    var sniffies: SniffiesClient { sniffiesClients[0] }
    /// Temporary anonymous burner. Kept apart from the main sessions.
    let sniffiesAnon: SniffiesClient
    let grindr: GrindrClient
    private let locator = LocationProvider()
    private let defaults = UserDefaults.standard

    /// The primary Sniffies client: first signed-in main account, else the
    /// summoned anonymous profile, else slot 1.
    var activeSniffies: SniffiesClient {
        if let first = sniffiesAccounts.first, let client = sniffiesClient(forKey: first.key) { return client }
        if anonymousMode { return sniffiesAnon }
        return sniffies
    }

    init() {
        let slotKeys = ["sniffies", "sniffies2", "sniffies3", "sniffies4", "sniffies5", "sniffies6", "sniffies7"]
        sniffiesClients = slotKeys.map { key in
            SniffiesClient(session: Keychain.load(SniffiesSession.self, as: key)) { Keychain.save($0, as: key) }
        }
        sniffiesAnon = SniffiesClient(session: Keychain.load(SniffiesSession.self, as: "sniffiesAnon")) { Keychain.save($0, as: "sniffiesAnon") }
        grindr = GrindrClient(session: Keychain.load(GrindrSession.self, as: "grindr")) { Keychain.save($0, as: "grindr") }
        filters = defaults.data(forKey: "gridFilters").flatMap { try? JSONDecoder().decode(GridFilters.self, from: $0) } ?? GridFilters()
        locationMode = LocationMode(rawValue: defaults.string(forKey: "locationMode") ?? "") ?? .home
        if locationMode != .home,
           let lat = defaults.object(forKey: "liveLat") as? Double,
           let lng = defaults.object(forKey: "liveLng") as? Double {
            livePoint = (lat, lng)
        } else {
            locationMode = .home
        }
        anonymousMode = defaults.bool(forKey: "anonymousMode")
        accountColors = defaults.dictionary(forKey: Self.accountColorsKey) as? [String: String] ?? [:]
        loadIncomingPhotos()
        loadHarem()
        inboxPins = Keychain.load(Set<String>.self, as: Self.inboxPinsKey) ?? []
        individualChats = Set(defaults.stringArray(forKey: "individualAIOn") ?? [])
        Task {
            if anonymousMode, !(await sniffiesAnon.signedIn) {
                anonymousMode = false
                defaults.set(false, forKey: "anonymousMode")
            }
            await syncAccounts()
        }
        startInboxPolling()
        WidgetSync.shared.start(model: self)
    }

    /// Poll the inbox while the app runs, including in the background.
    /// Refresh sends Bark alerts and triggers Away AI replies.
    private func startInboxPolling() {
        Task { [weak self] in
            while !Task.isCancelled {
                if let self, await self.signedInAnywhere {
                    await self.refreshChats()
                    try? await Task.sleep(for: .seconds(20))
                } else {
                    try? await Task.sleep(for: .seconds(2))
                }
            }
        }
    }

    var signedInAnywhere: Bool { sniffiesEmail != nil || grindrEmail != nil }
    var hasAnySniffiesAccount: Bool { !sniffiesAccounts.isEmpty || anonymousMode }
    var unreadTotal: Int { conversations.reduce(0) { $0 + $1.unread } }
    var visibleCards: [Card] { cards.filter(filters.matches) }
    var hasPremiumSniffies: Bool { sniffiesAccounts.contains { $0.premium } }

    /// Signed-in Sniffies accounts, plus the anonymous profile while summoned.
    func sendableSniffiesAccounts() -> [SniffiesAccountInfo] {
        var list = sniffiesAccounts
        if anonymousMode {
            list.append(SniffiesAccountInfo(key: "anon", slot: 0, email: Self.anonymousEmail, premium: false, isAnon: true))
        }
        return list
    }

    /// Client for an account key: "s1"..."s7" or "anon". nil key means the primary client.
    func sniffiesClient(forKey key: String?) -> SniffiesClient? {
        guard let key, !key.isEmpty else { return activeSniffies }
        if key == "anon" { return sniffiesAnon }
        if key.hasPrefix("s"), let slot = Int(key.dropFirst()), (1...Self.maxSniffiesAccounts).contains(slot) {
            return sniffiesClients[slot - 1]
        }
        return nil
    }

    /// Palette color for an account key. Empty or nil uses the primary account.
    func accountColorKey(_ key: String?) -> String {
        var resolved: String
        if let key, !key.isEmpty {
            if key == "grindr" {
                resolved = "grindr"
            } else {
                resolved = key
            }
        } else if let first = sniffiesAccounts.first {
            resolved = first.key
        } else if anonymousMode {
            resolved = "anon"
        } else {
            return "orange"
        }
        return accountColors[resolved] ?? AccountPalette.defaultID(for: resolved)
    }

    func accountColor(_ key: String?) -> Color {
        AccountPalette.color(accountColorKey(key))
    }

    func setAccountColor(id: String, for key: String) {
        var map = accountColors
        map[key] = id
        accountColors = map
        defaults.set(map, forKey: Self.accountColorsKey)
    }

    private func syncAccounts() async {
        var list: [SniffiesAccountInfo] = []
        for (index, client) in sniffiesClients.enumerated() {
            if !(await client.signedIn) { continue }
            let signedInEmail = await client.email
            let email = signedInEmail ?? "Sniffies account"
            let premium = await client.isPremium
            list.append(SniffiesAccountInfo(key: "s\(index + 1)", slot: index + 1, email: email, premium: premium, isAnon: false))
        }
        sniffiesAccounts = list
        let anonSignedIn = await sniffiesAnon.signedIn
        hasAnonymousBurner = anonSignedIn
        if anonymousMode && !anonSignedIn {
            anonymousMode = false
            defaults.set(false, forKey: "anonymousMode")
        }
        if let first = list.first {
            sniffiesEmail = first.email
        } else if anonymousMode {
            sniffiesEmail = Self.anonymousEmail
        } else {
            sniffiesEmail = nil
        }
        let grindrSignedIn = await grindr.signedIn
        if grindrSignedIn {
            grindrEmail = await grindr.email
        } else {
            grindrEmail = nil
        }
    }

    func inboxPinKey(for conversation: Conversation) -> String? {
        let key: String
        if conversation.source == .grindr {
            key = "grindr"
        } else {
            guard !conversation.accountKey.isEmpty, conversation.accountKey != "anon" else { return nil }
            key = conversation.accountKey
        }
        guard let account = fetchedInboxAccounts[key], !account.isEmpty,
              !conversation.conversationId.isEmpty else { return nil }
        // Length prefix makes the account/conversation boundary unambiguous.
        return "\(key):\(account.utf8.count):\(account)\(conversation.conversationId)"
    }

    func setInboxPinned(_ pinned: Bool, conversation: Conversation, expectedKey: String) {
        guard inboxPinKey(for: conversation) == expectedKey,
              conversations.contains(where: {
                  $0.source == conversation.source && $0.conversationId == conversation.conversationId
                      && $0.accountKey == conversation.accountKey
              }) else { return }
        if pinned { inboxPins.insert(expectedKey) } else { inboxPins.remove(expectedKey) }
        Keychain.save(inboxPins, as: Self.inboxPinsKey)
    }

    /// A call that came back 401 means that account's session is gone.
    private func noteAuthFailure(_ error: Error, _ source: Source, client: SniffiesClient? = nil) async {
        guard let api = error as? ApiError, api.status == 401 else { return }
        if source == .grindr {
            await grindr.logout()
            await syncAccounts()
            return
        }
        let failed = client ?? activeSniffies
        if failed === sniffiesAnon {
            // The burner ended. Keep every linked account.
            let wasOn = anonymousMode
            anonymousMode = false
            defaults.set(false, forKey: "anonymousMode")
            invalidateSniffiesInbox()
            cards.removeAll { $0.source == .sniffies && $0.accountKey == "anon" }
            await sniffiesAnon.logout()
            await syncAccounts()
            if wasOn { notice = "The anonymous profile ended. Sniffies signed it out." }
            if await hasAnySniffiesAccount {
                await refreshAll()
            } else {
                cards.removeAll { $0.source == .sniffies }
                gridLoadedOnce = false
            }
            return
        }
        let failedEmail = await failed.email
        invalidateSniffiesInbox()
        cards.removeAll { $0.source == .sniffies }
        await failed.logout()
        await syncAccounts()
        notice = "Sniffies signed \(failedEmail ?? "an account") out. Sign in again to use it."
        if await hasAnySniffiesAccount {
            await refreshAll()
        } else {
            gridLoadedOnce = false
        }
    }

    private func filtersChanged(from old: GridFilters) {
        guard filters != old else { return }
        defaults.set(try? JSONEncoder().encode(filters), forKey: "gridFilters")
        // Grindr applies most filters itself. Fetch it again, after typing settles.
        guard filters.grindrKey != grindrFilterKey, grindrEmail != nil else { return }
        filterRefetch?.cancel()
        filterRefetch = Task { [weak self] in
            try? await Task.sleep(for: .milliseconds(600))
            guard !Task.isCancelled else { return }
            await self?.refreshGrid()
        }
    }

    // MARK: Accounts

    func signIn(_ source: Source, email: String, password: String) async throws {
        switch source {
        case .sniffies:
            try await signInSniffies(email: email, password: password)
        case .grindr:
            try await grindr.login(email: email, password: password)
            await finishSignIn(.grindr)
        }
    }

    /// Link another Sniffies account into the first free slot (up to 7).
    func signInSniffies(email: String, password: String) async throws {
        let clean = email.trimmingCharacters(in: .whitespacesAndNewlines)
        if sniffiesAccounts.contains(where: { $0.email.lowercased() == clean.lowercased() }) {
            throw ApiError(status: 400, message: "That Sniffies account is already linked.")
        }
        var freeSlot: Int?
        for (index, client) in sniffiesClients.enumerated() {
            if await client.signedIn { continue }
            freeSlot = index + 1
            break
        }
        guard let slot = freeSlot else {
            throw ApiError(status: 400, message: "You can link up to \(Self.maxSniffiesAccounts) Sniffies accounts.")
        }
        let client = sniffiesClients[slot - 1]
        invalidateSniffiesInbox()
        try await client.login(email: clean, password: password)
        await finishSniffiesSignIn()
    }

    private func finishSniffiesSignIn() async {
        invalidateSniffiesInbox()
        cards.removeAll { $0.source == .sniffies }
        await syncAccounts()
        await refreshAll()
    }

    /// Send the text code Grindr asked for when an account needs a phone check.
    func sendGrindrCode(countryCode: String, phoneNumber: String) async throws -> String {
        try await grindr.sendVerificationCode(countryCode: countryCode, phoneNumber: phoneNumber)
    }

    /// Check the code Grindr texted, then finish the Grindr sign-in.
    func verifyGrindrCode(countryCode: String, phoneNumber: String, code: String) async throws {
        try await grindr.verifyCode(countryCode: countryCode, phoneNumber: phoneNumber, code: code)
        await finishSignIn(.grindr)
    }

    func cancelGrindrVerification() async {
        await grindr.clearVerification()
    }

    private func finishSignIn(_ source: Source) async {
        if source == .sniffies {
            await finishSniffiesSignIn()
            return
        }
        await syncAccounts()
        if source == .grindr, locationMode != .home, let point = livePoint {
            _ = try? await moveGrindr(lat: point.lat, lng: point.lng)
        }
        if source == .grindr { await refreshRightNow() }
        await refreshAll()
    }

    /// Sign out one linked Sniffies account (key "s1"..."s7" or "anon").
    func signOutSniffies(key: String) async {
        if key == "anon" {
            await disableAnonymousMode()
            return
        }
        guard let client = sniffiesClient(forKey: key), key != "grindr" else { return }
        if await client.signedIn { invalidateSniffiesInbox() }
        await client.logout()
        cards.removeAll { $0.source == .sniffies }
        await syncAccounts()
        if await hasAnySniffiesAccount {
            await refreshAll()
        } else {
            conversations.removeAll { $0.source == .sniffies }
            gridLoadedOnce = false
        }
        Task { await WidgetSync.shared.syncNow(model: self) }
    }

    /// Sign out a whole network (all Sniffies accounts) or Grindr.
    func signOut(_ source: Source) async {
        switch source {
        case .sniffies:
            for client in sniffiesClients { await client.logout() }
            await sniffiesAnon.endSession()
            anonymousMode = false
            defaults.set(false, forKey: "anonymousMode")
            clearSniffiesData()
        case .grindr:
            await grindr.logout()
            rightNowPost = nil
            rightNowRemaining = nil
            sharedAlbums = []
        }
        await syncAccounts()
        cards.removeAll { $0.source == source }
        conversations.removeAll { $0.source == source }
        Task { await WidgetSync.shared.syncNow(model: self) }
    }

    // MARK: Anonymous mode

    /// Save the anonymous burner from the browser setup. Does not summon it by itself.
    func saveAnonymousBurner(cookies: [String: String]) async throws {
        // Confirm with Sniffies on a throwaway client before anything is stored.
        let probe = SniffiesClient(session: nil) { _ in }
        try await probe.verifyAnonymousCookies(cookies: cookies)
        if anonymousMode { invalidateSniffiesInbox() }
        try await sniffiesAnon.loginWithCookies(cookies: cookies, email: Self.anonymousEmail)
        if anonymousMode { invalidateSniffiesInbox() }
        guard await sniffiesAnon.signedIn else {
            throw ApiError(status: 502, message: "Sniffies did not accept the anonymous profile.")
        }
        hasAnonymousBurner = true
    }

    /// Summon the anonymous profile. Linked accounts stay signed in and active.
    func enableAnonymousMode() async throws {
        guard await sniffiesAnon.signedIn else {
            throw ApiError(status: 400, message: "Create the anonymous profile first.")
        }
        guard !anonymousMode else { return }
        anonymousMode = true
        defaults.set(true, forKey: "anonymousMode")
        invalidateSniffiesInbox()
        cards.removeAll { $0.source == .sniffies && $0.accountKey == "anon" }
        await syncAccounts()
        await refreshAll()
    }

    /// Save the burner from the browser, then summon it.
    func enableAnonymousWithCookies(cookies: [String: String]) async throws {
        try await saveAnonymousBurner(cookies: cookies)
        try await enableAnonymousMode()
    }

    /// Terminate the anonymous profile, delete the burner, and refresh the linked accounts.
    func disableAnonymousMode() async {
        let wasOn = anonymousMode
        anonymousMode = false
        defaults.set(false, forKey: "anonymousMode")
        invalidateSniffiesInbox()
        cards.removeAll { $0.source == .sniffies && $0.accountKey == "anon" }
        await sniffiesAnon.endSession()
        await syncAccounts()
        if wasOn, await hasAnySniffiesAccount { await refreshAll() }
        Task { await WidgetSync.shared.syncNow(model: self) }
    }

    /// Delete the burner without changing Anonymous mode.
    func forgetAnonymousBurner() async {
        if anonymousMode {
            await disableAnonymousMode()
            return
        }
        await sniffiesAnon.endSession()
        hasAnonymousBurner = await sniffiesAnon.signedIn
    }

    func invalidateSniffiesInbox() {
        sniffiesInboxGeneration &+= 1
        communityPosts = []
        communityWarnings = []
        pendingChat = nil
        fetchedInboxAccounts = fetchedInboxAccounts.filter { $0.key == "grindr" }
        conversations.removeAll { $0.source == .sniffies }
        chatWarnings.removeAll { $0.hasPrefix("Sniffies") }
    }

    private func clearSniffiesData() {
        invalidateSniffiesInbox()
        cards.removeAll { $0.source == .sniffies }
        gridWarnings = []
        chatWarnings = []
        places = []
        placeWarnings = []
        communityPosts = []
        communityWarnings = []
        gridLoadedOnce = false
        blockedPairs = []
        blockedPairsWarning = nil
        blockedPairsLoading = false
        Task { await WidgetSync.shared.syncNow(model: self) }
    }

    // MARK: Blocked pairs

    /// Union the blocked pair list from every linked account, then try the
    /// anonymous profile and each linked account until one can load the profile.
    func loadBlockedPairs() async {
        guard !sniffiesAccounts.isEmpty else {
            blockedPairs = []
            blockedPairsWarning = "Sign in to a Sniffies account to see blocked pairs."
            return
        }
        guard !blockedPairsLoading else { return }
        blockedPairsLoading = true
        blockedPairsWarning = nil
        defer { blockedPairsLoading = false }
        let mains = sniffiesAccounts
        var ids: [String] = []
        var seen = Set<String>()
        var listWarnings: [String] = []
        for account in mains {
            guard let client = sniffiesClient(forKey: account.key), await client.signedIn else { continue }
            do {
                let fetched = try await client.blockedUserIds()
                for id in fetched where seen.insert(id).inserted { ids.append(id) }
            } catch {
                listWarnings.append("\(account.email): \(error.localizedDescription)")
                await noteAuthFailure(error, .sniffies, client: client)
            }
        }
        if ids.isEmpty {
            blockedPairs = []
            if !listWarnings.isEmpty { blockedPairsWarning = listWarnings.joined(separator: " ") }
            return
        }
        var candidates: [(key: String, client: SniffiesClient)] = []
        if await sniffiesAnon.signedIn { candidates.append(("anon", sniffiesAnon)) }
        for account in mains {
            guard let client = sniffiesClient(forKey: account.key), await client.signedIn else { continue }
            if !candidates.contains(where: { $0.client === client }) {
                candidates.append((account.key, client))
            }
        }
        guard !candidates.isEmpty else {
            blockedPairs = ids.map { BlockedPairProfile(userId: $0, profile: nil, error: "No linked account can load this profile right now.") }
            blockedPairsWarning = "Sign in a Sniffies account or summon the anonymous profile to load profile info for these blocked pairs."
            return
        }
        var results: [BlockedPairProfile] = []
        for start in stride(from: 0, to: ids.count, by: 4) {
            let chunk = Array(ids[start..<min(start + 4, ids.count)])
            let fetched = await withTaskGroup(of: (Int, BlockedPairProfile).self) { group in
                for (offset, id) in chunk.enumerated() {
                    group.addTask { [candidates] in
                        var lastMessage = "Profile info could not be loaded."
                        for candidate in candidates {
                            do {
                                let profile = try await candidate.client.profile(id, distance: nil)
                                return (offset, BlockedPairProfile(userId: id, profile: profile, error: nil, accountKey: candidate.key))
                            } catch {
                                lastMessage = error.localizedDescription
                            }
                        }
                        return (offset, BlockedPairProfile(userId: id, profile: nil, error: lastMessage, accountKey: nil))
                    }
                }
                var out: [(Int, BlockedPairProfile)] = []
                for await item in group { out.append(item) }
                return out.sorted { $0.0 < $1.0 }.map(\.1)
            }
            results.append(contentsOf: fetched)
        }
        blockedPairs = results
        var warnings = listWarnings
        if results.contains(where: { $0.profile == nil }) {
            warnings.append("Some blocked profiles could not be loaded.")
        }
        if !warnings.isEmpty { blockedPairsWarning = warnings.joined(separator: " ") }
    }

    // MARK: Location

    /// The point the grid is centred on, as (lat, lng).
    private func gridPoint() async -> (Double, Double)? {
        if locationMode != .home, let point = livePoint { return (point.lat, point.lng) }
        for account in sendableSniffiesAccounts() {
            if let client = sniffiesClient(forKey: account.key), let home = await client.homeCoords { return home }
        }
        return await sniffies.homeCoords
    }

    /// True when any linked account is set to the UK. Grindr locks accounts there.
    private func sniffiesCountryIsGB() async -> Bool {
        for client in sniffiesClients {
            if await client.signedIn, await client.country == "GB" { return true }
        }
        if anonymousMode, await sniffiesAnon.signedIn, await sniffiesAnon.country == "GB" { return true }
        return false
    }

    private func grindrGeohash() async throws -> String {
        if let point = await gridPoint() {
            let (lat, lng) = point
            if await sniffiesCountryIsGB() || Geohash.inUK(lat: lat, lng: lng) {
                throw ApiError(status: 400, message: "Grindr locks accounts when a location is set in the UK, so those profiles stay off this grid.")
            }
            return Geohash.encode(lat: lat, lng: lng)
        }
        if let saved = await grindr.savedGeohash { return saved }
        throw ApiError(status: 400, message: "Turn on Live location so Grindr knows where you are.")
    }

    private func moveGrindr(lat: Double, lng: Double) async throws -> String? {
        guard await grindr.signedIn else { return nil }
        if await sniffiesCountryIsGB() || Geohash.inUK(lat: lat, lng: lng) {
            return "Grindr locks accounts when a location is set in the UK, so Grindr stays where it was."
        }
        try await grindr.moveAccount(geohash: Geohash.encode(lat: lat, lng: lng))
        return nil
    }

    /// Use this phone's GPS and move both accounts there.
    func useLiveLocation() async {
        updatingLocation = true
        defer { updatingLocation = false }
        do {
            let here = try await locator.current()
            try await move(to: here.latitude, here.longitude, mode: .live)
        } catch {
            notice = error.localizedDescription
        }
    }

    /// Use a point chosen on the map, like the desktop app's map pin.
    func usePinnedLocation(lat: Double, lng: Double) async throws {
        updatingLocation = true
        defer { updatingLocation = false }
        guard (-90...90).contains(lat), (-180...180).contains(lng) else {
            throw ApiError(status: 400, message: "That point is not on the map.")
        }
        try await move(to: lat, lng, mode: .pin)
    }

    /// Move every linked account to a point and centre the grid there.
    private func move(to lat: Double, _ lng: Double, mode: LocationMode) async throws {
        for account in sendableSniffiesAccounts() {
            guard let client = sniffiesClient(forKey: account.key), await client.signedIn else { continue }
            try await client.moveAccount(lat: lat, lng: lng)
        }
        let warning = try await moveGrindr(lat: lat, lng: lng)
        livePoint = (lat, lng)
        locationMode = mode
        defaults.set(mode.rawValue, forKey: "locationMode")
        defaults.set(lat, forKey: "liveLat")
        defaults.set(lng, forKey: "liveLng")
        notice = warning
        await refreshGrid()
        Task { await WidgetSync.shared.syncNow(model: self) }
    }

    /// Where the map should open: the current point, else the account location.
    func mapStart() async -> (lat: Double, lng: Double)? {
        guard let point = await gridPoint() else { return nil }
        return (point.0, point.1)
    }

    /// Go back to the Sniffies account's own location.
    func useHomeLocation() async {
        locationMode = .home
        livePoint = nil
        defaults.set(LocationMode.home.rawValue, forKey: "locationMode")
        defaults.removeObject(forKey: "liveLat")
        defaults.removeObject(forKey: "liveLng")
        if let home = await activeSniffies.homeCoords {
            let (lat, lng) = home
            notice = (try? await moveGrindr(lat: lat, lng: lng)) ?? nil
        }
        await refreshGrid()
        Task { await WidgetSync.shared.syncNow(model: self) }
    }

    // MARK: Grid and chats

    func refreshAll() async {
        async let grid: Void = refreshGrid()
        async let chats: Void = refreshChats()
        _ = await (grid, chats)
    }

    func refreshGrid() async {
        guard signedInAnywhere else { return }
        guard !loadingGrid else {
            gridAgain = true   // e.g. filters changed mid-load: load once more when this one ends.
            return
        }
        repeat {
            gridAgain = false
            await loadGrid()
        } while gridAgain
    }

    private var gridAgain = false

    private func loadGrid() async {
        loadingGrid = true
        defer { loadingGrid = false; gridLoadedOnce = true }
        let previous = cards
        var all: [Card] = []
        var warnings: [String] = []
        let point = await gridPoint()
        for account in sendableSniffiesAccounts() {
            guard let client = sniffiesClient(forKey: account.key), await client.signedIn else { continue }
            do {
                var fetched = try await client.grid(at: point)
                for index in fetched.indices {
                    fetched[index].accountKey = account.key
                    if fetched[index].photo.isEmpty, let url = incomingPhotoURL(source: fetched[index].source, userId: fetched[index].id) {
                        fetched[index].photo = [url]
                    }
                }
                all += fetched
            } catch {
                warnings.append("Sniffies (\(account.email)): " + error.localizedDescription)
                await noteAuthFailure(error, .sniffies, client: client)
                // Keep the last grid instead of clearing it when a refresh fails.
                all += previous.filter { $0.source == .sniffies && $0.accountKey == account.key }
            }
        }
        if await grindr.signedIn {
            let wanted = filters
            do {
                var fetched = try await grindr.grid(geohash: try await grindrGeohash(), filters: wanted)
                for index in fetched.indices where fetched[index].photo.isEmpty {
                    if let url = incomingPhotoURL(source: fetched[index].source, userId: fetched[index].id) {
                        fetched[index].photo = [url]
                    }
                }
                all += fetched
                grindrFilterKey = wanted.grindrKey
            }
            catch {
                warnings.append("Grindr: " + error.localizedDescription)
                await noteAuthFailure(error, .grindr)
                all += previous.filter { $0.source == .grindr }
            }
        }
        // The same Sniffies person can show on several accounts. Keep one card,
        // preferring the one that has a photo.
        var merged: [String: Card] = [:]
        var order: [String] = []
        for card in all {
            let identity = "\(card.source.rawValue):\(card.id)"
            if var existing = merged[identity] {
                if existing.photo.isEmpty && !card.photo.isEmpty {
                    existing.photo = card.photo
                    existing.accountKey = card.accountKey
                }
                existing.unread = max(existing.unread, card.unread)
                existing.online = existing.online || card.online
                merged[identity] = existing
            } else {
                merged[identity] = card
                order.append(identity)
            }
        }
        all = order.compactMap { merged[$0] }
        all.sort { ($0.distanceMiles ?? .infinity) < ($1.distanceMiles ?? .infinity) }
        cards = all
        gridWarnings = warnings
        regrindViews()
    }

    func refreshChats() async {
        guard signedInAnywhere, !loadingChats else { return }
        loadingChats = true
        defer { loadingChats = false }
        // A switch-triggered refresh may find this pass busy. Retry against the
        // new session after the old pass exits instead of waiting for the poll.
        var generation: UInt64
        repeat {
            generation = sniffiesInboxGeneration
            await loadChats(generation: generation)
        } while generation != sniffiesInboxGeneration && signedInAnywhere && !Task.isCancelled
    }

    private func loadChats(generation: UInt64) async {
        var all: [Conversation] = []
        var warnings: [String] = []
        var fetchedAccounts: [String: String] = [:]
        for account in sendableSniffiesAccounts() {
            guard generation == sniffiesInboxGeneration else { return }
            guard let client = sniffiesClient(forKey: account.key), await client.signedIn else { continue }
            let accountID = await client.inboxAccountID
            do {
                var items = try await client.conversations()
                for index in items.indices {
                    items[index].accountKey = account.key
                    if items[index].photo.isEmpty, let url = incomingPhotoURL(source: .sniffies, userId: items[index].userId) {
                        items[index].photo = [url]
                    }
                }
                guard generation == sniffiesInboxGeneration else { return }
                all += items
                if let accountID, await client.inboxAccountID == accountID {
                    fetchedAccounts[account.key] = accountID
                }
            } catch {
                guard generation == sniffiesInboxGeneration else { return }
                warnings.append("Sniffies (\(account.email)): " + error.localizedDescription)
                await noteAuthFailure(error, .sniffies, client: client)
            }
        }
        guard generation == sniffiesInboxGeneration else { return }
        if await grindr.signedIn {
            let account = await grindr.inboxAccountID
            do {
                var items = try await grindr.conversations()
                for index in items.indices {
                    items[index].accountKey = "grindr"
                    if items[index].photo.isEmpty, let url = incomingPhotoURL(source: .grindr, userId: items[index].userId) {
                        items[index].photo = [url]
                    }
                }
                all += items
                if let account, await grindr.inboxAccountID == account { fetchedAccounts["grindr"] = account }
            } catch { warnings.append("Grindr: " + error.localizedDescription); await noteAuthFailure(error, .grindr) }
        }
        guard generation == sniffiesInboxGeneration else { return }
        fetchedInboxAccounts = fetchedAccounts
        all.sort { ($0.lastAt ?? .distantPast) > ($1.lastAt ?? .distantPast) }
        conversations = all
        chatWarnings = warnings
        regrindViews()
        await notifyNewMessages(all, generation: generation)
        guard generation == sniffiesInboxGeneration else { return }
        await checkAway(all, generation: generation)
        guard generation == sniffiesInboxGeneration else { return }
        Task { await WidgetSync.shared.handle(conversations: all, model: self, generation: generation) }
    }

    // MARK: Right Now and albums (Grindr)

    func refreshRightNow() async {
        guard await grindr.signedIn else {
            rightNowPost = nil
            rightNowRemaining = nil
            return
        }
        rightNowPost = try? await grindr.activeRightNowPost()
        rightNowRemaining = await grindr.rightNowEntitlements()
    }

    /// Create or edit your Right Now post. `hosting` adds the purple house emblem.
    func saveRightNow(text: String, hosting: Bool, photo: Data?) async throws {
        guard !rightNowBusy else { return }
        rightNowBusy = true
        defer { rightNowBusy = false }
        var mediaId: Int64?
        if let photo, !photo.isEmpty {
            mediaId = try await grindr.uploadRightNowMedia(photo).mediaId
        }
        if let current = rightNowPost {
            _ = try await grindr.updateRightNowPost(
                id: current.id, text: text, hosting: hosting, mediaId: mediaId,
                hidden: current.isActive ? nil : false
            )
        } else {
            _ = try await grindr.createRightNowPost(text: text, hosting: hosting, mediaId: mediaId)
        }
        await refreshRightNow()
    }

    func endRightNow() async throws {
        guard let current = rightNowPost, !rightNowBusy else { return }
        rightNowBusy = true
        defer { rightNowBusy = false }
        _ = try await grindr.updateRightNowPost(id: current.id, text: current.text, hosting: current.hosting, mediaId: nil, hidden: true)
        await refreshRightNow()
    }

    func setRightNowHosting(_ hosting: Bool) async throws {
        guard let current = rightNowPost, !rightNowBusy else { return }
        rightNowBusy = true
        defer { rightNowBusy = false }
        _ = try await grindr.updateRightNowPost(id: current.id, text: current.text, hosting: hosting, mediaId: nil)
        await refreshRightNow()
    }

    func ownGrindrAlbums(account: String) async throws -> [OwnedAlbum] {
        try await grindr.ownedAlbums(account: account)
    }

    func ownGrindrAlbumPhotos(account: String) async throws -> [DrawerPhoto] {
        try await grindr.drawerPhotos(albumAccount: account)
    }

    func createGrindrAlbum(_ name: String, account: String) async throws {
        try await grindr.createOwnedAlbum(name, account: account)
    }

    func addGrindrAlbumPhoto(_ photo: DrawerPhoto, to album: OwnedAlbum, account: String) async throws {
        guard photo.source == .grindr, let id = photo.grindrMediaId.flatMap({ Int64($0) }) else {
            throw ApiError(status: 400, message: "Choose a photo from your Grindr drawer.")
        }
        try await grindr.addOwnedAlbumPhoto(id, to: album.id, account: account)
    }

    func shareGrindrAlbum(_ album: OwnedAlbum, in target: ChatTarget, expiry: AlbumShareExpiry, account: String) async throws {
        guard album.shareable, target.source == .grindr, let recipient = Int64(target.userId) else {
            throw ApiError(status: 400, message: "This album cannot be shared in this chat.")
        }
        try await grindr.shareOwnedAlbum(album.id, with: recipient, expiry: expiry, account: account)
    }

    /// Refresh the list of albums other people shared with you.
    func loadAlbums() async throws {
        guard await grindr.signedIn else {
            sharedAlbums = []
            return
        }
        loadingAlbums = true
        defer { loadingAlbums = false }
        sharedAlbums = try await grindr.sharedAlbums()
    }

    /// Open a shared album. Falls back to blurred previews when the album is locked.
    func openAlbum(_ item: SharedAlbum) async throws -> AlbumDetail {
        var album: AlbumDetail?
        if item.viewable {
            do {
                album = try await grindr.album(item.albumId)
            } catch let error as ApiError where error.status == 403 {
                album = nil
            }
        }
        if let album, !album.content.isEmpty {
            await grindr.markAlbumViewed(item.albumId)
            return album
        }
        if let preview = await grindr.paywallAlbum(item.albumId, ownerId: item.ownerId), !preview.content.isEmpty {
            return preview
        }
        throw ApiError(status: 404, message: "This album is locked or has expired.")
    }

    /// Load Grindr's Recent Views list. Grindr decides what each plan can see.
    /// The list is cached for 30 seconds so opening the sheet does not refetch.
    func refreshGrindrViews(force: Bool = false) async {
        guard await grindr.signedIn else {
            rawViews = nil
            grindrViews = nil
            viewsWarning = nil
            viewsFetchedAt = nil
            return
        }
        if !force, let raw = rawViews, let at = viewsFetchedAt, Date().timeIntervalSince(at) < 30 {
            regrindViews()
            return
        }
        if loadingViews {
            // Wait for the request already running instead of returning empty.
            for _ in 0..<40 where loadingViews {
                try? await Task.sleep(for: .seconds(0.15))
            }
            regrindViews()
            return
        }
        loadingViews = true
        defer { loadingViews = false }
        do {
            rawViews = try await grindr.views()
            viewsFetchedAt = Date()
            viewsWarning = nil
            regrindViews()
        } catch {
            viewsWarning = error.localizedDescription
            await noteAuthFailure(error, .grindr)
        }
    }

    /// Re-run matching when the grid or chats change, so new profiles count
    /// even if they loaded after the views list.
    private func regrindViews() {
        guard let raw = rawViews else { return }
        grindrViews = matchedViews(raw)
    }

    /// Match locked viewers to Grindr profiles already loaded in the app.
    /// A match needs the same photo hash or the same profile id. It uses only
    /// data the app already fetched for the grid and chats. It does not fetch
    /// locked profiles by id.
    private func matchedViews(_ views: GrindrViews) -> GrindrViews {
        guard !views.locked.isEmpty else { return views }
        var byHash: [String: Card] = [:]
        var byId: [String: Card] = [:]
        let chatCards = conversations.filter { $0.source == .grindr }.map { card(for: $0) }
        let known = cards.filter { $0.source == .grindr } + chatCards
        for card in known {
            byId[card.id] = card
            for url in card.photo {
                let hash = url.lastPathComponent
                if !hash.isEmpty, byHash[hash] == nil { byHash[hash] = card }
            }
        }
        guard !byHash.isEmpty || !byId.isEmpty else { return views }
        var unlocked = views.unlocked
        var stillLocked: [ProfileViewer] = []
        for viewer in views.locked {
            let card = (viewer.photoHash.flatMap { byHash[$0] }) ?? byId[viewer.id]
            guard let card else {
                stillLocked.append(viewer)
                continue
            }
            unlocked.append(makeViewer(from: viewer, card: card,
                photo: viewer.photo.isEmpty ? card.photo : viewer.photo,
                distance: card.distanceMiles ?? viewer.distanceMiles))
        }
        return GrindrViews(total: views.total, unlocked: unlocked, locked: stillLocked)
    }

    private func makeViewer(from viewer: ProfileViewer, card: Card, photo: [URL], distance: Double?) -> ProfileViewer {
        ProfileViewer(
            id: card.id,
            name: card.name,
            age: card.age,
            photo: photo,
            online: card.online,
            locked: false,
            viewedCount: viewer.viewedCount,
            distanceMiles: distance,
            photoHash: viewer.photoHash,
            matched: true
        )
    }

    // MARK: Places and community

    func refreshPlaces() async {
        let client = activeSniffies
        guard await client.signedIn else {
            places = []
            placeWarnings = []
            return
        }
        guard !loadingPlaces else { return }
        loadingPlaces = true
        defer { loadingPlaces = false }
        do {
            places = try await client.places(at: await gridPoint())
            placeWarnings = []
        } catch {
            placeWarnings = ["Sniffies: " + error.localizedDescription]
            await noteAuthFailure(error, .sniffies, client: client)
        }
    }

    /// The account used for the community chat: the primary account when it is
    /// Premium, else the first Premium account, else the primary account.
    /// Reading and posting use the same account, so a sent post shows at once.
    var communityAccountKey: String? {
        let primaryKey = sniffiesAccounts.first?.key
        if let info = sniffiesAccounts.first(where: { $0.key == primaryKey && $0.premium })
            ?? sniffiesAccounts.first(where: { $0.premium })
            ?? sniffiesAccounts.first {
            return info.key
        }
        return anonymousMode ? "anon" : nil
    }

    private var communityClient: SniffiesClient {
        if let key = communityAccountKey, let client = sniffiesClient(forKey: key) { return client }
        return activeSniffies
    }

    func refreshCommunity() async {
        let generation = sniffiesInboxGeneration
        let client = communityClient
        let signedIn = await client.signedIn
        guard generation == sniffiesInboxGeneration, !Task.isCancelled else { return }
        guard signedIn else {
            communityPosts = []
            communityWarnings = []
            return
        }
        guard !loadingCommunity else { return }
        loadingCommunity = true
        defer { loadingCommunity = false }
        do {
            let fetched = try await client.community()
            guard generation == sniffiesInboxGeneration, !Task.isCancelled else { return }
            // Global Chat pulls back recent messages when a new one is added.
            // Keep the last two hours of posts we already showed too, so an
            // earlier "hey" stays above a later "hello" from the same person.
            let cutoff = Date().addingTimeInterval(-2 * 60 * 60)
            var byId: [String: CommunityPost] = [:]
            for post in communityPosts where (post.at ?? .distantPast) >= cutoff {
                byId[post.id] = post
            }
            for post in fetched {
                byId[post.id] = post
            }
            communityPosts = byId.values.sorted { ($0.at ?? .distantPast) < ($1.at ?? .distantPast) }
            communityWarnings = []
        } catch {
            guard generation == sniffiesInboxGeneration, !Task.isCancelled else { return }
            communityWarnings = ["Sniffies: " + error.localizedDescription]
            await noteAuthFailure(error, .sniffies, client: client)
        }
    }

    /// Community posting needs one linked Sniffies Premium account. Prefer the
    /// primary account when it is Premium, otherwise the first Premium one.
    private func premiumSniffiesClient(generation: UInt64) throws -> SniffiesClient {
        guard generation == sniffiesInboxGeneration else {
            throw ApiError(status: 409, message: "Sniffies session changed. Reopen this view.")
        }
        let premium = sniffiesAccounts.filter { $0.premium }
        let info = premium.first { $0.key == sniffiesAccounts.first?.key } ?? premium.first
        guard let info, let client = sniffiesClient(forKey: info.key) else {
            throw ApiError(status: 403, message: "Community sending needs a Sniffies Premium account.")
        }
        return client
    }

    func sendCommunity(_ text: String, generation: UInt64) async throws {
        let client = try premiumSniffiesClient(generation: generation)
        try await client.sendCommunity(text: text)
        if generation == sniffiesInboxGeneration { await refreshCommunity() }
    }

    /// One place with its Place Wall chat and checked-in people.
    func place(_ id: String) async throws -> PlaceDetail {
        try await activeSniffies.place(id)
    }

    func sendPlaceMessage(_ placeId: String, text: String) async throws -> PlaceDetail {
        try await activeSniffies.sendPlaceMessage(placeId: placeId, text: text)
    }

    // MARK: Away messages

    /// Away mode: when on, the AI answers incoming messages. There is no
    /// built-in prompt. Only the optional custom prompt and chat history go
    /// to the AI provider.
    private var awayInFlight: Set<String> = []

    func armAway() {
        defaults.set(Date().timeIntervalSince1970, forKey: "awayStart")
        defaults.removeObject(forKey: "awayHandled")
        defaults.removeObject(forKey: "awayStamps")
    }

    func disarmAway() {
        defaults.removeObject(forKey: "awayStart")
        defaults.removeObject(forKey: "awayHandled")
        defaults.removeObject(forKey: "awayStamps")
    }

    func awaySettings(enabledOnly: Bool = true) -> AwaySettings? {
        let d = UserDefaults.standard
        if enabledOnly && !d.bool(forKey: "awayEnabled") { return nil }
        let key = (Keychain.load(String.self, as: "awayKey") ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        guard !key.isEmpty else { return nil }
        let raw = d.string(forKey: "awayProvider") ?? AwayProvider.auto.rawValue
        return AwaySettings(
            key: key,
            provider: AwayProvider(rawValue: raw) ?? .auto,
            model: (d.string(forKey: "awayModel") ?? "").trimmingCharacters(in: .whitespacesAndNewlines),
            customBase: (d.string(forKey: "awayBase") ?? "").trimmingCharacters(in: .whitespacesAndNewlines),
            prompt: (d.string(forKey: "awayPrompt") ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        )
    }

    private func awayStart() -> Date? {
        let d = UserDefaults.standard
        guard awaySettings() != nil else { return nil }
        if let t = d.object(forKey: "awayStart") as? Double {
            return Date(timeIntervalSince1970: t)
        }
        // First check after turning away mode on: start now, never answer old mail.
        d.set(Date().timeIntervalSince1970, forKey: "awayStart")
        d.removeObject(forKey: "awayHandled")
        d.removeObject(forKey: "awayStamps")
        return nil
    }

    func testAway() async {
        guard let settings = awaySettings(enabledOnly: false) else {
            notice = "Add your AI API key first."
            return
        }
        do {
            let reply = try await AwayAI.reply(to: [AwayTurn(role: "user", content: "Hello")], settings: settings)
            notice = "AI reply works: \(reply)"
        } catch {
            notice = "AI reply failed: \(error.localizedDescription)"
        }
    }

    // MARK: Individual AI toggle

    /// True when this chat's own AI switch is on. The individual master
    /// switch only shows the per-chat switches; this remembers each one.
    func isIndividualAI(_ conversationId: String?) -> Bool {
        guard let conversationId else { return false }
        return individualChats.contains(conversationId)
    }

    /// Turn the per-chat AI switch on or off for one conversation.
    func toggleIndividualAI(_ conversationId: String) {
        let d = UserDefaults.standard
        var on = individualChats
        var starts = d.dictionary(forKey: "individualAIStart") as? [String: Double] ?? [:]
        var handled = d.dictionary(forKey: "awayHandled") as? [String: String] ?? [:]
        if on.contains(conversationId) {
            on.remove(conversationId)
            starts.removeValue(forKey: conversationId)
        } else {
            on.insert(conversationId)
            // Start from now: do not answer old mail in this chat.
            starts[conversationId] = Date().timeIntervalSince1970
            handled.removeValue(forKey: conversationId)
        }
        individualChats = on
        d.set(Array(on).sorted(), forKey: "individualAIOn")
        d.set(starts, forKey: "individualAIStart")
        d.set(handled, forKey: "awayHandled")
    }

    /// Restart the clock for every per-chat AI switch when the individual
    /// master switch is turned on. Old messages stay unanswered.
    func rearmIndividualAI() {
        let d = UserDefaults.standard
        let now = Date().timeIntervalSince1970
        var starts = d.dictionary(forKey: "individualAIStart") as? [String: Double] ?? [:]
        var handled = d.dictionary(forKey: "awayHandled") as? [String: String] ?? [:]
        for id in individualChats {
            starts[id] = now
            handled.removeValue(forKey: id)
        }
        d.set(starts, forKey: "individualAIStart")
        d.set(handled, forKey: "awayHandled")
    }

    private func individualAwayStart(_ conversationId: String) -> Date? {
        let d = UserDefaults.standard
        guard d.bool(forKey: "individualAIEnabled"), isIndividualAI(conversationId) else { return nil }
        if let t = (d.dictionary(forKey: "individualAIStart") as? [String: Double])?[conversationId] {
            return Date(timeIntervalSince1970: t)
        }
        // No timestamp: start now, never answer old mail.
        var starts = d.dictionary(forKey: "individualAIStart") as? [String: Double] ?? [:]
        starts[conversationId] = Date().timeIntervalSince1970
        d.set(starts, forKey: "individualAIStart")
        return nil
    }

    private var individualAIOn: Bool {
        let d = UserDefaults.standard
        return d.bool(forKey: "individualAIEnabled") && awaySettings(enabledOnly: false) != nil
    }

    /// Check the inbox for new incoming messages and let the AI answer them.
    private func checkAway(_ list: [Conversation], generation: UInt64) async {
        let d = UserDefaults.standard
        let globalOn = awaySettings() != nil
        let individualOn = individualAIOn
        guard globalOn || individualOn else { return }
        if globalOn, awayStart() == nil { return }
        var stamps = d.dictionary(forKey: "awayStamps") as? [String: String] ?? [:]
        var changed = false
        for convo in list {
            guard generation == sniffiesInboxGeneration else { return }
            let convoId = convo.conversationId
            let individual = individualOn && isIndividualAI(convoId)
            guard individual || globalOn else { continue }
            let stamp = "\(convo.lastAt?.timeIntervalSince1970 ?? 0)|\(convo.preview)|\(convo.unread)|\(convo.mine)"
            guard stamps[convoId] != stamp else { continue }
            stamps[convoId] = stamp
            changed = true
            guard !convo.mine else { continue }
            let target = chatTarget(for: convo)
            do {
                let thread = try await self.thread(target)
                guard generation == sniffiesInboxGeneration else { return }
                await awayReply(conversationId: convoId, target: target, messages: thread.messages, inboxGeneration: generation)
            } catch {
                // Try this chat again on the next inbox poll.
                stamps.removeValue(forKey: convoId)
                changed = true
            }
        }
        if changed, generation == sniffiesInboxGeneration { d.set(stamps, forKey: "awayStamps") }
    }

    /// Called by an open chat too, so a reply goes out without waiting for
    /// the 20-second inbox poll.
    func awayRespond(target: ChatTarget, messages: [Message]) async {
        guard isCurrentChat(target) else { return }
        guard let convoId = target.conversationId else { return }
        let individual = individualAIOn && isIndividualAI(convoId)
        guard individual || awaySettings() != nil else { return }
        await awayReply(conversationId: convoId, target: target, messages: messages)
    }

    private func awayReply(conversationId: String, target: ChatTarget, messages: [Message], inboxGeneration: UInt64? = nil) async {
        let d = UserDefaults.standard
        let individual = individualAIOn && isIndividualAI(conversationId)
        let settings: AwaySettings?
        let start: Date?
        if individual {
            // Per-chat AI works even when Away messages is off. It uses the
            // same provider, key, model and custom prompt.
            settings = awaySettings(enabledOnly: false)
            start = individualAwayStart(conversationId)
        } else {
            settings = awaySettings()
            start = awayStart()
        }
        guard let settings, let start else { return }
        guard !awayInFlight.contains(conversationId) else { return }
        guard let lastIncoming = messages.last(where: { !$0.mine }) else { return }
        if let at = lastIncoming.at, at < start { return }
        let handled = d.dictionary(forKey: "awayHandled") as? [String: String] ?? [:]
        guard handled[conversationId] != lastIncoming.id else { return }
        let turns = AwayAI.turns(from: messages)
        guard !turns.isEmpty else { return }
        awayInFlight.insert(conversationId)
        defer { awayInFlight.remove(conversationId) }
        do {
            let reply = try await AwayAI.reply(to: turns, settings: settings)
            guard isCurrentChat(target), inboxGeneration == nil || inboxGeneration == sniffiesInboxGeneration else { return }
            _ = try await send(reply, to: target)
            guard isCurrentChat(target), inboxGeneration == nil || inboxGeneration == sniffiesInboxGeneration else { return }
            var updated = handled
            updated[conversationId] = lastIncoming.id
            d.set(updated, forKey: "awayHandled")
            if let index = conversations.firstIndex(where: { $0.conversationId == conversationId }) {
                conversations[index].preview = reply
                conversations[index].lastAt = Date()
                conversations[index].mine = true
                conversations[index].unread = 0
            }
        } catch {
            guard isCurrentChat(target), inboxGeneration == nil || inboxGeneration == sniffiesInboxGeneration else { return }
            notice = "Away reply failed: \(error.localizedDescription)"
        }
    }

    func chatTarget(for convo: Conversation) -> ChatTarget {
        ChatTarget(
            conversationId: convo.conversationId,
            userId: convo.userId,
            source: convo.source,
            title: convo.name.isEmpty ? (convo.age.map(String.init) ?? convo.source.label) : convo.name,
            photo: convo.photo,
            sniffiesGeneration: convo.source == .sniffies ? sniffiesInboxGeneration : nil,
            accountKey: convo.source == .sniffies ? (convo.accountKey.isEmpty ? nil : convo.accountKey) : nil
        )
    }

    /// Build a chat for the same person under another linked Sniffies account.
    /// Uses that account's existing chat when loaded, else starts a new chat.
    func switchAccount(_ target: ChatTarget, to key: String) -> ChatTarget? {
        guard target.source == .sniffies,
              sendableSniffiesAccounts().contains(where: { $0.key == key }) else { return nil }
        let convo = conversations.first {
            $0.source == .sniffies && $0.userId == target.userId && $0.accountKey == key
        }
        var switched = target
        switched.accountKey = key
        switched.conversationId = convo?.conversationId
        if let convo {
            switched.photo = convo.photo
            switched.title = convo.name.isEmpty
                ? (convo.age.map(String.init) ?? Source.sniffies.label) : convo.name
        }
        switched.sniffiesGeneration = sniffiesInboxGeneration
        return switched
    }

    // MARK: Bark alerts

    /// Send a Bark push alert for each new incoming message. The first inbox
    /// load is a quiet seed, so old chats do not notify.
    private func notifyNewMessages(_ list: [Conversation], generation: UInt64) async {
        let defaults = UserDefaults.standard
        let seen = defaults.dictionary(forKey: "barkSeen") as? [String: String] ?? [:]
        let seeded = defaults.bool(forKey: "barkSeeded")
        var updated = seen
        var fresh: [Conversation] = []
        for convo in list {
            let stamp = "\(convo.lastAt?.timeIntervalSince1970 ?? 0)|\(convo.preview)|\(convo.unread)|\(convo.mine)"
            guard seen[convo.conversationId] != stamp else { continue }
            if seeded && !convo.mine && convo.unread > 0 { fresh.append(convo) }
            updated[convo.conversationId] = stamp
        }
        if updated != seen { defaults.set(updated, forKey: "barkSeen") }
        if !seeded {
            defaults.set(true, forKey: "barkSeeded")
            return
        }
        let key = (defaults.string(forKey: "barkKey") ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let server = defaults.string(forKey: "barkServer") ?? ""
        let enabled = defaults.object(forKey: "barkEnabled") as? Bool ?? true
        let showPreview = defaults.object(forKey: "barkShowPreview") as? Bool ?? true
        guard enabled, !key.isEmpty else { return }
        for convo in fresh {
            guard generation == sniffiesInboxGeneration else { return }
            let title = convo.name.isEmpty
                ? (convo.age.map { "\($0) · \(convo.source.label)" } ?? convo.source.label)
                : convo.name
            let preview = convo.preview.trimmingCharacters(in: .whitespacesAndNewlines)
            let body = showPreview && !preview.isEmpty ? preview : "New message"
            _ = await Self.sendBark(key: key, server: server, title: title, body: body)
        }
    }

    /// Bark push API v2: POST <server>/push with a JSON body.
    /// Accepts a raw push key or the example URL from the Bark home screen.
    /// A raw key can target a self-hosted server; the public server is the default.
    static func sendBark(key: String, server: String = "", title: String, body: String) async -> (ok: Bool, message: String) {
        let input = key.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !input.isEmpty else {
            return (false, "Enter your Bark push key first.")
        }
        var base = "https://api.day.app"
        var deviceKey = input
        if let url = URL(string: input), let scheme = url.scheme?.lowercased(),
           scheme == "http" || scheme == "https", let host = url.host, !host.isEmpty {
            var comps = URLComponents()
            comps.scheme = scheme
            comps.host = host
            comps.port = url.port
            base = comps.string ?? "\(scheme)://\(host)"
            deviceKey = url.pathComponents.filter { $0 != "/" && !$0.isEmpty }.first ?? ""
        } else {
            var candidate = server.trimmingCharacters(in: .whitespacesAndNewlines)
            if candidate.isEmpty { candidate = "https://api.day.app" }
            if !candidate.contains("://") { candidate = "https://\(candidate)" }
            guard let su = URL(string: candidate), let scheme = su.scheme?.lowercased(),
                  scheme == "http" || scheme == "https", let host = su.host, !host.isEmpty else {
                return (false, "Enter a valid Bark server URL, such as https://api.day.app.")
            }
            var path = su.path
            while path.hasSuffix("/") { path.removeLast() }
            if path == "/" { path = "" }
            let port = su.port.map { ":\($0)" } ?? ""
            base = "\(scheme)://\(host)\(port)\(path)"
        }
        guard !deviceKey.isEmpty else {
            return (false, "Paste the Bark push key or the example URL from the Bark home screen.")
        }
        // The APNs Device Token in Bark settings is not the push key. Reject it clearly.
        if deviceKey.count >= 32 && deviceKey.allSatisfy({ $0.isHexDigit }) {
            return (false, "That looks like the Device Token from Bark settings. Use the push key or example URL from the Bark home screen instead.")
        }
        let encodedKey = deviceKey.addingPercentEncoding(withAllowedCharacters: .urlPathAllowed) ?? deviceKey
        guard let url = URL(string: base + "/" + encodedKey) else {
            return (false, "Enter a valid Bark server URL.")
        }
        // Post the key in the URL path, not /push. A self-hosted Bark server
        // reads the second path part as body text, so /push showed "push" as
        // every message. This form works on api.day.app and self-hosted servers.
        let payload: [String: Any] = [
            "title": title,
            "body": body,
            "group": "OpenGriffies"
        ]
        var request = URLRequest(url: url)
        request.httpMethod = "POST"
        request.setValue("application/json; charset=utf-8", forHTTPHeaderField: "Content-Type")
        request.timeoutInterval = 15
        do {
            request.httpBody = try JSONSerialization.data(withJSONObject: payload)
            let (data, response) = try await URLSession.shared.data(for: request)
            let status = (response as? HTTPURLResponse)?.statusCode ?? 0
            let json = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any]
            let code = (json?["code"] as? Int) ?? (json?["code"] as? NSNumber)?.intValue
            if status == 200 && (code == nil || code == 200) {
                return (true, "Sent a test alert to Bark.")
            }
            let apiMessage = (json?["message"] as? String ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            if apiMessage.contains("device token from database") || status == 404 {
                return (false, "Bark did not recognize this push key. Copy the push key or example URL from the Bark home screen. Do not use the Device Token from Bark settings.")
            }
            if !apiMessage.isEmpty {
                return (false, "Bark error: \(apiMessage)")
            }
            return (false, "Could not send the Bark alert (HTTP \(status)). Check the push key and server.")
        } catch {
            return (false, "Could not reach the Bark server: \(error.localizedDescription)")
        }
    }

    func testBark() async {
        let defaults = UserDefaults.standard
        let key = (defaults.string(forKey: "barkKey") ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let server = defaults.string(forKey: "barkServer") ?? ""
        guard !key.isEmpty else {
            notice = "Enter your Bark push key first."
            return
        }
        let result = await Self.sendBark(key: key, server: server, title: "OpenGriffies", body: "Message alerts are working.")
        notice = result.message
    }

    // MARK: Incoming photos -> profile

    private func incomingKey(_ source: Source, _ userId: String) -> String {
        "\(source.rawValue):\(userId)"
    }

    private func loadIncomingPhotos() {
        guard let data = defaults.data(forKey: Self.incomingPhotosKey),
              let saved = try? JSONDecoder().decode([String: [String]].self, from: data) else { return }
        incomingPhotos = saved
    }

    private func saveIncomingPhotos() {
        if let data = try? JSONEncoder().encode(incomingPhotos) {
            defaults.set(data, forKey: Self.incomingPhotosKey)
        }
    }

    func incomingPhotoURLs(source: Source, userId: String) -> [String] {
        incomingPhotos[incomingKey(source, userId)] ?? []
    }

    func incomingPhotoURL(source: Source, userId: String) -> URL? {
        incomingPhotoURLs(source: source, userId: userId).first.flatMap(URL.init(string:))
    }

    private func photoOrIncoming(_ photo: [URL], source: Source, userId: String) -> [URL] {
        if !photo.isEmpty { return photo }
        return incomingPhotoURL(source: source, userId: userId).map { [$0] } ?? []
    }

    /// Add every photo a person sent in chat to their profile photo list
    /// (newest first). Called after a thread loads; cheap and repeatable.
    private func recordIncomingPhotos(in messages: [Message], target: ChatTarget) {
        let key = incomingKey(target.source, target.userId)
        var list = incomingPhotos[key] ?? []
        var changed = false
        for message in messages where !message.mine && !message.image.isEmpty {
            guard let url = message.image.first?.absoluteString, !list.contains(url) else { continue }
            list.insert(url, at: 0)
            changed = true
        }
        guard changed else { return }
        incomingPhotos[key] = list
        saveIncomingPhotos()
        guard let primary = incomingPhotoURL(source: target.source, userId: target.userId) else { return }
        for index in cards.indices where cards[index].source == target.source && cards[index].id == target.userId && cards[index].photo.isEmpty {
            cards[index].photo = [primary]
        }
        for index in conversations.indices where conversations[index].source == target.source && conversations[index].userId == target.userId && conversations[index].photo.isEmpty {
            conversations[index].photo = [primary]
        }
    }

    private func mergeIncomingPhotos(into profile: Profile, source: Source, userId: String) -> Profile {
        var merged = profile
        let urls = incomingPhotoURLs(source: source, userId: userId)
        guard !urls.isEmpty else { return merged }
        var seen = Set<String>()
        var groups: [[URL]] = []
        for group in merged.photos {
            guard let first = group.first else { continue }
            if seen.insert(first.absoluteString).inserted { groups.append(group) }
        }
        if groups.isEmpty {
            merged.photos = urls.compactMap { URL(string: $0) }.map { [$0] }
            return merged
        }
        for text in urls {
            guard let url = URL(string: text) else { continue }
            if seen.insert(url.absoluteString).inserted { groups.append([url]) }
        }
        merged.photos = groups
        return merged
    }

    // MARK: Cards and profiles

    /// A card for a conversation row, so tapping its photo opens the profile.
    func card(for convo: Conversation) -> Card {
        Card(
            id: convo.userId,
            source: convo.source,
            name: convo.name,
            age: convo.age,
            distanceMiles: nil,
            online: convo.online,
            photo: photoOrIncoming(convo.photo, source: convo.source, userId: convo.userId),
            blurb: "",
            conversationId: convo.conversationId,
            unread: convo.unread,
            accountKey: convo.source == .sniffies ? convo.accountKey : ""
        )
    }

    /// A card for a chat target, so tapping the chat's avatar opens the profile.
    func card(for target: ChatTarget) -> Card {
        if let existing = cards.first(where: { $0.id == target.userId && $0.source == target.source }) {
            var card = existing
            if let convoId = target.conversationId { card.conversationId = convoId }
            if !target.photo.isEmpty { card.photo = target.photo }
            card.photo = photoOrIncoming(card.photo, source: card.source, userId: card.id)
            if card.accountKey.isEmpty, let key = target.accountKey { card.accountKey = key }
            return card
        }
        if let convo = conversations.first(where: {
            $0.userId == target.userId && $0.source == target.source
                && (target.accountKey == nil || $0.accountKey == target.accountKey || $0.accountKey.isEmpty)
        }) ?? conversations.first(where: { $0.userId == target.userId && $0.source == target.source }) {
            var card = card(for: convo)
            if let convoId = target.conversationId { card.conversationId = convoId }
            if !target.photo.isEmpty { card.photo = target.photo }
            if card.accountKey.isEmpty, let key = target.accountKey { card.accountKey = key }
            return card
        }
        return Card(
            id: target.userId,
            source: target.source,
            name: target.title,
            age: nil,
            distanceMiles: nil,
            online: false,
            photo: photoOrIncoming(target.photo, source: target.source, userId: target.userId),
            blurb: "",
            conversationId: target.conversationId,
            unread: 0,
            accountKey: target.accountKey ?? ""
        )
    }

    /// Card for a blocked-pair row, so it can open the profile screen.
    func cardForBlockedPair(_ pair: BlockedPairProfile) -> Card {
        let profile = pair.profile
        let photo = profile?.photos.first ?? incomingPhotoURL(source: .sniffies, userId: pair.userId).map { [$0] } ?? []
        let conversation = conversations.first { $0.source == .sniffies && $0.userId == pair.userId }
        return Card(
            id: pair.userId,
            source: .sniffies,
            name: profile?.name ?? "",
            age: profile?.age,
            distanceMiles: profile?.distanceMiles,
            online: profile?.online ?? false,
            photo: photo,
            blurb: profile?.blurb ?? "",
            conversationId: conversation?.conversationId,
            unread: 0,
            accountKey: pair.accountKey ?? conversation?.accountKey ?? (sniffiesAccounts.first?.key ?? "")
        )
    }

    func profile(for card: Card) async throws -> Profile {
        let fetched: Profile
        switch card.source {
        case .sniffies:
            fetched = try await sniffiesProfile(card: card)
        case .grindr:
            fetched = try await grindr.profile(card.id, card: card)
        }
        return mergeIncomingPhotos(into: fetched, source: card.source, userId: card.id)
    }

    /// Try the card's account first, then every linked account, then the
    /// anonymous profile if summoned. A blocked profile can load this way
    /// when at least one linked account can still see it.
    private func sniffiesProfile(card: Card) async throws -> Profile {
        var candidates: [SniffiesClient] = []
        if !card.accountKey.isEmpty, let preferred = sniffiesClient(forKey: card.accountKey) {
            candidates.append(preferred)
        }
        for account in sendableSniffiesAccounts() {
            guard let client = sniffiesClient(forKey: account.key) else { continue }
            if !candidates.contains(where: { $0 === client }) { candidates.append(client) }
        }
        if await sniffiesAnon.signedIn, !candidates.contains(where: { $0 === sniffiesAnon }) {
            candidates.append(sniffiesAnon)
        }
        for client in sniffiesClients where !candidates.contains(where: { $0 === client }) {
            if await client.signedIn { candidates.append(client) }
        }
        guard !candidates.isEmpty else { throw ApiError.signIn(.sniffies) }
        var lastError: Error = ApiError.signIn(.sniffies)
        for client in candidates {
            if !(await client.signedIn) { continue }
            do {
                return try await client.profile(card.id, distance: card.distanceMiles)
            } catch {
                lastError = error
            }
        }
        throw lastError
    }

    func isCurrentChat(_ target: ChatTarget) -> Bool {
        target.source != .sniffies || target.sniffiesGeneration == sniffiesInboxGeneration
    }

    private func sniffiesFor(_ generation: UInt64?) throws -> SniffiesClient {
        guard generation == sniffiesInboxGeneration else {
            throw ApiError(status: 409, message: "Sniffies session changed. Reopen this view.")
        }
        return activeSniffies
    }

    /// Client that sends and reads this chat: the target's account when set.
    private func sniffiesForTarget(_ target: ChatTarget) throws -> SniffiesClient {
        guard target.sniffiesGeneration == sniffiesInboxGeneration else {
            throw ApiError(status: 409, message: "Sniffies session changed. Reopen this view.")
        }
        if let key = target.accountKey, !key.isEmpty, let client = sniffiesClient(forKey: key) {
            return client
        }
        return activeSniffies
    }

    func thread(_ target: ChatTarget) async throws -> Thread {
        guard let convoId = target.conversationId else { return Thread(messages: [], theirReadId: nil) }
        let result: Thread
        switch target.source {
        case .sniffies:
            let client = try sniffiesForTarget(target)
            result = try await client.thread(convoId)
        case .grindr:
            result = try await grindr.thread(convoId)
        }
        recordIncomingPhotos(in: result.messages, target: target)
        return result
    }

    func send(_ text: String, to target: ChatTarget) async throws -> String? {
        switch target.source {
        case .sniffies: return try await sniffiesForTarget(target).send(conversationId: target.conversationId, userId: target.userId, text: text)
        case .grindr: return try await grindr.send(conversationId: target.conversationId, userId: target.userId, text: text)
        }
    }

    func sendPhoto(_ data: Data, to target: ChatTarget, takenOnGrindr: Bool = false) async throws -> String? {
        // Decode and resize off the main thread so a big photo does not freeze the UI.
        let jpeg = try await Task.detached(priority: .userInitiated) {
            try ImagePrep.jpeg(data)
        }.value
        switch target.source {
        case .sniffies: return try await sniffiesForTarget(target).sendPhoto(conversationId: target.conversationId, userId: target.userId, jpeg: jpeg)
        case .grindr: return try await grindr.sendPhoto(conversationId: target.conversationId, userId: target.userId, jpeg: jpeg, takenOnGrindr: takenOnGrindr)
        }
    }

    func markRead(_ target: ChatTarget, lastIncoming: Message) async {
        guard let convoId = target.conversationId else { return }
        switch target.source {
        case .sniffies:
            guard let client = try? sniffiesForTarget(target) else { return }
            await client.markRead(conversationId: convoId, userId: target.userId, messageId: lastIncoming.id)
        case .grindr: await grindr.markRead(conversationId: convoId, messageId: lastIncoming.id)
        }
        guard isCurrentChat(target) else { return }
        if let index = conversations.firstIndex(where: {
            $0.source == target.source && $0.conversationId == convoId
                && (target.source != .sniffies || $0.accountKey == (target.accountKey ?? $0.accountKey))
        }) {
            conversations[index].unread = 0
        }
    }

    func block(_ card: Card) async throws {
        switch card.source {
        case .sniffies:
            let client = card.accountKey.isEmpty ? activeSniffies : (sniffiesClient(forKey: card.accountKey) ?? activeSniffies)
            try await client.block(card.id)
        case .grindr: try await grindr.block(card.id)
        }
        cards.removeAll { $0.id == card.id && $0.source == card.source }
    }

    /// An existing chat with this person, so a profile can open it.
    func chatTarget(for card: Card, profile: Profile?) -> ChatTarget {
        let convo: Conversation? = {
            if card.source == .sniffies, !card.accountKey.isEmpty {
                if let match = conversations.first(where: {
                    $0.source == .sniffies && $0.userId == card.id && $0.accountKey == card.accountKey
                }) { return match }
            }
            return conversations.first { $0.source == card.source && $0.userId == card.id }
        }()
        let convoId = card.conversationId ?? convo?.conversationId ?? profile?.conversationId
        let title = card.name.isEmpty ? (card.age.map(String.init) ?? card.source.label) : card.name
        let key: String? = card.source == .sniffies
            ? (card.accountKey.isEmpty ? convo?.accountKey : card.accountKey)
            : nil
        return ChatTarget(conversationId: convoId, userId: card.id, source: card.source, title: title, photo: card.photo,
                          sniffiesGeneration: card.source == .sniffies ? sniffiesInboxGeneration : nil,
                          accountKey: key)
    }

    // MARK: Harem

    private var haremDir: URL {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0]
        let dir = base.appendingPathComponent("Harem", isDirectory: true)
        if !FileManager.default.fileExists(atPath: dir.path) {
            try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        }
        return dir
    }

    private var haremIndex: URL { haremDir.appendingPathComponent("harem.json") }

    func haremPhotoPath(_ name: String) -> String {
        haremDir.appendingPathComponent(name).path
    }

    private func loadHarem() {
        guard let data = try? Data(contentsOf: haremIndex),
              let saved = try? JSONDecoder().decode([HaremProfile].self, from: data) else { return }
        harem = saved
    }

    private func saveHarem() {
        guard let data = try? JSONEncoder().encode(harem) else { return }
        try? data.write(to: haremIndex, options: .atomic)
    }

    func isHared(_ card: Card) -> Bool {
        harem.contains { $0.userId == card.id && $0.source == card.source }
    }

    func isHared(userId: String, source: Source) -> Bool {
        harem.contains { $0.userId == userId && $0.source == source }
    }

    /// Heart or un-heart a profile. Hearting saves a local copy of the photo
    /// and profile details, so the Harem entry survives a block or deletion.
    func toggleHarem(card: Card, profile: Profile?) async {
        if let index = harem.firstIndex(where: { $0.userId == card.id && $0.source == card.source }) {
            let item = harem.remove(at: index)
            deleteHaremPhotos(item)
            saveHarem()
            return
        }
        var detail = profile
        if detail == nil { detail = try? await self.profile(for: card) }
        let groups: [[URL]]
        if let photos = detail?.photos, !photos.isEmpty {
            groups = photos
        } else {
            groups = card.photo.isEmpty ? [] : [card.photo]
        }
        let safeId = card.id.filter { $0.isLetter || $0.isNumber }
        var files: [String] = []
        for (index, group) in groups.prefix(8).enumerated() {
            for url in group {
                guard let data = try? await Self.fetchPhotoData(url), !data.isEmpty else { continue }
                let name = "\(card.source.rawValue)-\(safeId)-\(index).jpg"
                let path = haremDir.appendingPathComponent(name)
                if (try? data.write(to: path, options: .atomic)) != nil {
                    files.append(name)
                    break
                }
            }
        }
        let cleanedName = (detail?.name ?? card.name).trimmingCharacters(in: .whitespacesAndNewlines)
        let item = HaremProfile(
            userId: card.id,
            source: card.source,
            name: cleanedName,
            age: detail?.age ?? card.age,
            distanceMiles: detail?.distanceMiles ?? card.distanceMiles,
            online: detail?.online ?? card.online,
            blurb: detail?.blurb ?? card.blurb,
            stats: detail?.stats ?? [],
            photos: files,
            savedAt: Date()
        )
        harem.insert(item, at: 0)
        saveHarem()
    }

    func removeHared(_ item: HaremProfile) {
        harem.removeAll { $0.id == item.id }
        deleteHaremPhotos(item)
        saveHarem()
    }

    private func deleteHaremPhotos(_ item: HaremProfile) {
        for name in item.photos {
            try? FileManager.default.removeItem(at: haremDir.appendingPathComponent(name))
        }
    }

    static func fetchPhotoData(_ url: URL) async throws -> Data {
        var request = URLRequest(url: url)
        request.timeoutInterval = 30
        request.setValue("opengriffies/1.0", forHTTPHeaderField: "User-Agent")
        let (data, response) = try await URLSession.shared.data(for: request)
        guard let http = response as? HTTPURLResponse, (200...299).contains(http.statusCode), !data.isEmpty else {
            throw ApiError(status: 502, message: "Could not load that photo.")
        }
        return data
    }

    // MARK: Profile links

    func card(for post: CommunityPost) -> Card {
        let convo = conversations.first { $0.source == .sniffies && $0.userId == post.author }
        return Card(
            id: post.author,
            source: .sniffies,
            name: "",
            age: post.age,
            distanceMiles: nil,
            online: post.online,
            photo: photoOrIncoming(post.photo, source: .sniffies, userId: post.author),
            blurb: "",
            conversationId: convo?.conversationId,
            unread: 0,
            accountKey: convo?.accountKey ?? (sniffiesAccounts.first?.key ?? "")
        )
    }

    /// Build a card from a Sniffies user id (for example from a pasted link).
    func card(forSniffiesId id: String) -> Card {
        if let post = communityPosts.last(where: { $0.author == id }) { return card(for: post) }
        if let convo = conversations.first(where: { $0.source == .sniffies && $0.userId == id }) { return card(for: convo) }
        if let existing = cards.first(where: { $0.source == .sniffies && $0.id == id }) {
            var card = existing
            card.photo = photoOrIncoming(card.photo, source: .sniffies, userId: id)
            return card
        }
        let convo = conversations.first { $0.source == .sniffies && $0.userId == id }
        if let saved = harem.first(where: { $0.source == .sniffies && $0.userId == id }) {
            return Card(
                id: saved.userId, source: .sniffies, name: saved.name, age: saved.age,
                distanceMiles: saved.distanceMiles, online: saved.online,
                photo: photoOrIncoming([], source: .sniffies, userId: id), blurb: saved.blurb,
                conversationId: convo?.conversationId,
                unread: 0,
                accountKey: convo?.accountKey ?? (sniffiesAccounts.first?.key ?? "")
            )
        }
        return Card(
            id: id, source: .sniffies, name: "", age: nil, distanceMiles: nil, online: false,
            photo: photoOrIncoming([], source: .sniffies, userId: id), blurb: "",
            conversationId: convo?.conversationId,
            unread: 0,
            accountKey: convo?.accountKey ?? (sniffiesAccounts.first?.key ?? "")
        )
    }

    // MARK: Default profile photos

    var defaultProfilePhotos: [String] { DefaultPhotoStore.shared.names }

    func addDefaultProfilePhoto(data: Data) throws {
        let jpeg = try ImagePrep.jpeg(data)
        try DefaultPhotoStore.shared.add(jpeg: jpeg)
    }

    func removeDefaultProfilePhoto(_ name: String) {
        DefaultPhotoStore.shared.remove(name)
    }

    func clearDefaultProfilePhotos() {
        DefaultPhotoStore.shared.clear()
    }

    // MARK: Photo drawer

    /// Saved chat photos from Sniffies and the Grindr drawer.
    func drawerPhotos() async -> [DrawerPhoto] {
        let generation = sniffiesInboxGeneration
        let client = activeSniffies
        var all: [DrawerPhoto] = []
        if await client.signedIn, generation == sniffiesInboxGeneration {
            let photos = (try? await client.savedChatPhotos()) ?? []
            all += photos.map { photo in
                var scoped = photo
                scoped.sniffiesGeneration = generation
                return scoped
            }
        }
        if await grindr.signedIn {
            all += (try? await grindr.drawerPhotos()) ?? []
        }
        return generation == sniffiesInboxGeneration ? all : all.filter { $0.source != .sniffies }
    }

    /// Send a photo from the drawer to a chat. Same-network photos re-send
    /// without a new upload; other photos are downloaded and uploaded again.
    func sendDrawerPhoto(_ photo: DrawerPhoto, to target: ChatTarget) async throws -> String? {
        if photo.source == .sniffies { _ = try sniffiesFor(photo.sniffiesGeneration) }
        if target.source == .sniffies, let file = photo.sniffiesFile {
            return try await sniffiesForTarget(target).sendSavedPhoto(conversationId: target.conversationId, userId: target.userId, fileName: file)
        }
        if target.source == .grindr, let mediaId = photo.grindrMediaId {
            return try await grindr.sendDrawerPhoto(conversationId: target.conversationId, userId: target.userId, mediaId: mediaId)
        }
        guard let url = photo.urls.first else { throw ApiError(status: 400, message: "That photo is unavailable.") }
        let data = try await Self.fetchPhotoData(url)
        if photo.source == .sniffies { _ = try sniffiesFor(photo.sniffiesGeneration) }
        return try await sendPhoto(data, to: target)
    }

    func sendCommunityPhoto(_ data: Data, caption: String, generation: UInt64) async throws {
        let client = try premiumSniffiesClient(generation: generation)
        let jpeg = try await Task.detached(priority: .userInitiated) {
            try ImagePrep.jpeg(data)
        }.value
        try await client.sendCommunityPhoto(jpeg: jpeg, caption: caption)
        if generation == sniffiesInboxGeneration { await refreshCommunity() }
    }

    func sendDrawerPhotoToCommunity(_ photo: DrawerPhoto, caption: String, generation: UInt64) async throws {
        if photo.source == .sniffies { _ = try sniffiesFor(photo.sniffiesGeneration) }
        let client = try premiumSniffiesClient(generation: generation)
        if let file = photo.sniffiesFile {
            try await client.sendSavedCommunityPhoto(fileName: file, caption: caption)
        } else {
            guard let url = photo.urls.first else { throw ApiError(status: 400, message: "That photo is unavailable.") }
            let data = try await Self.fetchPhotoData(url)
            let jpeg = try ImagePrep.jpeg(data)
            try await client.sendCommunityPhoto(jpeg: jpeg, caption: caption)
        }
        if generation == sniffiesInboxGeneration { await refreshCommunity() }
    }

    // MARK: Place AI

    var hasAIKey: Bool { awaySettings(enabledOnly: false) != nil }

    /// Ask the AI about a place. With an empty history and the summary
    /// question, it returns an overview of the venue.
    func askAboutPlace(_ detail: PlaceDetail, place: Place, question: String, history: [AwayTurn]) async throws -> String {
        guard let base = awaySettings(enabledOnly: false) else {
            throw ApiError(status: 400, message: "Add your AI API key in Accounts to ask about places.")
        }
        let system = """
        You are a helpful local guide inside a dating app. Answer only from the venue details below. Be concise and friendly. Do not invent facts. If the details do not answer a question, say so.

        Venue details:
        \(Self.placeContext(detail, place: place))
        """
        let settings = AwaySettings(key: base.key, provider: base.provider, model: base.model, customBase: base.customBase, prompt: system)
        let trimmed = question.trimmingCharacters(in: .whitespacesAndNewlines)
        var turns = history
        turns.append(AwayTurn(role: "user", content: trimmed.isEmpty ? "Summarize this venue." : trimmed))
        return try await AwayAI.reply(to: turns, settings: settings, maxTokens: 700)
    }

    private static func placeContext(_ detail: PlaceDetail, place: Place) -> String {
        var lines: [String] = []
        lines.append("Name: \(detail.name.isEmpty ? place.name : detail.name)")
        let type = detail.type.isEmpty ? place.type : detail.type
        if !type.isEmpty { lines.append("Type: \(type)") }
        if !detail.address.isEmpty { lines.append("Address: \(detail.address)") }
        if let miles = Units.miles(place.distanceMiles) { lines.append("Distance from you: \(miles)") }
        if !detail.description.isEmpty { lines.append("Description: \(detail.description)") }
        if !detail.summary.isEmpty { lines.append("Summary: \(detail.summary)") }
        if detail.campus { lines.append("Campus venue: yes") }
        if detail.darkroom { lines.append("Has a darkroom: yes") }
        if detail.visitors > 0 { lines.append("People checked in now: \(detail.visitors)") }
        if detail.visits > 0 { lines.append("Recorded visits: \(detail.visits)") }
        let recent = detail.messages.filter { !$0.deleted && !$0.body.isEmpty }.suffix(8)
        if !recent.isEmpty {
            lines.append("Recent place chat:")
            for post in recent { lines.append("- \(post.body)") }
        }
        return lines.joined(separator: "\n")
    }
}

import Foundation

struct SniffiesSession: Codable {
    var jar: [String: String]
    var apiHost: String
    var email: String
    /// Account location as Sniffies stores it: [lng, lat].
    var ownLoc: [Double]?
    var country: String
    var units: String
    var accountType: String? = nil
    /// Your saved chat photos (the Photo drawer), by short file name.
    var chatPhotos: [String]? = nil

    var userId: String { jar["id"] ?? "" }
    var signedIn: Bool { jar["access_token"] != nil && IDs.isSniffies(jar["id"]) }
}

/// Port of the Sniffies half of CtrlAltOrion's server.py.
actor SniffiesClient {
    static let loginHosts = ["uswapi2.sniffies.com", "uswapi.sniffies.com"]
    static let userAgent = "Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.0 Mobile/15E148 Safari/604.1"

    private(set) var session: SniffiesSession?
    private var sessionVersion: UInt64 = 0
    private let persist: @Sendable (SniffiesSession?) -> Void

    // Learned from the inbox: conversation -> other user, and what reads need.
    private var partners: [String: String] = [:]
    private var partnerAccount: [String: String] = [:]
    private var partnerRead: [String: String] = [:]
    private var unflagged: Set<String> = []
    private var faces: [String: Face] = [:]
    /// Short map-feed cache. Grid and Places share it, so switching tabs
    /// does not send another /api/post-authentication request.
    private var feedCache: [String: (at: Date, data: JSONObject)] = [:]
    private static let feedTTL: TimeInterval = 60

    struct Face {
        let photo: [URL]
        let age: Int?
        let online: Bool
    }

    init(session: SniffiesSession?, persist: @escaping @Sendable (SniffiesSession?) -> Void) {
        self.session = session?.signedIn == true ? session : nil
        self.persist = persist
    }

    var signedIn: Bool { session?.signedIn == true }
    var email: String? { session?.email }
    /// True when the account has a Sniffies plan that can post in community chat.
    var isPremium: Bool {
        ["paid", "ambassador", "admin"].contains((session?.accountType ?? "").lowercased())
    }
    var inboxAccountID: String? {
        guard let session, session.signedIn, !session.userId.isEmpty else { return nil }
        return session.userId
    }

    /// Account location as (lat, lng).
    var homeCoords: (Double, Double)? {
        guard let loc = session?.ownLoc, loc.count >= 2,
              (-90...90).contains(loc[1]), (-180...180).contains(loc[0]) else { return nil }
        return (loc[1], loc[0])
    }

    var country: String { session?.country ?? "US" }

    private func requireCurrentSession(_ expected: UInt64) throws {
        guard sessionVersion == expected else {
            throw ApiError(status: 409, message: "Sniffies session changed. Reopen this view.")
        }
    }

    // MARK: Requests

    private func headers(cookie: String, json: Bool) -> [(String, String)] {
        var list: [(String, String)] = [
            ("User-Agent", Self.userAgent),
            ("Accept", "application/json, text/plain, */*"),
            ("Accept-Language", "en-US,en;q=0.9"),
            ("Referer", "https://sniffies.com/"),
            ("Origin", "https://sniffies.com"),
            ("ngsw-bypass", "true"),
            ("Sec-Fetch-Dest", "empty"),
            ("Sec-Fetch-Mode", "cors"),
            ("Sec-Fetch-Site", "same-site"),
        ]
        if !cookie.isEmpty { list.append(("Cookie", cookie)) }
        if json { list.append(("Content-Type", "application/json")) }
        return list
    }

    private func api(_ method: String, _ path: String, body: Any? = nil, query: [(String, String)] = []) async throws -> HTTPResult {
        guard let current = session, current.signedIn else { throw ApiError.signIn(.sniffies) }
        let url = try HTTP.url("https://\(current.apiHost)", path, query: query)
        let cookie = current.jar.map { "\($0.key)=\($0.value)" }.joined(separator: "; ")
        let payload = body.flatMap { JSON.encode($0) }
        let version = sessionVersion
        let result = try await HTTP.send(method, url, headers: headers(cookie: cookie, json: payload != nil), body: payload, service: "Sniffies")
        try requireCurrentSession(version)
        let fresh = result.cookies
        if !fresh.isEmpty, var updated = session {
            updated.jar.merge(fresh) { _, new in new }
            session = updated
            persist(updated)
        }
        if result.status == 401 {
            throw ApiError(status: 401, message: "Sniffies asked you to sign in again.")
        }
        return result
    }

    private func errorMessage(_ result: HTTPResult) -> String {
        if result.looksBlocked { return "Sniffies blocked the request. Try again." }
        if let data = JSON.object(result.data) {
            for key in ["message", "error", "title"] {
                if let text = data.str(key), !text.isEmpty, text.count < 200 { return text }
            }
        }
        return "Sniffies did not accept the request (\(result.status))."
    }

    private func requireOK(_ result: HTTPResult, _ ok: Set<Int> = [200]) throws -> HTTPResult {
        guard ok.contains(result.status) else {
            throw ApiError(status: result.status == 0 ? 502 : result.status, message: errorMessage(result))
        }
        return result
    }

    // MARK: Sign-in

    func login(email: String, password: String) async throws {
        let email = email.trimmingCharacters(in: .whitespaces)
        guard email.contains("@"), email.count <= 200, !email.contains(where: \.isWhitespace) else {
            throw ApiError(status: 400, message: "Enter the email on the account.")
        }
        guard !password.isEmpty, password.count <= 200 else {
            throw ApiError(status: 400, message: "Enter the password.")
        }
        let body: JSONObject = [
            "email": email, "password": password,
            "promoName": NSNull(), "appVersion": "27", "voluumCID": NSNull(),
        ]
        var last: HTTPResult?
        for host in Self.loginHosts {
            let url = try HTTP.url("https://\(host)", "/api/authenticate")
            let result = try await HTTP.send("POST", url, headers: headers(cookie: "", json: true), body: JSON.encode(body), service: "Sniffies")
            last = result
            if result.status == 429 {
                var wait = " Wait a while, then try again."
                if let after = result.header("Retry-After").flatMap(Int.init) {
                    let minutes = max(1, Int((Double(after) / 60).rounded()))
                    wait = " Try again in about \(minutes) minute\(minutes == 1 ? "" : "s")."
                }
                throw ApiError(status: 429, message: "Sniffies has paused sign-ins for now after too many attempts." + wait)
            }
            guard result.status == 200 else { continue }
            let jar = result.cookies
            guard jar["access_token"] != nil, IDs.isSniffies(jar["id"]) else {
                throw ApiError(status: 401, message: "Login did not return a session.")
            }
            var fresh = SniffiesSession(jar: jar, apiHost: host, email: email, ownLoc: nil, country: "US", units: "imperial")
            Self.remember(account: result.data, into: &fresh)
            resetCaches()
            sessionVersion &+= 1
            session = fresh
            persist(fresh)
            return
        }
        if last?.looksBlocked == true {
            throw ApiError(status: 502, message: "Sniffies blocked the sign-in from this phone. Try again later.")
        }
        if let status = last?.status, status == 401 || status == 403 {
            throw ApiError(status: 401, message: "That email or password was not accepted.")
        }
        throw ApiError(status: 502, message: "Sniffies did not accept the login.")
    }

    /// Adopt cookies from a real browser (for example the in-app WebView anonymous setup).
    func loginWithCookies(cookies: [String: String], email: String) async throws {
        var jar: [String: String] = [:]
        for (key, value) in cookies where !key.isEmpty && !value.isEmpty { jar[key] = value }
        guard jar["access_token"] != nil, IDs.isSniffies(jar["id"]) else {
            throw ApiError(status: 401, message: "Sniffies did not finish the browser sign-in. Try again.")
        }
        let clean = email.trimmingCharacters(in: .whitespaces)
        let fresh = SniffiesSession(
            jar: jar, apiHost: Self.loginHosts[0], email: clean.isEmpty ? "Sniffies account" : clean,
            ownLoc: nil, country: "US", units: "imperial"
        )
        resetCaches()
        sessionVersion &+= 1
        session = fresh
        persist(fresh)
        do {
            _ = try await currentUser()
        } catch let error as ApiError where error.status == 401 || error.status == 403 {
            sessionVersion &+= 1
            session = nil
            persist(nil)
            throw ApiError(status: 401, message: "Sniffies did not accept the browser sign-in. Try again.")
        } catch {
            // Network errors leave the session in place; the grid will retry.
        }
    }

    /// Check that Sniffies accepts an anonymous burner, without saving anything.
    func verifyAnonymousCookies(cookies: [String: String]) async throws {
        var jar: [String: String] = [:]
        for (key, value) in cookies where !key.isEmpty && !value.isEmpty { jar[key] = value }
        guard jar["access_token"] != nil, IDs.isSniffies(jar["id"]) else {
            throw ApiError(status: 401, message: "Sniffies has not finished creating the anonymous profile. Try again.")
        }
        let previous = session
        session = SniffiesSession(
            jar: jar, apiHost: Self.loginHosts[0], email: "Anonymous",
            ownLoc: nil, country: "US", units: "imperial"
        )
        defer { session = previous }
        let result = try await api("POST", "/api/authenticate/current", body: JSONObject())
        if result.status == 205 {
            throw ApiError(status: 401, message: "Sniffies has not accepted the anonymous profile yet. Finish the check and try again.")
        }
        _ = try requireOK(result)
        guard JSON.object(result.data)?.obj("user") != nil else {
            throw ApiError(status: 502, message: "Sniffies did not confirm the anonymous profile. Try again.")
        }
    }

    func logout() {
        sessionVersion &+= 1
        session = nil
        resetCaches()
        persist(nil)
    }

    private func resetCaches() {
        partners = [:]
        partnerAccount = [:]
        partnerRead = [:]
        unflagged = []
        faces = [:]
        feedCache = [:]
    }

    /// Location, units and country from an /api/authenticate answer.
    private static func remember(account data: Data, into session: inout SniffiesSession) {
        guard let user = JSON.object(data)?.obj("user") else { return }
        let udata = user.obj("data") ?? [:]
        let coords = udata.obj("location")?.arr("coordinates") ?? []
        if coords.count >= 2, let lng = JSONValue.number(coords[0]), let lat = JSONValue.number(coords[1]) {
            session.ownLoc = [lng, lat]
        }
        if let units = udata.obj("options")?.str("units"), units == "imperial" || units == "metric" {
            session.units = units
        }
        if let code = udata.obj("profile")?.str("countryCode"), code.count == 2, code.allSatisfy(\.isLetter) {
            session.country = code.uppercased()
        }
        if let account = udata.str("accountType")?.lowercased(), account.count <= 20 {
            session.accountType = account
        }
        // Saved chat photos: private.chatPhotos, data.chatPhotos, or user.chatPhotos.
        let lists = [
            user.obj("private")?.arr("chatPhotos"),
            udata.arr("chatPhotos"),
            user.arr("chatPhotos"),
        ]
        if let raw = lists.compactMap({ $0 }).first {
            var kept: [String] = []
            for case let value as String in raw {
                var name = value
                if name.contains("/") || name.contains("\\") {
                    name = name.components(separatedBy: "?").first ?? name
                    name = name.trimmingCharacters(in: CharacterSet(charactersIn: "/\\"))
                    name = name.components(separatedBy: "/").last ?? name
                }
                guard IDs.isFileName(name), !kept.contains(name) else { continue }
                kept.append(name)
            }
            session.chatPhotos = Array(kept.prefix(200))
        }
    }

    // MARK: Location

    /// Move the Sniffies account to this point, as the desktop app does.
    func moveAccount(lat: Double, lng: Double) async throws {
        let point: JSONObject = ["lat": lat, "lng": lng]
        let result = try await api(
            "PUT", "/api/visitor/current/location",
            body: ["physicalLocation": point, "virtualLocation": point, "homeDistanceInMiles": NSNull()],
            query: [("state", "loaded")]
        )
        _ = try requireOK(result, [200, 201, 204])
        session?.ownLoc = [lng, lat]
        persist(session)
    }

    private func refreshAccount() async throws {
        let result = try requireOK(try await api("POST", "/api/authenticate/current", body: JSONObject()))
        if var current = session {
            Self.remember(account: result.data, into: &current)
            session = current
            persist(current)
        }
    }

    // MARK: Grid, places and community

    private func feedKey(_ center: (Double, Double)) -> String {
        let lat = (center.0 * 1000).rounded() / 1000
        let lng = (center.1 * 1000).rounded() / 1000
        return "\(lat),\(lng),\(session?.apiHost ?? "")"
    }

    private func rateMessage(_ result: HTTPResult) -> String {
        var wait = "Wait a minute, then try again."
        if let after = result.header("Retry-After").flatMap(Double.init), after > 0 {
            if after > 60 {
                let minutes = max(1, Int((after / 60).rounded()))
                wait = "Try again in about \(minutes) minute\(minutes == 1 ? "" : "s")."
            } else {
                wait = "Try again in about \(Int(after.rounded())) seconds."
            }
        }
        return "Sniffies paused map requests for now. " + wait
    }

    private func postAuth(center: (Double, Double)) async throws -> JSONObject {
        let key = feedKey(center)
        if let hit = feedCache[key], Date().timeIntervalSince(hit.at) < Self.feedTTL {
            return hit.data
        }
        let (lat, lng) = center
        let here: JSONObject = ["lat": lat, "lng": lng]
        let result = try await api(
            "POST", "/api/post-authentication",
            body: [
                "countryCode": country,
                "physicalLocation": here,
                "virtualLocation": here,
                "place": ["radius": 20],
                "currentConversationUserIds": [Any](),
                "otherConversationUserIds": [Any](),
                "filters": JSONObject(),
                "privateExtendedProfile": JSONObject(),
            ],
            query: [("timeThreshold", "0")]
        )
        if result.status == 429 {
            throw ApiError(status: 429, message: rateMessage(result))
        }
        guard result.status == 200 else {
            throw ApiError(status: result.status == 0 ? 502 : result.status, message: errorMessage(result))
        }
        guard let data = JSON.object(result.data) else {
            throw ApiError(status: 502, message: "Sniffies returned an unreadable map.")
        }
        feedCache[key] = (Date(), data)
        if feedCache.count > 12 {
            let oldest = feedCache.min { $0.value.at < $1.value.at }?.key
            if let oldest { feedCache.removeValue(forKey: oldest) }
        }
        return data
    }

    /// The map feed used by both the grid and places. When the saved account
    /// location is stale, refresh the account from Sniffies and try once more.
    /// That is what makes a refresh work without moving the location again.
    private func mapFeed(at point: (Double, Double)?) async throws -> (data: JSONObject, center: (Double, Double)) {
        if point == nil && homeCoords == nil {
            try await refreshAccount()
        }
        guard let center = point ?? homeCoords else {
            throw ApiError(status: 502, message: "Your Sniffies profile has no location yet. Turn on Live location.")
        }
        do {
            return (try await postAuth(center: center), center)
        } catch {
            // A rate limit means stop. Refreshing and retrying only makes it worse.
            if let api = error as? ApiError, api.status == 429 { throw error }
            // The session or saved account location can go stale between runs.
            // Refresh the account, then try the map feed once more.
            do {
                try await refreshAccount()
                if let fresh = point ?? homeCoords { return (try await postAuth(center: fresh), fresh) }
            } catch {
                // Keep the first error below: it is the useful one.
            }
            throw error
        }
    }

    /// Sniffies free accounts see at most 200 profiles in one map area.
    private static let feedCap = 200
    /// How far each extra area sits from your center, in miles.
    private static let sweepMiles = 14.0

    /// Four nearby points (the corners of a square) around your center.
    private static func sweepCenters(around center: (Double, Double)) -> [(Double, Double)] {
        let (lat, lng) = center
        let dLat = sweepMiles / 69.0
        let dLng = sweepMiles / (69.0 * max(0.2, cos(lat * .pi / 180)))
        let corners: [(Double, Double)] = [
            (lat + dLat, lng + dLng), (lat + dLat, lng - dLng),
            (lat - dLat, lng + dLng), (lat - dLat, lng - dLng),
        ]
        return corners.filter { (-90...90).contains($0.0) && (-180...180).contains($0.1) }
    }

    /// Straight-line distance in miles between two points.
    private static func miles(from a: (Double, Double), to b: (Double, Double)) -> Double {
        let rLat1 = a.0 * .pi / 180, rLat2 = b.0 * .pi / 180
        let dLat = (b.0 - a.0) * .pi / 180
        let dLng = (b.1 - a.1) * .pi / 180
        let h = sin(dLat / 2) * sin(dLat / 2) + cos(rLat1) * cos(rLat2) * sin(dLng / 2) * sin(dLng / 2)
        return 2 * 3958.8 * asin(min(1, sqrt(max(0, h))))
    }

    func grid(at point: (Double, Double)?) async throws -> [Card] {
        let feed = try await mapFeed(at: point)
        let data = feed.data
        let center = feed.center
        let firstVisitors = data.obj("nearbyVisitors")?.objs("visitors") ?? []
        // When the first area stops at the free-account cap, ask about four
        // nearby areas too and merge the results. That shows profiles outside
        // the one area Sniffies gives for free.
        var feeds: [(data: JSONObject, main: Bool)] = [(data, true)]
        if firstVisitors.count >= Self.feedCap - 10 {
            for area in Self.sweepCenters(around: center) {
                // Stop the sweep on a rate limit instead of firing the rest.
                do {
                    let more = try await postAuth(center: area)
                    feeds.append((more, false))
                    try? await Task.sleep(for: .seconds(0.35))
                } catch let api as ApiError where api.status == 429 {
                    break
                } catch {
                    continue
                }
            }
        }
        var chats: [String: Conversation] = [:]
        if let inbox = try? await conversations() {
            for convo in inbox { chats[convo.userId] = convo }
        }
        var seen: Set<String> = []
        var cards: [Card] = []
        for item in feeds {
            for raw in item.data.obj("nearbyVisitors")?.objs("visitors") ?? [] {
                guard let userId = raw.str("_id"), IDs.isSniffies(userId), seen.insert(userId).inserted else { continue }
                let person = raw.obj("data") ?? [:]
                if person["isSuspended"] as? Bool == true || person["isHidden"] as? Bool == true { continue }
                let profile = person.obj("profile") ?? [:]
                var blurb = profile.str("blurb") ?? ""
                if profile.str("blurbClassification") == "NSFW" { blurb = "" }
                let chat = chats[userId]
                let age = JSONValue.age(profile.obj("extended")?.obj("stats")?["age"])
                let online = Self.online(person)
                let photo = Self.primaryPhoto(userId: userId, images: profile.objs("images"))
                faces[userId] = Face(photo: photo, age: age, online: online)
                let serverMiles = JSONValue.bounded(raw["distance"], 0, 20000)
                // The feed's distance is from the area it asked about. For the
                // nearby areas, measure from your real center when the profile
                // shares coordinates. Never show a shifted distance.
                let location = profile.obj("location") ?? person.obj("location")
                let shared = ProfileGeo.point(location) ?? ProfileGeo.point(profile) ?? ProfileGeo.point(person)
                let miles: Double?
                if !item.main {
                    miles = shared.map { (Self.miles(from: center, to: $0) * 10).rounded() / 10 }
                } else if let shared, serverMiles == nil {
                    miles = (Self.miles(from: center, to: shared) * 10).rounded() / 10
                } else {
                    miles = serverMiles.map { ($0 * 10).rounded() / 10 }
                }
                cards.append(Card(
                    id: userId,
                    source: .sniffies,
                    name: "",
                    age: age,
                    distanceMiles: miles,
                    online: online,
                    photo: photo,
                    blurb: String(blurb.trimmingCharacters(in: .whitespacesAndNewlines).prefix(400)),
                    conversationId: chat?.conversationId,
                    unread: chat?.unread ?? 0,
                    traits: TraitParsing.sniffies(person)
                ))
            }
        }
        return cards
    }

    // MARK: Places

    private static let placeHost = "https://place.sniffiesassets.com"

    private static func placeRef(_ value: Any?) -> String? {
        guard let text = (value as? String)?.trimmingCharacters(in: .whitespaces), !text.isEmpty, !text.contains("..") else { return nil }
        if text.hasPrefix("http") {
            guard let url = URL(string: text), url.scheme == "https", url.host == "place.sniffiesassets.com" else { return nil }
            let path = url.path.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
            return path.isEmpty || path.count > 240 ? nil : path
        }
        let path = text.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        return path.isEmpty || path.count > 240 ? nil : path
    }

    private static func placeURL(_ ref: String) -> URL? {
        let encoded = ref.split(separator: "/").map { part in
            String(part).addingPercentEncoding(withAllowedCharacters: .urlPathAllowed) ?? String(part)
        }.joined(separator: "/")
        return URL(string: placeHost + "/" + encoded)
    }

    private static func placeType(_ raw: Any?) -> String {
        guard let text = raw as? String, !text.isEmpty else { return "Place" }
        let clean = text.replacingOccurrences(of: "_", with: " ").trimmingCharacters(in: .whitespaces)
        return clean.isEmpty ? "Place" : String(clean.capitalized.prefix(40))
    }

    private static func placeAddress(_ value: Any?) -> String {
        if let text = value as? String {
            return String(text.trimmingCharacters(in: .whitespaces).prefix(200))
        }
        guard let dict = value as? JSONObject else { return "" }
        var bits: [String] = []
        for key in ["road", "neighbourhood", "city", "county", "state"] {
            if let text = dict.str(key)?.trimmingCharacters(in: .whitespaces), !text.isEmpty, !bits.contains(text) {
                bits.append(text)
            }
        }
        return String(bits.joined(separator: ", ").prefix(200))
    }

    /// Sniffies place coordinates as (lat, lng). Accepts the shapes the map
    /// feed and place page use.
    private static func placePoint(_ info: JSONObject?) -> (lat: Double, lng: Double)? {
        guard let info else { return nil }
        func fromCoords(_ value: Any?) -> (Double, Double)? {
            let arr = (value as? [Any]) ?? []
            guard arr.count >= 2, let lng = JSONValue.number(arr[0]), let lat = JSONValue.number(arr[1]),
                  (-90...90).contains(lat), (-180...180).contains(lng) else { return nil }
            return (lat, lng)
        }
        for key in ["location", "geo", "point"] {
            if let block = info.obj(key), let point = fromCoords(block["coordinates"] ?? block["coords"]) {
                return point
            }
        }
        if let point = fromCoords(info["coordinates"] ?? info["coords"]) { return point }
        if let lat = JSONValue.number(info["lat"] ?? info["latitude"]),
           let lng = JSONValue.number(info["lng"] ?? info["longitude"]),
           (-90...90).contains(lat), (-180...180).contains(lng) {
            return (lat, lng)
        }
        return nil
    }

    private static func placePhotos(_ info: JSONObject) -> [[URL]] {
        var refs: [String] = []
        for image in info.objs("images") {
            if let kind = image.str("classification"), !["SFW", "NA"].contains(kind) { continue }
            guard let ref = Self.placeRef(image["path"]), !refs.contains(ref) else { continue }
            refs.append(ref)
            if refs.count >= 12 { break }
        }
        if let extra = Self.placeRef(info["photoPath"]), !refs.contains(extra) { refs.append(extra) }
        return refs.compactMap(Self.placeURL).map { [$0] }
    }

    private static func normalizePlaces(_ data: JSONObject) -> [Place] {
        let block = data.obj("places") ?? [:]
        var counts: [String: Int] = [:]
        for visit in block.objs("activeVisits") {
            if let pid = visit.str("placeId"), IDs.isSniffies(pid) { counts[pid, default: 0] += 1 }
        }
        var items: [Place] = []
        for raw in block.objs("places") {
            guard let id = raw.str("_id") ?? raw.str("id"), IDs.isSniffies(id) else { continue }
            let info = raw.obj("data") ?? [:]
            let name = (info.str("name") ?? "").trimmingCharacters(in: .whitespaces)
            let distance = JSONValue.bounded(raw["distance"], 0, 19999.999).map { ($0 * 10).rounded() / 10 }
            var refs: [String] = []
            for image in info.objs("images") {
                if let kind = image.str("classification"), !["SFW", "NA"].contains(kind) { continue }
                guard let ref = Self.placeRef(image["path"]), !refs.contains(ref) else { continue }
                refs.append(ref)
                if refs.count >= 12 { break }
            }
            if let extra = Self.placeRef(info["photoPath"]), !refs.contains(extra) { refs.append(extra) }
            let point = Self.placePoint(info) ?? Self.placePoint(raw)
            items.append(Place(
                id: id,
                name: name.isEmpty ? "Place" : String(name.prefix(80)),
                type: Self.placeType(info["type"]),
                distanceMiles: distance,
                photo: refs.first.flatMap(Self.placeURL).map { [$0] } ?? [],
                visitors: counts[id] ?? 0,
                visits: info.objs("visits").count,
                campus: info["isCampus"] as? Bool == true,
                darkroom: info["hasDarkroom"] as? Bool == true,
                address: Self.placeAddress(info["address"] ?? raw["address"]),
                latitude: point?.lat,
                longitude: point?.lng
            ))
        }
        items.sort {
            if $0.visitors != $1.visitors { return $0.visitors > $1.visitors }
            return ($0.distanceMiles ?? .infinity) < ($1.distanceMiles ?? .infinity)
        }
        return items
    }

    func places(at point: (Double, Double)?) async throws -> [Place] {
        let data = try await mapFeed(at: point).data
        return Self.normalizePlaces(data)
    }

    /// One place with its Place Wall chat and the people checked in.
    func place(_ placeId: String) async throws -> PlaceDetail {
        guard IDs.isSniffies(placeId) else { throw ApiError(status: 400, message: "Unknown place.") }
        let result = try requireOK(try await api("GET", "/api/place/metadata", query: [("placeId", placeId)]))
        guard let data = JSON.object(result.data) else {
            throw ApiError(status: 502, message: "Sniffies returned an unreadable place.")
        }
        let info = data.obj("place")?.obj("data") ?? [:]
        let me = session?.userId ?? ""
        let point = Self.placePoint(info) ?? Self.placePoint(data)
        var people: [PlacePerson] = []
        for visit in data.objs("activeVisits") {
            guard let userId = visit.str("userId"), IDs.isSniffies(userId), !people.contains(where: { $0.id == userId }) else { continue }
            let face = faces[userId]
            people.append(PlacePerson(id: userId, photo: face?.photo ?? [], age: face?.age, online: face?.online ?? false))
        }
        var posts: [CommunityPost] = []
        var seen = Set<String>()
        for msg in data.objs("messages") {
            guard let author = msg.str("author"), IDs.isSniffies(author),
                  let id = msg.str("_id") ?? msg.str("id"), IDs.isSniffies(id), seen.insert(id).inserted else { continue }
            let body = String((msg.str("body") ?? "").prefix(4000))
            let face = faces[author]
            posts.append(CommunityPost(
                id: id,
                author: author,
                mine: author == me,
                body: body,
                image: [],
                at: Dates.parse(msg["createdAt"]),
                deleted: false,
                photo: face?.photo ?? [],
                age: face?.age,
                online: face?.online ?? false
            ))
        }
        posts.sort { ($0.at ?? .distantPast) < ($1.at ?? .distantPast) }
        var summary = ""
        if let ai = info.obj("aiSummary"), let text = ai.str("text") {
            summary = String(text.trimmingCharacters(in: .whitespacesAndNewlines).prefix(800))
        }
        let name = (info.str("name") ?? "").trimmingCharacters(in: .whitespaces)
        return PlaceDetail(
            id: placeId,
            name: name.isEmpty ? "Place" : String(name.prefix(80)),
            type: Self.placeType(info["type"]),
            photos: Self.placePhotos(info),
            address: Self.placeAddress(info["address"]),
            description: String((info.str("description") ?? "").trimmingCharacters(in: .whitespacesAndNewlines).prefix(800)),
            summary: summary,
            campus: info["isCampus"] as? Bool == true,
            darkroom: info["hasDarkroom"] as? Bool == true,
            visitors: people.count,
            visits: info.objs("visits").count,
            latitude: point?.lat,
            longitude: point?.lng,
            people: people,
            messages: posts
        )
    }

    /// Send a message to a place's wall chat, then return the fresh place.
    func sendPlaceMessage(placeId: String, text: String) async throws -> PlaceDetail {
        let clean = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard IDs.isSniffies(placeId) else { throw ApiError(status: 400, message: "Unknown place.") }
        guard !clean.isEmpty else { throw ApiError(status: 400, message: "Message is empty.") }
        guard clean.count <= 2000 else { throw ApiError(status: 400, message: "Message is too long.") }
        let result = try await api(
            "PUT", "/api/place/submit-message",
            body: ["placeId": placeId, "body": clean, "parentPlaceMessageId": NSNull()]
        )
        _ = try requireOK(result, [200, 201])
        return try await place(placeId)
    }

    // MARK: Community chat

    private func ensureCoords() async throws -> (Double, Double) {
        if let home = homeCoords { return home }
        try await refreshAccount()
        guard let home = homeCoords else {
            throw ApiError(status: 502, message: "Your Sniffies profile has no location yet. Turn on Live location.")
        }
        return home
    }

    func community() async throws -> [CommunityPost] {
        let (lat, lng) = try await ensureCoords()
        let result = try requireOK(try await api(
            "POST", "/api/global-message/fetch",
            body: ["lng": lng, "lat": lat, "timeThreshold": false]
        ))
        guard let data = JSON.object(result.data) else {
            throw ApiError(status: 502, message: "Sniffies returned an unreadable community chat.")
        }
        let me = session?.userId ?? ""
        var rawMessages = data.objs("messages")
        rawMessages += data.objs("otherMessages")
        var posts: [CommunityPost] = []
        var seen = Set<String>()
        for msg in rawMessages {
            guard let author = msg.str("author"), IDs.isSniffies(author) else { continue }
            guard let id = msg.str("_id") ?? msg.str("id"), IDs.isSniffies(id), seen.insert(id).inserted else { continue }
            let deleted = msg["isDeleted"] as? Bool == true
            let body = deleted ? "" : String((msg.str("body") ?? "").prefix(4000))
            let file: Any? = deleted ? nil : msg["file"]
            let face = faces[author]
            posts.append(CommunityPost(
                id: id,
                author: author,
                mine: author == me,
                body: body,
                image: deleted ? [] : Self.chatFile(file, author: author),
                at: Dates.parse(msg["createdAt"]),
                deleted: deleted,
                photo: face?.photo ?? [],
                age: face?.age,
                online: face?.online ?? false
            ))
        }
        posts.sort { ($0.at ?? .distantPast) < ($1.at ?? .distantPast) }
        return posts
    }

    private static func globalError(_ result: HTTPResult) -> String {
        if result.looksBlocked { return "Sniffies blocked the request. Try again." }
        if let data = JSON.object(result.data) {
            if data.str("error") == "phone-detected" { return "That looks like a phone number, which Sniffies blocks." }
            if data.str("label") != nil || data.str("shortReasonKey") != nil {
                return "Sniffies rejected that community post."
            }
            if data["hasNotAcceptedPolicies"] as? Bool == true {
                return "Accept the current Sniffies policies in the browser, then try again."
            }
        }
        if result.status == 401 || result.status == 403 { return "Session expired. Log in again." }
        return "Sniffies returned \(result.status)."
    }

    /// Sniffies allows 8 visible community posts on paid accounts and 1 otherwise.
    /// Drop your oldest ones first, as the desktop app does.
    private func trimOwnGlobal() async throws {
        guard let me = session?.userId, !me.isEmpty else { return }
        let account = (session?.accountType ?? "").lowercased()
        let limit = ["paid", "ambassador", "admin"].contains(account) ? 8 : 1
        let (lat, lng) = try await ensureCoords()
        let result = try requireOK(try await api(
            "POST", "/api/global-message/fetch",
            body: ["lng": lng, "lat": lat, "timeThreshold": false]
        ))
        guard let data = JSON.object(result.data) else { return }
        var own: [JSONObject] = []
        for msg in data.objs("messages") + data.objs("otherMessages") {
            guard msg.str("author") == me, msg["isDeleted"] as? Bool != true else { continue }
            if let id = msg.str("_id") ?? msg.str("id"), IDs.isSniffies(id) { own.append(msg) }
        }
        own.sort { ($0.str("createdAt") ?? "") < ($1.str("createdAt") ?? "") }
        while own.count >= limit {
            let oldest = own.removeFirst()
            guard let chatId = oldest.str("_id") ?? oldest.str("id") else { continue }
            let rawCoords = oldest.obj("location")?.arr("coordinates").compactMap { JSONValue.number($0) } ?? []
            let coords: [Double] = rawCoords.count >= 2 ? Array(rawCoords.prefix(2)) : [lng, lat]
            let del = try await api("PUT", "/api/global-message/delete", body: ["chatId": chatId, "coordinates": coords])
            guard [200, 201, 204].contains(del.status) else {
                throw ApiError(status: 409, message: "Community chat is full. Remove an older post on Sniffies, then try again.")
            }
        }
    }

    private func saveGlobal(body text: String, file: String?) async throws {
        try await trimOwnGlobal()
        let (lat, lng) = try await ensureCoords()
        let result = try await api(
            "POST", "/api/global-message/save",
            body: [
                "chatObj": [
                    "userIdTo": NSNull(), "global": true, "conversationId": "global",
                    "coordinates": [lng, lat], "file": file.map { $0 as Any } ?? NSNull(), "body": text,
                ] as JSONObject,
            ]
        )
        guard [200, 201].contains(result.status) else {
            throw ApiError(status: result.status == 0 ? 502 : result.status, message: Self.globalError(result))
        }
    }

    func sendCommunity(text: String) async throws {
        let text = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else { throw ApiError(status: 400, message: "Message is empty.") }
        guard text.count <= 2000 else { throw ApiError(status: 400, message: "Message is too long.") }
        try await saveGlobal(body: text, file: nil)
    }

    /// Post a new photo to the community chat with an optional caption.
    func sendCommunityPhoto(jpeg: Data, caption: String) async throws {
        let text = caption.trimmingCharacters(in: .whitespacesAndNewlines)
        guard text.count <= 2000 else { throw ApiError(status: 400, message: "Message is too long.") }
        guard let me = session?.userId, IDs.isSniffies(me) else { throw ApiError.signIn(.sniffies) }
        let fileName = try await uploadChatPhoto(jpeg: jpeg)
        try await saveGlobal(body: text, file: "https://chat.sniffiesassets.com/\(me)/\(fileName)")
    }

    /// Post one of your saved chat photos to the community chat again.
    func sendSavedCommunityPhoto(fileName: String, caption: String) async throws {
        guard IDs.isFileName(fileName) else { throw ApiError(status: 400, message: "Unknown photo.") }
        let text = caption.trimmingCharacters(in: .whitespacesAndNewlines)
        guard text.count <= 2000 else { throw ApiError(status: 400, message: "Message is too long.") }
        guard let me = session?.userId, IDs.isSniffies(me) else { throw ApiError.signIn(.sniffies) }
        try await saveGlobal(body: text, file: "https://chat.sniffiesassets.com/\(me)/\(fileName)")
        noteChatPhoto(fileName)
    }

    /// Online when the connect heartbeat is newer than the disconnect and under 3 minutes old.
    static func online(_ person: JSONObject) -> Bool {
        guard let connected = Dates.parse(person["connectUpdateTime"]) else { return false }
        if let gone = Dates.parse(person["disconnectTime"]), connected <= gone { return false }
        return connected.timeIntervalSinceNow > -180
    }

    private static func photoFiles(_ images: [JSONObject]) -> [JSONObject] {
        images.filter { image in
            guard let path = image.str("path"), IDs.isFileName(path) else { return false }
            let lower = path.lowercased()
            return [".jpg", ".jpeg", ".png", ".webp", ".gif", ".heic"].contains { lower.hasSuffix($0) }
        }
    }

    /// Profile photo URLs: the full-size file first, then the thumbnail.
    static func photoURLs(userId: String, path: String) -> [URL] {
        var names = [path]
        if let range = path.range(of: "-thumb.", options: .backwards) {
            names.insert(path.replacingCharacters(in: range, with: "."), at: 0)
        }
        return names.compactMap { URL(string: "https://profile.sniffiesassets.com/\(userId)/\($0)") }
    }

    /// The safe-for-work primary photo, like server.py's _sfw_photo.
    static func primaryPhoto(userId: String, images: [JSONObject]) -> [URL] {
        let usable = photoFiles(images)
        func pick(_ kind: String) -> JSONObject? {
            let group = usable.filter { $0.str("classification") == kind }
            return group.first { $0["isPrimary"] as? Bool == true } ?? group.first
        }
        guard let chosen = pick("SFW") ?? pick("NA"), let path = chosen.str("path") else { return [] }
        return photoURLs(userId: userId, path: path)
    }

    static func allPhotos(userId: String, images: [JSONObject]) -> [[URL]] {
        let usable = photoFiles(images).filter { ["SFW", "NA"].contains($0.str("classification") ?? "") }
        let ordered = usable.filter { $0["isPrimary"] as? Bool == true } + usable.filter { $0["isPrimary"] as? Bool != true }
        var seen: Set<String> = []
        var out: [[URL]] = []
        for image in ordered {
            guard let path = image.str("path"), seen.insert(path).inserted else { continue }
            out.append(photoURLs(userId: userId, path: path))
            if out.count >= 12 { break }
        }
        return out
    }

    // MARK: Inbox

    func conversations() async throws -> [Conversation] {
        let result = try requireOK(try await api("GET", "/api/v2/post-authentication/chat-data"))
        guard let payload = JSON.object(result.data), let me = session?.userId else {
            throw ApiError(status: 502, message: "Sniffies returned an unreadable inbox.")
        }
        var people: [String: JSONObject] = [:]
        for entry in payload.objs("partialVisitorData") {
            if let id = entry.str("_id") { people[id] = entry.obj("data") ?? [:] }
        }
        var items: [Conversation] = []
        for convo in payload.obj("conversationData")?.objs("conversations") ?? [] {
            guard let other = Self.otherId(convo, me: me),
                  let convoId = convo.str("id") ?? convo.str("_id") else { continue }
            let person = people[other] ?? [:]
            let profile = person.obj("profile") ?? [:]
            let last = convo.obj("lastSentMessage") ?? [:]
            partners[convoId] = other
            if let account = person.str("accountType") { partnerAccount[other] = account }
            if let read = Self.theirReadId(convo, other: other) { partnerRead[convoId] = read }
            var preview = last.str("body") ?? ""
            if preview.isEmpty, (JSONValue.number(last["filesCount"]) ?? 0) > 0 { preview = "Photo" }
            let age = JSONValue.age(profile.obj("extended")?.obj("stats")?["age"])
            let online = Self.online(person)
            let photo = Self.primaryPhoto(userId: other, images: profile.objs("images"))
            faces[other] = Face(photo: photo, age: age, online: online)
            items.append(Conversation(
                conversationId: convoId,
                userId: other,
                source: .sniffies,
                name: "",
                age: age,
                photo: photo,
                online: online,
                unread: Int(JSONValue.number(convo["unreadCount"]) ?? 0),
                preview: preview,
                lastAt: Dates.parse(last["createdAt"]),
                mine: last.str("author") == me
            ))
        }
        return items
    }

    private static func otherId(_ convo: JSONObject, me: String) -> String? {
        for key in ["author1", "author2", "participants"] {
            if let value = convo.str(key), IDs.isSniffies(value), value != me { return value }
        }
        for value in convo.arr("participants") {
            if let id = value as? String, IDs.isSniffies(id), id != me { return id }
        }
        return nil
    }

    private static func theirReadId(_ convo: JSONObject, other: String) -> String? {
        if let ids = convo.obj("lastReadMessageIds") {
            if let id = ids.str(other), IDs.isSniffies(id) { return id }
            if let nested = ids.obj(other), let id = nested.str("messageId") ?? nested.str("id") ?? nested.str("_id"), IDs.isSniffies(id) { return id }
        }
        if let last = convo.obj("lastReadMessage"), let id = last.str("id") ?? last.str("_id") ?? last.str("messageId"), IDs.isSniffies(id) {
            return id
        }
        if let id = convo.str("lastReadMessageId"), IDs.isSniffies(id) { return id }
        return nil
    }

    // MARK: Threads

    /// Sniffies hides a thread it flagged as spam until the website clears the
    /// flag. The desktop app clears it the same way. 403/404/409 mean leave it.
    private func releaseSpamFlag(_ conversationId: String, force: Bool = false) async {
        guard IDs.isSniffies(conversationId), force || !unflagged.contains(conversationId) else { return }
        guard let result = try? await api("PUT", "/api/v2/conversations/not-spam/\(conversationId)", body: JSONObject()) else { return }
        if [200, 201, 204, 403, 404, 409].contains(result.status) {
            unflagged.insert(conversationId)
        }
    }

    func thread(_ conversationId: String) async throws -> Thread {
        guard IDs.isSniffies(conversationId) else { throw ApiError(status: 400, message: "Unknown conversation.") }
        await releaseSpamFlag(conversationId)
        let result = try requireOK(try await api(
            "GET", "/api/messages",
            query: [("conversationId", conversationId), ("earliestLoadedMessageId", "null")]
        ))
        guard let payload = JSON.object(result.data) else {
            throw ApiError(status: 502, message: "Sniffies returned an unreadable chat.")
        }
        let me = session?.userId ?? ""
        var messages: [Message] = []
        for raw in payload.objs("messages") {
            guard let id = raw.str("id") ?? raw.str("_id") else { continue }
            let author = raw.str("author") ?? ""
            messages.append(Message(
                id: id,
                text: raw.str("body"),
                image: Self.chatFile(raw["file"], author: author),
                mine: author == me,
                at: Dates.parse(raw["createdAt"])
            ))
        }
        messages.sort { ($0.at ?? .distantPast) < ($1.at ?? .distantPast) }
        return Thread(messages: messages, theirReadId: partnerRead[conversationId])
    }

    private static func chatFile(_ value: Any?, author: String) -> [URL] {
        guard var name = value as? String, !name.isEmpty, IDs.isSniffies(author) else { return [] }
        if name.contains("://") {
            guard let url = URL(string: name),
                  ["chat.sniffiesassets.com", "sniffies-chat-photos.s3.us-west-2.amazonaws.com"].contains(url.host ?? "") else { return [] }
            name = url.path
        }
        name = name.trimmingCharacters(in: CharacterSet(charactersIn: "/ "))
        if name.hasPrefix("tmp/") { name.removeFirst(4) }
        if let slash = name.firstIndex(of: "/") {
            guard name[..<slash] == author else { return [] }
            name = String(name[name.index(after: slash)...])
        }
        guard IDs.isFileName(name) else { return [] }
        return [
            URL(string: "https://chat.sniffiesassets.com/\(author)/\(name)"),
            URL(string: "https://sniffies-chat-photos.s3.us-west-2.amazonaws.com/tmp/\(author)/\(name)"),
        ].compactMap { $0 }
    }

    /// Send a text. Returns the conversation id, which is new for a first message.
    func send(conversationId: String?, userId: String, text: String) async throws -> String? {
        let text = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else { throw ApiError(status: 400, message: "Message is empty.") }
        guard text.count <= 2000 else { throw ApiError(status: 400, message: "Message is too long.") }
        return try await deliver(conversationId: conversationId, userId: userId, body: text, file: nil)
    }

    /// Upload a JPEG to Sniffies chat media, register it, and remember it in
    /// your saved chat photos so it shows in the Photo drawer.
    func uploadChatPhoto(jpeg: Data) async throws -> String {
        let fileName = Self.randomName() + "-chat-pic.jpeg"
        let version = sessionVersion
        try await s3Upload(group: "chat", fileName: fileName, jpeg: jpeg)
        try requireCurrentSession(version)
        // The upload lands in tmp/. Registering it moves it to the chat bucket.
        _ = try requireOK(try await api("POST", "/api/visitor/current/set-chat-photo", body: ["fileName": fileName]), [200, 201])
        noteChatPhoto(fileName)
        return fileName
    }

    /// Upload a JPEG and send it. Like server.py's send_chat_photo.
    func sendPhoto(conversationId: String?, userId: String, jpeg: Data) async throws -> String? {
        guard IDs.isSniffies(userId) else { throw ApiError(status: 400, message: "Unknown profile.") }
        let fileName = try await uploadChatPhoto(jpeg: jpeg)
        return try await deliver(conversationId: conversationId, userId: userId, body: "", file: fileName)
    }

    /// Remember a chat photo name in the session, newest first.
    private func noteChatPhoto(_ name: String) {
        guard IDs.isFileName(name), var current = session else { return }
        var list = current.chatPhotos ?? []
        list.removeAll { $0 == name }
        list.insert(name, at: 0)
        current.chatPhotos = Array(list.prefix(200))
        session = current
        persist(current)
    }

    /// Your saved chat photos from the account, newest first.
    func savedChatPhotos() async throws -> [DrawerPhoto] {
        guard let me = session?.userId, IDs.isSniffies(me) else { throw ApiError.signIn(.sniffies) }
        if (session?.chatPhotos ?? []).isEmpty {
            try? await refreshAccount()
        }
        let names = session?.chatPhotos ?? []
        return names.enumerated().compactMap { index, name in
            let urls = Self.chatFile(name, author: me)
            guard !urls.isEmpty else { return nil }
            return DrawerPhoto(id: "sniffies:\(name):\(index)", source: .sniffies, urls: urls,
                               sniffiesFile: name, grindrMediaId: nil)
        }
    }

    /// Re-send one of your saved chat photos without uploading it again.
    func sendSavedPhoto(conversationId: String?, userId: String, fileName: String) async throws -> String? {
        guard IDs.isFileName(fileName) else { throw ApiError(status: 400, message: "Unknown photo.") }
        return try await deliver(conversationId: conversationId, userId: userId, body: "", file: fileName)
    }

    /// The chat to post into: the known one with this person, or a valid id
    /// not loaded yet (Sniffies checks the pairing). nil starts a new chat.
    private func resolveConversation(_ conversationId: String?, userId: String) -> String? {
        if let id = conversationId, partners[id] == userId { return id }
        if let id = partners.first(where: { $0.value == userId })?.key { return id }
        if let id = conversationId, partners[id] == nil, IDs.isSniffies(id) { return id }
        return nil
    }

    private func deliver(conversationId: String?, userId: String, body: String, file: String?) async throws -> String? {
        guard IDs.isSniffies(userId) else { throw ApiError(status: 400, message: "Unknown profile.") }
        let fileValue: Any = file ?? NSNull()
        guard let convoId = resolveConversation(conversationId, userId: userId) else {
            let result = try requireOK(try await api(
                "POST", "/api/conversation/new",
                body: [
                    "userIdTo": userId, "global": false, "conversationId": NSNull(),
                    "file": fileValue, "body": body, "forcePhoneMessage": false,
                ]
            ), [200, 201])
            let data = JSON.object(result.data) ?? [:]
            let convo = data.obj("conversation") ?? [:]
            let newId = convo.str("id") ?? convo.str("_id") ?? data.str("conversationId")
            if let newId, IDs.isSniffies(newId) {
                partners[newId] = userId
                await releaseSpamFlag(newId, force: true)
            }
            return newId
        }
        _ = try requireOK(try await api(
            "POST", "/api/conversation/newMessage",
            body: [
                "conversationId": convoId,
                "chatObj": [
                    "userIdTo": userId, "global": false, "conversationId": convoId,
                    "file": fileValue, "body": body, "forcePhoneMessage": false,
                ] as JSONObject,
            ]
        ), [200, 201])
        partners[convoId] = userId
        // A send can flag the thread as spam. Clear it so Sniffies keeps the chat.
        unflagged.remove(convoId)
        await releaseSpamFlag(convoId, force: true)
        return convoId
    }

    // MARK: Uploads

    private static let photoBucketHost = "sniffies-chat-photos.s3.us-west-2.amazonaws.com"

    /// 32 lowercase letters and digits, the shape the Sniffies web client uses.
    private static func randomName() -> String {
        let chars = Array("abcdefghijklmnopqrstuvwxyz0123456789")
        var rng = SystemRandomNumberGenerator()
        return String((0..<32).map { _ in chars[Int(rng.next(upperBound: UInt64(chars.count)))] })
    }

    /// Upload through a Sniffies presigned S3 URL. If the PUT fails, ask for
    /// a fresh signature and try once more (the first URL may have expired).
    private func s3Upload(group: String, fileName: String, jpeg: Data) async throws {
        var lastFailure = "Photo upload failed."
        let version = sessionVersion
        for _ in 0..<2 {
            try requireCurrentSession(version)
            let signed = try requireOK(try await api("POST", "/api/upload-signature", body: ["fileName": fileName, "photoGroup": group]))
            guard let meta = JSON.object(signed.data),
                  let target = meta.str("url").flatMap(URL.init(string:)),
                  target.scheme == "https", target.host == Self.photoBucketHost,
                  meta.str("key")?.hasSuffix("/" + fileName) == true else {
                throw ApiError(status: 502, message: "Sniffies did not accept the photo upload.")
            }
            do {
                let put = try await HTTP.upload("PUT", target, headers: [("Content-Type", "image/jpeg")], body: jpeg, service: "Sniffies")
                if [200, 201, 204].contains(put.status) { return }
                lastFailure = "Photo upload failed (\(put.status))."
            } catch {
                lastFailure = "Photo upload failed: \(error.localizedDescription)"
            }
        }
        throw ApiError(status: 502, message: lastFailure)
    }

    func markRead(conversationId: String, userId: String, messageId: String) async {
        guard partners[conversationId] == userId, IDs.isSniffies(messageId) else { return }
        _ = try? await api(
            "PUT", "/api/message/read",
            body: [
                "conversationId": conversationId,
                "userId": userId,
                "accountType": partnerAccount[userId] ?? "paid",
                "lastReadMessageId": messageId,
            ]
        )
    }

    func conversationId(with userId: String) -> String? {
        partners.first { $0.value == userId }?.key
    }

    // MARK: Profiles

    func profile(_ userId: String, distance: Double?) async throws -> Profile {
        guard IDs.isSniffies(userId) else { throw ApiError(status: 400, message: "Unknown profile.") }
        let result = try requireOK(try await api("POST", "/api/user/full", body: ["userId": userId]))
        guard let data = JSON.object(result.data) else {
            throw ApiError(status: 502, message: "Sniffies returned an unreadable profile.")
        }
        let node = data.obj("user") ?? data
        let person = node.obj("data") ?? [:]
        let profile = person.obj("profile") ?? [:]
        var blurb = profile.str("blurb") ?? ""
        if profile.str("blurbClassification") == "NSFW" { blurb = "" }
        let extended = profile.obj("extended") ?? [:]
        var stats = Self.statRows(extended)
        let loc = profile.obj("location") ?? person.obj("location") ?? [:]
        let neighborhood = ProfileGeo.label(
            hood: [loc["neighbourhood"], loc["neighborhood"], loc["borough"], loc["suburb"], loc["district"], loc["area"],
                   profile["neighbourhood"], profile["neighborhood"], person["neighbourhood"], person["neighborhood"]],
            city: [loc["city"], loc["town"], loc["municipality"], profile["city"], person["city"]],
            name: [loc["name"], profile["locationName"], person["locationName"], loc["borough"], loc["neighbourhood"], loc["city"]]
        )
        let point = ProfileGeo.point(loc) ?? ProfileGeo.point(profile) ?? ProfileGeo.point(person)
        return Profile(
            id: userId,
            source: .sniffies,
            name: "",
            age: JSONValue.age(extended.obj("stats")?["age"]),
            distanceMiles: distance,
            online: Self.online(person),
            photos: Self.allPhotos(userId: userId, images: profile.objs("images")),
            blurb: String(blurb.prefix(400)),
            stats: stats,
            conversationId: conversationId(with: userId),
            neighborhood: neighborhood,
            latitude: point?.lat,
            longitude: point?.lng
        )
    }

    /// Readable rows from the extended profile sections (stats, identity, scene...).
    private static func statRows(_ extended: JSONObject) -> [StatRow] {
        var rows: [StatRow] = []
        let stats = extended.obj("stats") ?? [:]
        if let age = JSONValue.age(stats["age"]) { rows.append(StatRow(label: "Age", value: "\(age)")) }
        if let cm = JSONValue.bounded(stats["heightInCm"], 120, 230) { rows.append(StatRow(label: "Height", value: Units.height(cm: cm))) }
        if let kg = JSONValue.bounded(stats["weightInKg"], 40, 320) { rows.append(StatRow(label: "Weight", value: Units.weight(kg: kg))) }
        let skip: Set<String> = ["stats.age", "stats.heightInCm", "stats.weightInKg"]
        for section in extended.keys.sorted() {
            guard let block = extended.obj(section) else { continue }
            for key in block.keys.sorted() where !skip.contains("\(section).\(key)") {
                if section == "stats", key == "endowment", let info = block[key] as? JSONObject {
                    var bits: [String] = []
                    if let cm = JSONValue.bounded(info["lengthInCm"], 5, 35) { bits.append("\(Int(cm.rounded())) cm") }
                    if let cut = info["isCut"] as? Bool { bits.append(cut ? "Cut" : "Uncut") }
                    if !bits.isEmpty { rows.append(StatRow(label: "Endowment", value: bits.joined(separator: ", "))) }
                    continue
                }
                if let text = format(block[key]) {
                    rows.append(StatRow(label: pretty(key), value: text))
                }
            }
        }
        return rows
    }

    private static func format(_ value: Any?) -> String? {
        if let text = value as? String {
            let clean = text.trimmingCharacters(in: .whitespacesAndNewlines)
            return clean.isEmpty ? nil : pretty(clean)
        }
        if let number = value as? NSNumber {
            if JSONValue.isBool(number) { return number.boolValue ? "Yes" : nil }
            return number.stringValue
        }
        if let list = value as? [Any] {
            let parts = list.compactMap { $0 as? String }.filter { !$0.isEmpty }.map(pretty)
            return parts.isEmpty ? nil : parts.joined(separator: ", ")
        }
        return nil
    }

    /// "lookingFor" -> "Looking for", "vers_top" -> "Vers top".
    static func pretty(_ key: String) -> String {
        var out = ""
        for ch in key {
            if ch == "_" || ch == "-" { out.append(" ") }
            else if ch.isUppercase, let last = out.last, last.isLowercase { out.append(" "); out.append(contentsOf: ch.lowercased()) }
            else { out.append(ch) }
        }
        out = out.trimmingCharacters(in: .whitespaces)
        return out.prefix(1).uppercased() + out.dropFirst()
    }

    func block(_ userId: String) async throws {
        guard IDs.isSniffies(userId) else { throw ApiError(status: 400, message: "Unknown profile.") }
        _ = try requireOK(try await api("POST", "/api/blocking/block-user", body: ["userId": userId]), [200, 201, 204])
    }

    /// Log out on Sniffies too, then forget the session. Anonymous profiles are deleted on log out.
    func endSession() async {
        let version = sessionVersion
        if session?.signedIn == true {
            _ = try? await api("PUT", "/api/user/logout", body: JSONObject())
        }
        if sessionVersion == version { logout() }
    }

    /// Blocked-pair user ids for this account, from /api/blocking/get-batch.
    func blockedUserIds() async throws -> [String] {
        var ids: [String] = []
        var seen = Set<String>()
        let add: (Any?) -> Void = { value in
            guard let text = value as? String, IDs.isSniffies(text), !seen.contains(text) else { return }
            seen.insert(text)
            ids.append(text)
        }
        var earliest = Self.utcNow()
        var pages = 0
        while pages < 60 {
            let result = try requireOK(
                try await api("POST", "/api/blocking/get-batch", body: ["earliestLoadedTimestamp": earliest])
            )
            guard let data = JSON.object(result.data) else { break }
            let pairs = data.obj("blockedUserPairs") ?? data.obj("blockedVisitorPairs")
            for item in pairs?.arr("blockedUserList") ?? [] {
                if let person = item as? JSONObject {
                    add(person.str("userId") ?? person.str("_id") ?? person.str("blockedUserId"))
                } else {
                    add(item)
                }
            }
            let batch = data.obj("blockedUserList")
            let items = batch?.objs("blockedUserItems") ?? []
            for item in items { add(item.str("userId") ?? item.str("_id") ?? item.str("blockedUserId")) }
            for person in batch?.objs("partialUsers") ?? [] { add(person.str("_id") ?? person.str("userId")) }
            if batch?["allBlockedUsersFetched"] as? Bool == true || items.isEmpty { break }
            guard let last = items.last?.str("createdAt"), last != earliest else { break }
            earliest = last
            pages += 1
        }
        if ids.isEmpty {
            // Fallback: the inbox payload also carries the blocked pair list.
            if let result = try? await api("GET", "/api/v2/post-authentication/chat-data"),
               let data = JSON.object(result.data) {
                let pairs = data.obj("blockedVisitorPairs") ?? data.obj("blockedUserPairs")
                for item in pairs?.arr("blockedUserList") ?? [] {
                    if let person = item as? JSONObject {
                        add(person.str("userId") ?? person.str("_id") ?? person.str("blockedUserId"))
                    } else {
                        add(item)
                    }
                }
            }
        }
        return ids
    }

    private static func utcNow() -> String {
        let fmt = ISO8601DateFormatter()
        fmt.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        return fmt.string(from: Date())
    }

    // MARK: Your profile (server.py fetch_sniffies_me_profile / update_sniffies_profile)

    private func currentUser() async throws -> JSONObject {
        let result = try await api("POST", "/api/authenticate/current", body: JSONObject())
        // Sniffies answers 205 and clears the access_token cookie when the login has expired.
        if result.status == 205 || session?.jar["access_token"] == nil {
            throw ApiError(status: 401, message: "Your Sniffies login has expired. Sign in again.")
        }
        _ = try requireOK(result)
        guard let user = JSON.object(result.data)?.obj("user") else {
            throw ApiError(status: 502, message: "Sniffies returned an unreadable profile.")
        }
        if var current = session {
            Self.remember(account: result.data, into: &current)
            session = current
            persist(current)
        }
        return user
    }

    private static func extendedBlocks(_ user: JSONObject) -> (priv: JSONObject, pub: JSONObject) {
        (user.obj("private")?.obj("profile")?.obj("extended") ?? [:],
         user.obj("data")?.obj("profile")?.obj("extended") ?? [:])
    }

    private static func value(at key: String, in block: JSONObject) -> Any? {
        let parts = key.split(separator: ".", maxSplits: 1).map(String.init)
        guard parts.count == 2 else { return nil }
        return block.obj(parts[0])?[parts[1]]
    }

    private static func set(_ value: Any, at key: String, in block: inout JSONObject) {
        let parts = key.split(separator: ".", maxSplits: 1).map(String.init)
        guard parts.count == 2 else { return }
        var section = block.obj(parts[0]) ?? [:]
        section[parts[1]] = value
        block[parts[0]] = section
    }

    /// Your photos, including ones still waiting on Sniffies' review.
    private static func ownPhotos(_ user: JSONObject, userId: String) -> [OwnPhoto] {
        let images = user.obj("private")?.obj("profile")?["images"] as? [Any]
            ?? user.obj("data")?.obj("profile")?.arr("images") ?? []
        var photos: [OwnPhoto] = []
        for case let image as JSONObject in images {
            guard let path = image.str("path"), IDs.isFileName(path) else { continue }
            photos.append(OwnPhoto(
                path: path,
                isPrimary: image["isPrimary"] as? Bool == true,
                pending: (image.str("status") ?? "").lowercased().contains("pending"),
                urls: photoURLs(userId: userId, path: path)
            ))
        }
        return photos.filter(\.isPrimary) + photos.filter { !$0.isPrimary }
    }

    func myProfile() async throws -> SniffiesMyProfile {
        let user = try await currentUser()
        let userId = user.str("_id") ?? session?.userId ?? ""
        let privateProfile = user.obj("private")?.obj("profile") ?? [:]
        let blurb = privateProfile.str("blurb") ?? user.obj("data")?.obj("profile")?.str("blurb") ?? ""
        let (priv, pub) = Self.extendedBlocks(user)
        var values: [String: FieldValue] = [:]
        var visible: [String: Bool] = [:]
        for field in SniffiesField.all {
            let value = FieldValue.read(Self.value(at: field.key, in: priv), kind: field.kind)
            values[field.key] = value
            if value.isSet {
                visible[field.key] = FieldValue.read(Self.value(at: field.key, in: pub), kind: field.kind).isSet
            }
        }
        return SniffiesMyProfile(userId: userId, aboutMe: blurb, values: values, visible: visible,
                                 photos: Self.ownPhotos(user, userId: userId))
    }

    static let blurbMax = 1000

    /// Save About me (when given) and any changed fields.
    func saveProfile(aboutMe: String?, changes: [String: FieldValue], visible: [String: Bool]) async throws {
        if let aboutMe {
            let blurb = aboutMe.trimmingCharacters(in: .whitespacesAndNewlines)
            guard blurb.count <= Self.blurbMax else {
                throw ApiError(status: 400, message: "About me must be under \(Self.blurbMax) characters.")
            }
            let result = try requireOK(try await api("PUT", "/api/visitor/current/blurb", body: ["blurb": blurb]), [200, 201])
            if JSON.object(result.data)?["isBlurbSpam"] as? Bool == true {
                throw ApiError(status: 400, message: "Sniffies flagged that text as spam. Try different wording.")
            }
        }
        guard !changes.isEmpty else { return }
        // Start from what Sniffies has now so fields this app doesn't know survive.
        var (priv, pub) = Self.extendedBlocks(try await currentUser())
        for (key, value) in changes {
            Self.set(value.json, at: key, in: &priv)
            Self.set(visible[key] == false ? value.unsetJSON : value.json, at: key, in: &pub)
        }
        _ = try requireOK(try await api(
            "POST", "/api/profile/update",
            body: ["publicExtendedProfile": pub, "privateExtendedProfile": priv]
        ), [200, 201])
    }

    func setPrimaryPhoto(_ path: String) async throws {
        guard IDs.isFileName(path) else { throw ApiError(status: 400, message: "Unknown photo.") }
        _ = try requireOK(try await api("POST", "/api/v2/visitor/set-primary-photo", body: ["photoToSet": path]), [200, 201])
    }

    func deletePhoto(_ path: String) async throws {
        guard IDs.isFileName(path) else { throw ApiError(status: 400, message: "Unknown photo.") }
        _ = try requireOK(try await api("POST", "/api/v2/visitor/current/unset-profile-photo", body: ["photoToUnset": path]), [200, 201])
    }

    /// Sniffies keeps a 120×120 thumbnail beside every profile photo: upload
    /// both, then register the main file. The first photo becomes the main one.
    func addProfilePhoto(jpeg: Data, thumbnail: Data) async throws {
        let base = Self.randomName()
        let main = "\(base)-profile-pic.jpeg"
        try await s3Upload(group: "profile", fileName: main, jpeg: jpeg)
        try await s3Upload(group: "profile", fileName: "\(base)-profile-pic-thumb.jpeg", jpeg: thumbnail)
        let user = try await currentUser()
        let hasPrimary = Self.ownPhotos(user, userId: session?.userId ?? "").contains(where: \.isPrimary)
        _ = try requireOK(try await api(
            "POST", "/api/v2/visitor/current/set-profile-photo",
            body: ["fileName": main, "isPrimaryPhoto": !hasPrimary, "photoToUnset": NSNull(), "isPending": false]
        ), [200, 201])
    }
}

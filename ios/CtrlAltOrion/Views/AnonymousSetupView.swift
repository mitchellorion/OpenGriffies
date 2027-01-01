import SwiftUI
import WebKit

/// An anonymous Sniffies access token has accountType "anonymous" in its JWT payload.
func isAnonymousSniffiesToken(_ token: String?) -> Bool {
    guard let token else { return false }
    let parts = token.split(separator: ".", omittingEmptySubsequences: false)
    guard parts.count >= 2 else { return false }
    var body = String(parts[1]).replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
    while body.count % 4 != 0 { body += "=" }
    guard let data = Data(base64Encoded: body), let payload = JSON.object(data) else { return false }
    if let kind = payload.str("accountType"), kind.lowercased() == "anonymous" { return true }
    if let flag = payload["anonymous"] as? Bool, flag { return true }
    return false
}

/// Opens Sniffies in an isolated WebView so you can use Sniffies' own
/// age gate and shape check. The cookies are passed back only after the
/// checks are done and an anonymous burner exists.
struct AnonymousSetupView: View {
    let onCookies: ([String: String]) -> Void
    let onClose: () -> Void

    @State private var dataStore = WKWebsiteDataStore.nonPersistent()
    @State private var webView: WKWebView?
    @State private var finished = false
    @State private var readyChecks = 0

    var body: some View {
        NavigationStack {
            VStack(alignment: .leading, spacing: 8) {
                Text("Tap Use Anonymously, confirm your birth year and that you are 18+, then finish the shape check. Close this page when the Sniffies map loads.")
                    .font(.footnote)
                    .foregroundStyle(Color.cbMuted)
                    .padding(.horizontal)
                    .padding(.top, 8)
                AnonymousWebView(dataStore: dataStore) { web in
                    webView = web
                }
            }
            .background(Color.cbBackground)
            .navigationTitle("Anonymous burner")
            .inlineTitle()
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Close") { onClose() }
                }
            }
        }
        .task {
            while !Task.isCancelled && !finished {
                if let web = webView, let jar = await anonymousWebCookies(from: dataStore),
                   jar["access_token"] != nil, IDs.isSniffies(jar["id"]),
                   isAnonymousSniffiesToken(jar["access_token"]) {
                    // The burner cookie exists before the age check and the shape captcha.
                    // Only a loaded map with no challenge on screen counts as finished.
                    let js = "(function(){try{" +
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
                    let value = try? await web.evaluateJavaScript(js)
                    if (value as? String) == "ready" {
                        readyChecks += 1
                    } else {
                        readyChecks = 0
                    }
                    if readyChecks >= 2 {
                        finished = true
                        onCookies(jar)
                        break
                    }
                } else {
                    readyChecks = 0
                }
                try? await Task.sleep(nanoseconds: 1_000_000_000)
            }
        }
    }
}

private struct AnonymousWebView: UIViewRepresentable {
    let dataStore: WKWebsiteDataStore
    let onReady: (WKWebView) -> Void

    func makeCoordinator() -> Coordinator { Coordinator() }

    func makeUIView(context: Context) -> WKWebView {
        let config = WKWebViewConfiguration()
        config.websiteDataStore = dataStore
        config.defaultWebpagePreferences.allowsContentJavaScript = true
        let web = WKWebView(frame: .zero, configuration: config)
        web.customUserAgent = SniffiesClient.userAgent
        web.allowsBackForwardNavigationGestures = true
        web.navigationDelegate = context.coordinator
        web.uiDelegate = context.coordinator
        web.load(URLRequest(url: URL(string: "https://sniffies.com/")!))
        DispatchQueue.main.async { onReady(web) }
        return web
    }

    func updateUIView(_ uiView: WKWebView, context: Context) {}

    static func dismantleUIView(_ uiView: WKWebView, coordinator: Coordinator) {
        uiView.stopLoading()
        uiView.navigationDelegate = nil
        uiView.uiDelegate = nil
    }

    final class Coordinator: NSObject, WKNavigationDelegate, WKUIDelegate {
        func webView(
            _ webView: WKWebView,
            createWebViewWith configuration: WKWebViewConfiguration,
            for navigationAction: WKNavigationAction,
            windowFeatures: WKWindowFeatures
        ) -> WKWebView? {
            if navigationAction.targetFrame == nil { webView.load(navigationAction.request) }
            return nil
        }
    }
}

private func anonymousWebCookies(from store: WKWebsiteDataStore) async -> [String: String]? {
    let cookies: [HTTPCookie] = await withCheckedContinuation { cont in
        store.httpCookieStore.getAllCookies { cont.resume(returning: $0) }
    }
    var jar: [String: String] = [:]
    // More specific domains first, so the broad .sniffies.com values win.
    for cookie in cookies.filter({ $0.domain.lowercased().contains("sniffies.com") })
        .sorted(by: { $0.domain.count > $1.domain.count }) {
        jar[cookie.name] = cookie.value
    }
    return jar.isEmpty ? nil : jar
}

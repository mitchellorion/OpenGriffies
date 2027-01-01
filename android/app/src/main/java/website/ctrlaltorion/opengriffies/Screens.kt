package website.ctrlaltorion.opengriffies

import android.Manifest
import android.content.pm.PackageManager
import android.text.format.DateFormat
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.foundation.text.ClickableText
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import coil.compose.AsyncImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.coroutines.resume
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// MARK: Shared pieces

internal fun Modifier.scrollToTopShortcut(enabled: Boolean, onScroll: () -> Unit): Modifier =
    onPreviewKeyEvent { event ->
        if (!enabled || event.key != Key.DirectionUp || !event.isCtrlPressed || !event.isShiftPressed ||
            event.isAltPressed || event.isMetaPressed
        ) {
            false
        } else {
            if (event.type == KeyEventType.KeyDown && event.nativeKeyEvent.repeatCount == 0) onScroll()
            true
        }
    }

@Composable
fun WarningBanner(lines: List<String>) {
    if (lines.isEmpty()) return
    Column(
        Modifier
            .padding(horizontal = 8.dp, vertical = 4.dp)
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(CB.card)
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        for (line in lines) {
            Text("⚠ $line", color = CB.blue, fontSize = 13.sp)
        }
    }
}

/** Per-chat AI switch, shown where the network tag sits when the
 *  Individual AI toggle is on in Accounts. */
@Composable
fun IndividualAIToggle(model: AppModel, conversationId: String?) {
    if (conversationId == null) {
        Text(
            "AI Off",
            color = CB.muted.copy(alpha = 0.5f),
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier
                .clip(RoundedCornerShape(50))
                .background(CB.card)
                .padding(horizontal = 8.dp, vertical = 4.dp),
        )
        return
    }
    val on = model.isIndividualAI(conversationId)
    Row(
        Modifier
            .clip(RoundedCornerShape(50))
            .background(if (on) CB.blue else CB.card)
            .then(if (on) Modifier else Modifier.border(1.dp, CB.line, RoundedCornerShape(50)))
            .clickable { model.toggleIndividualAI(conversationId) }
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text("✨", fontSize = 10.sp)
        Text(
            if (on) "AI On" else "AI Off",
            color = if (on) CB.ink else CB.muted,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
        )
    }
}

@Composable
fun Avatar(
    photo: List<String>,
    source: Source,
    online: Boolean,
    size: Int = 52,
    seed: String? = null,
    ring: Color? = null,
) {
    Box(
        Modifier
            .size(size.dp)
            .clip(CircleShape)
            .border(2.dp, ring ?: CB.of(source), CircleShape)
            .background(CB.card),
    ) {
        RemoteImage(
            photo,
            modifier = Modifier.fillMaxSize().clip(CircleShape),
            fill = true,
            privacy = true,
            eyeSize = maxOf(14, size / 2),
            seed = seed,
        )
    }
}

fun timeAgo(ms: Long?): String {
    if (ms == null) return ""
    val diff = System.currentTimeMillis() - ms
    return when {
        diff < 0 -> "now"
        diff < 60_000 -> "now"
        diff < 3_600_000 -> "${diff / 60_000}m"
        diff < 86_400_000 -> "${diff / 3_600_000}h"
        diff < 7 * 86_400_000 -> "${diff / 86_400_000}d"
        else -> SimpleDateFormat("MMM d", Locale.US).format(Date(ms))
    }
}

// MARK: Welcome and sign-in

@Composable
fun WelcomeScreen(model: AppModel) {
    Column(
        Modifier
            .fillMaxSize()
            .background(CB.background)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        AsyncImage(
            model = R.mipmap.ic_launcher,
            contentDescription = null,
            modifier = Modifier
                .size(96.dp)
                .clip(RoundedCornerShape(24.dp))
                .border(1.dp, CB.line, RoundedCornerShape(24.dp)),
        )
        Text("OpenGriffies", color = CB.text, fontSize = 30.sp, fontWeight = FontWeight.Bold)
        SignInCard(model, Source.sniffies)
        SignInCard(model, Source.grindr)
    }
}

@Composable
fun SignInCard(model: AppModel, source: Source, onEditProfile: (() -> Unit)? = null) {
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var browser by remember { mutableStateOf(false) }
    var needsVerification by remember { mutableStateOf(false) }
    var countryCode by remember { mutableStateOf("") }
    var phone by remember { mutableStateOf("") }
    var smsCode by remember { mutableStateOf("") }
    var codeSent by remember { mutableStateOf(false) }
    var info by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val signedInAs = if (source == Source.sniffies) model.sniffiesEmail else model.grindrEmail
    val anonOn = source == Source.sniffies && model.anonymousMode

    if (browser) {
        BrowserSignInDialog(
            email = email,
            onCookies = { jar ->
                browser = false
                scope.launch {
                    busy = true
                    error = null
                    try {
                        model.signInSniffiesWithCookies(jar, email)
                        password = ""
                    } catch (e: Exception) {
                        error = e.message ?: "Could not finish sign-in."
                    }
                    busy = false
                }
            },
            onClose = { browser = false },
        )
    }

    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(CB.card)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(
                Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(CB.of(source)),
            )
            Text(source.label, color = CB.text, fontWeight = FontWeight.Bold)
        }
        if (anonOn) {
            Text("Anonymous profile is summoned. Signed in as Anonymous burner.", color = CB.blue, fontSize = 14.sp, fontWeight = FontWeight.Bold)
            Text("Your linked Sniffies accounts stay saved. Terminate the anon profile in Accounts when you are done. Save people you want to keep as favorites.", color = CB.muted, fontSize = 12.sp)
        } else if (signedInAs != null) {
            Text("Signed in as $signedInAs", color = CB.muted, fontSize = 14.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (source == Source.sniffies && onEditProfile != null) {
                    Button(
                        onClick = onEditProfile,
                        enabled = !busy,
                        colors = ButtonDefaults.buttonColors(containerColor = CB.blue, contentColor = CB.ink),
                    ) { Text("Edit profile") }
                }
                OutlinedButton(
                    onClick = {
                        scope.launch {
                            busy = true
                            model.signOut(source)
                            busy = false
                        }
                    },
                    enabled = !busy,
                ) { Text("Sign out") }
            }
        } else if (needsVerification) {
            Text(
                "Grindr needs to check the phone number on this account. Grindr sends a text code. Enter the country code (for example 1) and the phone number.",
                color = CB.muted,
                fontSize = 12.sp,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = countryCode,
                    onValueChange = { countryCode = it },
                    label = { Text("Country code") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.widthIn(max = 130.dp),
                )
                OutlinedTextField(
                    value = phone,
                    onValueChange = { phone = it },
                    label = { Text("Phone number") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                    modifier = Modifier.weight(1f),
                )
            }
            info?.let { Text(it, color = CB.muted, fontSize = 12.sp) }
            if (codeSent) {
                OutlinedTextField(
                    value = smsCode,
                    onValueChange = { smsCode = it },
                    label = { Text("Text code") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                )
                Button(
                    onClick = {
                        scope.launch {
                            busy = true
                            error = null
                            try {
                                model.verifyGrindrCode(countryCode, phone, smsCode)
                                needsVerification = false
                                codeSent = false
                                countryCode = ""
                                phone = ""
                                smsCode = ""
                                info = null
                                password = ""
                            } catch (e: Exception) {
                                error = e.message ?: "Could not verify the code."
                            }
                            busy = false
                        }
                    },
                    enabled = !busy && smsCode.trim().isNotEmpty(),
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = CB.blue, contentColor = CB.ink),
                ) { Text(if (busy) "Verifying…" else "Verify and sign in", fontWeight = FontWeight.Bold) }
            }
            Button(
                onClick = {
                    scope.launch {
                        busy = true
                        error = null
                        info = null
                        try {
                            info = model.sendGrindrCode(countryCode, phone)
                            smsCode = ""
                            codeSent = true
                        } catch (e: Exception) {
                            info = null
                            error = e.message ?: "Could not send the code."
                        }
                        busy = false
                    }
                },
                enabled = !busy && countryCode.isNotEmpty() && phone.isNotEmpty(),
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(containerColor = CB.blue, contentColor = CB.ink),
            ) { Text(if (codeSent) "Send code again" else "Send text code", fontWeight = FontWeight.Bold) }
            error?.let { Text(it, color = CB.danger, fontSize = 13.sp) }
            OutlinedButton(
                onClick = {
                    needsVerification = false
                    codeSent = false
                    countryCode = ""
                    phone = ""
                    smsCode = ""
                    info = null
                    error = null
                    password = ""
                    model.cancelGrindrVerification()
                },
                enabled = !busy,
            ) { Text("Cancel") }
        } else {
            OutlinedTextField(
                value = email,
                onValueChange = { email = it },
                label = { Text("Email") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = password,
                onValueChange = { password = it },
                label = { Text("Password") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth(),
            )
            error?.let { Text(it, color = CB.danger, fontSize = 13.sp) }
            Button(
                onClick = {
                    scope.launch {
                        busy = true
                        error = null
                        try {
                            model.signIn(source, email, password)
                            password = ""
                        } catch (e: GrindrVerificationNeeded) {
                            needsVerification = true
                            codeSent = false
                            info = null
                            error = e.message
                        } catch (e: Exception) {
                            error = e.message ?: "Could not sign in."
                        }
                        busy = false
                    }
                },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(containerColor = CB.blue, contentColor = CB.ink),
            ) {
                Text(if (busy) "Signing in…" else "Sign in")
            }
            if (source == Source.sniffies) {
                OutlinedButton(
                    onClick = { browser = true },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Sign in in browser")
                }
                Text(
                    "Use this if Sniffies blocks the sign-in from this phone. Sign in on the page that opens.",
                    color = CB.muted,
                    fontSize = 12.sp,
                )
            }
        }
    }
}

/** Cookies stored for sniffies.com by the in-app browser. */
private fun sniffiesWebCookies(): Map<String, String> {
    val cm = CookieManager.getInstance()
    val out = LinkedHashMap<String, String>()
    for (url in listOf("https://sniffies.com/", "https://uswapi2.sniffies.com/", "https://uswapi.sniffies.com/")) {
        val raw = cm.getCookie(url) ?: continue
        for (part in raw.split(";")) {
            val idx = part.indexOf('=')
            if (idx <= 0) continue
            val name = part.substring(0, idx).trim()
            val value = part.substring(idx + 1).trim()
            if (name.isNotEmpty() && value.isNotEmpty()) out[name] = value
        }
    }
    return out
}

/** A real browser page for Sniffies sign-in, to get past a Cloudflare block. */
@Composable
fun BrowserSignInDialog(
    email: String,
    onCookies: (Map<String, String>) -> Unit,
    onClose: () -> Unit,
) {
    var webView by remember { mutableStateOf<WebView?>(null) }
    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(Modifier.fillMaxSize().background(CB.background)) {
            Row(
                Modifier.fillMaxWidth().padding(10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "Sniffies sign-in",
                    color = CB.text,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
                OutlinedButton(onClick = onClose) { Text("Close") }
            }
            Text(
                "Sign in on the page below. This screen closes by itself when you are signed in.",
                color = CB.muted,
                fontSize = 12.sp,
                modifier = Modifier.padding(horizontal = 10.dp),
            )
            AndroidView(
                factory = { ctx ->
                    WebView(ctx).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.databaseEnabled = true
                        // A plain Chrome user agent, so Cloudflare does not treat it as a WebView.
                        settings.userAgentString = settings.userAgentString.replace(" wv", "")
                        CookieManager.getInstance().setAcceptCookie(true)
                        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                        CookieManager.getInstance().removeAllCookies(null)
                        CookieManager.getInstance().flush()
                        webViewClient = WebViewClient()
                        webChromeClient = WebChromeClient()
                        loadUrl("https://sniffies.com/")
                        webView = this
                    }
                },
                modifier = Modifier.fillMaxWidth().weight(1f),
            )
        }
    }
    LaunchedEffect(Unit) {
        while (true) {
            val jar = sniffiesWebCookies()
            if (jar["access_token"] != null && IDs.isSniffies(jar["id"])) {
                CookieManager.getInstance().flush()
                onCookies(jar)
                break
            }
            delay(1000)
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            webView?.let { view ->
                view.stopLoading()
                view.destroy()
            }
            webView = null
        }
    }
}

/** True when a Sniffies access_token belongs to an anonymous profile. */
fun isAnonymousSniffiesToken(token: String?): Boolean {
    if (token.isNullOrEmpty()) return false
    val parts = token.split(".")
    if (parts.size < 2) return false
    return try {
        var raw = parts[1].replace('-', '+').replace('_', '/')
        while (raw.length % 4 != 0) raw += "="
        val bytes = android.util.Base64.decode(raw, android.util.Base64.DEFAULT)
        val data = org.json.JSONObject(String(bytes, Charsets.UTF_8))
        data.optString("accountType").equals("anonymous", ignoreCase = true)
    } catch (e: Exception) {
        false
    }
}

/** A real browser page that makes a Sniffies anonymous profile (age check and shape captcha). */
@Composable
fun AnonymousSetupDialog(
    onCookies: suspend (Map<String, String>) -> Unit,
    onClose: () -> Unit,
) {
    var webView by remember { mutableStateOf<WebView?>(null) }
    var status by remember { mutableStateOf("Waiting for you to finish the age check and the shape check.") }
    var checking by remember { mutableStateOf(false) }
    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(Modifier.fillMaxSize().background(CB.background).safeDrawingPadding()) {
            Row(
                Modifier.fillMaxWidth().padding(10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "Create anonymous burner",
                    color = CB.text,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
                OutlinedButton(onClick = onClose) { Text("Close") }
            }
            Text(
                "Tap Use Anonymously on the page. Pick your birth year, confirm you are 18 or older, and finish the shape check. This screen closes by itself only after the map loads and Sniffies accepts the new profile.",
                color = CB.muted,
                fontSize = 12.sp,
                modifier = Modifier.padding(horizontal = 10.dp),
            )
            Text(
                status,
                color = if (checking) CB.blue else CB.muted,
                fontSize = 12.sp,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            )
            AndroidView(
                factory = { ctx ->
                    WebView(ctx).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.databaseEnabled = true
                        // A plain Chrome user agent, so Cloudflare does not treat it as a WebView.
                        settings.userAgentString = settings.userAgentString.replace(" wv", "")
                        CookieManager.getInstance().setAcceptCookie(true)
                        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                        CookieManager.getInstance().removeAllCookies(null)
                        CookieManager.getInstance().flush()
                        webViewClient = WebViewClient()
                        webChromeClient = WebChromeClient()
                        loadUrl("https://sniffies.com/")
                        webView = this
                    }
                },
                modifier = Modifier.fillMaxWidth().weight(1f),
            )
        }
    }
    LaunchedEffect(Unit) {
        val gate = AnonSetupGate.Tracker()
        while (true) {
            delay(1000)
            val view = webView ?: continue
            val jar = sniffiesWebCookies()
            if (!(idsValid(jar) && isAnonymousSniffiesToken(jar["access_token"]))) {
                gate.offer(null)
                continue
            }
            // The burner cookie exists before the shape check. Only a loaded map with no
            // challenge on screen, seen twice in a row, counts as finished.
            val answer = kotlinx.coroutines.suspendCancellableCoroutine { cont ->
                view.evaluateJavascript(AnonSetupGate.probeJs) { value -> cont.resume(value) }
            }
            if (!gate.offer(answer)) continue
            CookieManager.getInstance().flush()
            val fresh = sniffiesWebCookies()
            if (!(idsValid(fresh) && isAnonymousSniffiesToken(fresh["access_token"]))) {
                gate.offer(null)
                continue
            }
            checking = true
            status = "Check finished. Asking Sniffies to confirm the anonymous profile…"
            try {
                onCookies(fresh)
                break
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Nothing was saved. Keep the page open so the user can finish or retry.
                checking = false
                status = (e.message ?: "Sniffies did not accept the anonymous profile.") + " Nothing was saved; you can retry here."
                gate.offer(null)
                delay(4000)
            }
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            webView?.let { view ->
                view.stopLoading()
                view.destroy()
            }
            webView = null
        }
    }
}

private fun idsValid(jar: Map<String, String>): Boolean =
    jar["access_token"] != null && IDs.isSniffies(jar["id"])

// MARK: Nearby grid

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GridScreen(
    model: AppModel,
    onOpen: (Card) -> Unit,
    onFilters: () -> Unit,
    onHarem: () -> Unit,
    onViews: () -> Unit,
    onMap: () -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    val shown = ProfileSorting.sortCards(
        model.visibleCards.filter { ProfileSorting.matchesCard(it, query) },
        model.nearbySort,
    ) { model.lastChatAt(it.source, it.id) }
    val searchedRef = ProfileLinks.fromSearch(query)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val gridState = rememberLazyGridState()
    val showScrollToTop = shown.size > 12
    val scrollToTop: () -> Unit = { scope.launch { gridState.scrollToItem(0) } }
    var locationMenu by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { model.refreshGrindrViews() }

    fun useLive() {
        scope.launch {
            val point = LocationProvider.current(context)
            if (point == null) {
                model.notice = "Could not get your location. Check that location is on."
            } else {
                model.usePoint(point.lat, point.lng, LocationMode.live)
            }
        }
    }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        if (result.values.any { it }) useLive() else model.notice = "Location permission is needed for live location."
    }

    Column(
        Modifier.fillMaxSize().background(CB.background)
            .scrollToTopShortcut(enabled = showScrollToTop && !locationMenu, onScroll = scrollToTop),
    ) {
        TopAppBar(
            title = { Text("Nearby", fontWeight = FontWeight.Bold, modifier = Modifier.semantics { heading() }) },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = CB.background, titleContentColor = CB.text),
            actions = {
                if (showScrollToTop) {
                    IconButton(onClick = scrollToTop) {
                        Icon(painterResource(R.drawable.ic_scroll_newest), contentDescription = stringResource(R.string.nearby_scroll_top), tint = CB.blue)
                    }
                }
                Box {
                    IconButton(onClick = { locationMenu = true }) {
                        Text(
                            when (model.locationMode) {
                                LocationMode.home -> "📍"
                                LocationMode.pin -> "📌"
                                LocationMode.live -> "🛰"
                            },
                            fontSize = 18.sp,
                        )
                    }
                    DropdownMenu(expanded = locationMenu, onDismissRequest = { locationMenu = false }) {
                        DropdownMenuItem(
                            text = { Text(if (model.locationMode == LocationMode.live) "Update live location" else "Use live location") },
                            onClick = {
                                locationMenu = false
                                val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                                val coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
                                if (fine || coarse) useLive() else permissionLauncher.launch(
                                    arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
                                )
                            },
                        )
                        DropdownMenuItem(text = { Text("Choose on map…") }, onClick = {
                            locationMenu = false
                            onMap()
                        })
                        DropdownMenuItem(
                            text = { Text("Use Sniffies account location") },
                            enabled = model.sniffiesEmail != null,
                            onClick = {
                                locationMenu = false
                                scope.launch { model.useHomeLocation() }
                            },
                        )
                    }
                }
                IconButton(onClick = onViews) {
                    Box {
                        Text("🔥", fontSize = 17.sp)
                        val total = model.grindrViews?.total ?: 0
                        if (total > 0) {
                            Text(
                                minOf(total, 99).toString(),
                                color = CB.ink,
                                fontSize = 9.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.align(Alignment.TopEnd).clip(RoundedCornerShape(50)).background(CB.grindr).padding(horizontal = 4.dp),
                            )
                        }
                    }
                }
                IconButton(onClick = onHarem) {
                    Box {
                        Text("♥", color = CB.danger, fontSize = 18.sp)
                        if (model.harem.isNotEmpty()) {
                            Text(
                                model.harem.size.toString(),
                                color = CB.ink,
                                fontSize = 9.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.align(Alignment.TopEnd).clip(RoundedCornerShape(50)).background(CB.danger).padding(horizontal = 4.dp),
                            )
                        }
                    }
                }
                IconButton(onClick = onFilters) {
                    Box {
                        Text("⚙", color = CB.blue, fontSize = 18.sp)
                        if (model.filters.count > 0) {
                            Text(
                                model.filters.count.toString(),
                                color = CB.ink,
                                fontSize = 9.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.align(Alignment.TopEnd).clip(RoundedCornerShape(50)).background(CB.blue).padding(horizontal = 4.dp),
                            )
                        }
                    }
                }
                IconButton(onClick = { model.refreshGrid() }) {
                    Icon(Icons.Default.Refresh, contentDescription = stringResource(R.string.nearby_refresh), tint = CB.blue)
                }
            },
        )
        WarningBanner(model.gridWarnings)
        SearchSortRow(
            query = query,
            onQuery = { query = it },
            placeholder = "Search name, or paste a profile link",
            sort = model.nearbySort,
            options = listOf(ProfileSort.Distance, ProfileSort.Online, ProfileSort.Name, ProfileSort.RecentChat),
            onSort = { model.updateNearbySort(it) },
            onSearch = { searchedRef?.let { onOpen(model.cardForRef(it)) } },
        )
        if (searchedRef != null) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Profile link or id detected (" + searchedRef.source.label + ")",
                    color = CB.muted, fontSize = 12.sp, modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = { onOpen(model.cardForRef(searchedRef)) },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text("Open profile", color = CB.blue) }
            }
        } else if (query.isNotBlank()) {
            Text(
                "Showing " + shown.size + " matching " + (if (shown.size == 1) "profile" else "profiles"),
                color = CB.muted, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
            )
        }
        if (model.filters.isActive && model.cards.isNotEmpty()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Showing ${shown.size} of ${model.cards.size}", color = CB.muted, fontSize = 12.sp, modifier = Modifier.weight(1f))
                TextButton(onClick = { model.resetFilters() }) { Text("Clear filters", color = CB.blue, fontSize = 12.sp) }
            }
        }
        when {
            model.loadingGrid && model.cards.isEmpty() -> {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = CB.blue)
                }
            }
            shown.isEmpty() && model.gridLoadedOnce && !model.loadingGrid -> {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        if (query.isNotBlank()) "No loaded profile matches this search." + (if (searchedRef != null) "\nUse Open profile to load it by its link." else "")
                        else if (model.filters.isActive) "No one matches these filters." else "No one here yet.\nTap refresh, or turn on Live location.",
                        color = CB.muted,
                        textAlign = TextAlign.Center,
                    )
                }
            }
            else -> {
                androidx.compose.foundation.lazy.grid.LazyVerticalGrid(
                    state = gridState,
                    columns = androidx.compose.foundation.lazy.grid.GridCells.Adaptive(minSize = 110.dp),
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                    contentPadding = PaddingValues(2.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    items(shown, key = { it.id }) { card ->
                        val accent = if (card.source == Source.grindr) {
                            model.accountColor("grindr")
                        } else model.accountColor(card.accountKey)
                        CardCell(card, accent = accent) { onOpen(card) }
                    }
                }
            }
        }
    }
}

fun cardCaption(card: Card): String {
    val parts = ArrayList<String>()
    if (card.name.isNotEmpty()) parts.add(card.name)
    card.age?.let { parts.add(it.toString()) }
    Units.miles(card.distanceMiles)?.let { parts.add(it) }
    return parts.joinToString(" · ")
}

@Composable
fun CardCell(card: Card, accent: Color? = null, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val identity = card.name.ifBlank { card.source.label }
    val openLabel = stringResource(R.string.inbox_open_profile, identity)
    Box(
        Modifier
            .aspectRatio(1f)
            .clip(RoundedCornerShape(2.dp))
            .background(CB.card)
            .onFocusChanged { focused = it.isFocused }
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { if (cardCaption(card).isBlank()) contentDescription = openLabel },
    ) {
        RemoteImage(
            card.photo,
            modifier = Modifier.fillMaxSize(),
            fill = true,
            privacy = true,
            eyeSize = 28,
            seed = card.id,
        )
        Box(Modifier.align(Alignment.TopStart).padding(5.dp)) { SourceTag(card.source, tint = accent) }
        if (card.unread > 0) {
            Text(
                card.unread.toString(),
                color = CB.ink,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(4.dp)
                    .clip(RoundedCornerShape(50))
                    .background(CB.blue)
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            )
        }
        rightNowLabel(card.rightNow)?.let { label ->
            Text(
                label,
                color = GrindrHostingPurple,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(4.dp)
                    .clip(RoundedCornerShape(50))
                    .background(Color.Black.copy(alpha = 0.68f))
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            )
        }
        Box(
            Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.75f))))
                .padding(6.dp),
        ) {
            Text(
                cardCaption(card),
                style = TextStyle(
                    color = Color.White,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                ).onlineGlow(card.online),
                maxLines = 1,
            )
        }
        if (focused) {
            Box(Modifier.matchParentSize().border(3.dp, CB.blue, RoundedCornerShape(2.dp)))
        }
    }
}

// MARK: Chats

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatsScreen(model: AppModel, onOpen: (Conversation) -> Unit, onOpenProfile: (Card) -> Unit) {
    var filter by rememberSaveable { mutableStateOf(InboxFilter.All) }
    var accountFilter by rememberSaveable { mutableStateOf<String?>(null) }
    var showFilters by remember { mutableStateOf(false) }
    var chatQuery by rememberSaveable { mutableStateOf("") }
    val accounts = model.sendableSniffiesAccounts()
    if (accountFilter != null && accounts.none { it.key == accountFilter }) accountFilter = null
    val pins = model.inboxPins
    val (pinnedChats, otherChats) = model.conversations.filter {
        filter.includes(it) && (accountFilter == null || it.accountKey == accountFilter)
    }.partition {
        model.inboxPinKey(it)?.let(pins::contains) == true
    }
    val list = (pinnedChats + otherChats).filter { ProfileSorting.matchesConversation(it, chatQuery) }
    val listState = rememberLazyListState()
    val scrollScope = rememberCoroutineScope()
    val filterLabel = if (accountFilter == null) stringResource(filter.label) else {
        "${stringResource(filter.label)} · ${model.accountShortName(accountFilter)}"
    }
    val scrollToTop: () -> Unit = { scrollScope.launch { listState.scrollToItem(0) } }
    Column(
        Modifier.fillMaxSize().background(CB.background).onPreviewKeyEvent { event ->
            if (showFilters || !event.isCtrlPressed || event.isAltPressed || event.isMetaPressed) {
                false
            } else if (event.key == Key.DirectionUp && event.isShiftPressed && list.isNotEmpty()) {
                if (event.type == KeyEventType.KeyDown) scrollToTop()
                true
            } else if (event.key == Key.R && !event.isShiftPressed) {
                if (event.type == KeyEventType.KeyDown && !model.loadingChats) model.refreshChats()
                true
            } else false
        },
    ) {
        TopAppBar(
            title = { Text(stringResource(R.string.inbox_title), fontWeight = FontWeight.Bold, modifier = Modifier.semantics { heading() }) },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = CB.background, titleContentColor = CB.text),
            actions = {
                if (list.size > 12) {
                    IconButton(onClick = scrollToTop) {
                        Icon(painterResource(R.drawable.ic_scroll_newest), contentDescription = stringResource(R.string.inbox_scroll_top), tint = CB.blue)
                    }
                }
                Box {
                    IconButton(onClick = { showFilters = true }, modifier = Modifier.semantics { stateDescription = filterLabel }) {
                        Icon(Icons.Default.List, contentDescription = stringResource(R.string.inbox_filter), tint = CB.blue)
                    }
                    DropdownMenu(expanded = showFilters, onDismissRequest = { showFilters = false }) {
                        InboxFilter.entries.forEach { option ->
                            DropdownMenuItem(
                                text = { Text(stringResource(option.label)) },
                                trailingIcon = if (option == filter) {
                                    { Icon(Icons.Default.Check, contentDescription = null) }
                                } else null,
                                onClick = { filter = option; showFilters = false },
                            )
                        }
                        if (accounts.isNotEmpty()) {
                            HorizontalDivider()
                            DropdownMenuItem(
                                text = { Text("All accounts") },
                                trailingIcon = if (accountFilter == null) {
                                    { Icon(Icons.Default.Check, contentDescription = null) }
                                } else null,
                                onClick = { accountFilter = null; showFilters = false },
                            )
                            accounts.forEach { acc ->
                                val color = model.accountColor(acc.key)
                                DropdownMenuItem(
                                    text = {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            Box(Modifier.size(10.dp).clip(CircleShape).background(color))
                                            Text(if (acc.isAnon) "Anon" else acc.email.substringBefore('@'))
                                        }
                                    },
                                    trailingIcon = if (accountFilter == acc.key) {
                                        { Icon(Icons.Default.Check, contentDescription = null) }
                                    } else null,
                                    onClick = { accountFilter = acc.key; showFilters = false },
                                )
                            }
                        }
                    }
                }
                IconButton(onClick = { model.refreshChats() }, enabled = !model.loadingChats) {
                    Icon(Icons.Default.Refresh, contentDescription = stringResource(R.string.inbox_refresh), tint = CB.blue)
                }
            },
        )
        WarningBanner(model.chatWarnings)
        if (model.conversations.isNotEmpty()) {
            SearchField(
                value = chatQuery,
                onValueChange = { chatQuery = it },
                placeholder = "Search chats by name or message",
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            )
        }
        when {
            model.conversations.isEmpty() && model.loadingChats -> {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = CB.blue)
                }
            }
            model.conversations.isEmpty() -> {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        stringResource(R.string.inbox_empty),
                        color = CB.muted,
                        textAlign = TextAlign.Center,
                    )
                }
            }
            list.isEmpty() && chatQuery.isNotBlank() -> {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("No chats match this search.", color = CB.muted)
                        TextButton(onClick = { chatQuery = "" }) { Text("Clear search", color = CB.blue) }
                    }
                }
            }
            list.isEmpty() -> {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        val emptyText = when {
                            accountFilter != null -> "No chats for this account."
                            filter == InboxFilter.Unread -> stringResource(R.string.inbox_empty_unread)
                            else -> stringResource(R.string.inbox_empty_online)
                        }
                        Text(emptyText, color = CB.muted)
                        TextButton(onClick = { filter = InboxFilter.All; accountFilter = null }) { Text(stringResource(R.string.inbox_show_all)) }
                    }
                }
            }
            else -> {
                LazyColumn(Modifier.fillMaxSize().focusGroup(), state = listState) {
                    items(list, key = { "${it.source}:${it.accountKey}:${it.conversationId}" }) { convo ->
                        val pinKey = model.inboxPinKey(convo)
                        val pinned = pinKey?.let(pins::contains) == true
                        val rowAccent = if (convo.source == Source.grindr) {
                            model.accountColor("grindr")
                        } else model.accountColor(convo.accountKey)
                        val accountLabel = if (convo.source == Source.sniffies && accounts.size > 1) {
                            model.accountShortName(convo.accountKey)
                        } else null
                        ConversationRow(
                            convo = convo,
                            pinned = pinned,
                            accent = rowAccent,
                            accountLabel = accountLabel,
                            onSetPinned = pinKey?.let { key -> { newValue -> model.setInboxPinned(newValue, convo, key) } },
                            onClick = { onOpen(convo) },
                            onOpenProfile = { onOpenProfile(model.cardFor(convo)) },
                        )
                    }
                }
            }
        }
    }
}

private enum class InboxFilter(val label: Int) {
    All(R.string.inbox_all), Unread(R.string.inbox_unread), Online(R.string.inbox_online);

    fun includes(conversation: Conversation): Boolean = when (this) {
        All -> true
        Unread -> conversation.unread > 0
        Online -> conversation.online
    }
}

@Composable
private fun ConversationRow(
    convo: Conversation,
    pinned: Boolean,
    accent: Color,
    accountLabel: String?,
    onSetPinned: ((Boolean) -> Unit)?,
    onClick: () -> Unit,
    onOpenProfile: () -> Unit,
) {
    var chatFocused by remember { mutableStateOf(false) }
    var profileFocused by remember { mutableStateOf(false) }
    var optionsFocused by remember { mutableStateOf(false) }
    var showOptions by remember { mutableStateOf(false) }
    val chatState = when {
        pinned && convo.online -> stringResource(R.string.inbox_pinned_online)
        pinned -> stringResource(R.string.inbox_pinned)
        convo.online -> stringResource(R.string.inbox_online)
        else -> null
    }
    val displayName = convo.name.ifEmpty { convo.age?.toString() ?: convo.source.label }
    val profileLabel = stringResource(R.string.inbox_open_profile, displayName)
    val title = if (convo.name.isNotEmpty() && convo.age != null) "${convo.name}, ${convo.age}" else displayName
    // Sibling click targets give keyboards and screen readers distinct profile and chat actions.
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .then(if (profileFocused) Modifier.border(2.dp, CB.blue, RoundedCornerShape(8.dp)) else Modifier)
                .onFocusChanged { profileFocused = it.isFocused }
                .clickable(role = Role.Button, onClick = onOpenProfile)
                .semantics { contentDescription = profileLabel }
                .padding(horizontal = 8.dp, vertical = 4.dp),
        ) {
            Avatar(convo.photo, convo.source, convo.online, seed = convo.userId, ring = accent)
        }
        Column(
            Modifier.weight(1f)
                .then(if (chatFocused) Modifier.border(2.dp, CB.blue, RoundedCornerShape(8.dp)) else Modifier)
                .onFocusChanged { chatFocused = it.isFocused }
                .clickable(role = Role.Button, onClick = onClick)
                .semantics { if (chatState != null) stateDescription = chatState }
                .padding(start = 4.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                SourceTag(convo.source, tint = accent)
                if (accountLabel != null) {
                    Text(accountLabel, color = accent, fontSize = 10.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                }
                if (pinned) {
                    Icon(painterResource(R.drawable.ic_chat_pin), contentDescription = null, tint = CB.blue, modifier = Modifier.size(14.dp))
                }
                Text(
                    title,
                    style = LocalTextStyle.current.copy(color = CB.text, fontWeight = FontWeight.SemiBold).onlineGlow(convo.online),
                    maxLines = 1,
                    modifier = Modifier.weight(1f),
                )
                Text(timeAgo(convo.lastAt), color = CB.muted, fontSize = 12.sp)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                val snippet = convo.preview.ifEmpty { "…" }
                val preview = if (convo.mine) stringResource(R.string.inbox_own_preview, snippet) else snippet
                Text(
                    preview,
                    color = if (convo.unread > 0) CB.text else CB.muted,
                    fontSize = 14.sp,
                    maxLines = 1,
                    modifier = Modifier.weight(1f),
                )
                if (convo.unread > 0) {
                    val unreadLabel = pluralStringResource(R.plurals.inbox_unread_count, convo.unread, convo.unread)
                    Text(
                        convo.unread.toString(),
                        color = CB.ink,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(CB.blue)
                            .padding(horizontal = 7.dp, vertical = 2.dp)
                            .clearAndSetSemantics { contentDescription = unreadLabel },
                    )
                }
            }
        }
        if (onSetPinned != null) {
            Box {
                IconButton(
                    onClick = { showOptions = true },
                    modifier = Modifier
                        .then(if (optionsFocused) Modifier.border(2.dp, CB.blue, CircleShape) else Modifier)
                        .onFocusChanged { optionsFocused = it.isFocused },
                ) {
                    Icon(Icons.Default.MoreVert, contentDescription = stringResource(R.string.inbox_chat_options, displayName), tint = CB.blue)
                }
                DropdownMenu(expanded = showOptions, onDismissRequest = { showOptions = false }) {
                    DropdownMenuItem(
                        text = { Text(stringResource(if (pinned) R.string.inbox_unpin else R.string.inbox_pin)) },
                        onClick = {
                            showOptions = false
                            onSetPinned(!pinned)
                        },
                    )
                }
            }
        }
    }
}

// MARK: Chat

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(
    model: AppModel,
    initial: ChatTarget,
    onBack: () -> Unit,
    onOpenProfile: (Card) -> Unit,
    onOpenPhoto: (List<String>) -> Unit,
) {
    var target by remember { mutableStateOf(initial) }
    var messages by remember { mutableStateOf<List<Message>>(emptyList()) }
    var theirReadId by remember { mutableStateOf<String?>(null) }
    var draft by remember { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var sendError by remember { mutableStateOf<String?>(null) }
    var loaded by remember { mutableStateOf(false) }
    var showDrawer by remember { mutableStateOf(false) }
    var showChatPhotos by remember(target, model.grindrEmail) { mutableStateOf(false) }
    var galleryAccount by remember { mutableStateOf<String?>(null) }
    var galleryConversation by remember { mutableStateOf<String?>(null) }
    val photoMessages = if (target.source == Source.grindr && model.grindrEmail != null &&
        galleryAccount == model.grindrEmail && target.conversationId != null &&
        galleryConversation == target.conversationId && error == null
    ) messages.asReversed().filter { it.canAppearInPhotoGallery && it.image.isNotEmpty() } else emptyList()
    val albumAccount = model.grindrEmail?.takeIf { target.source == Source.grindr && galleryAccount == it &&
        target.conversationId != null && galleryConversation == target.conversationId && error == null }
    var showAlbumShare by remember(target, albumAccount) { mutableStateOf(false) }
    if (showAlbumShare && albumAccount != null) {
        MyGrindrAlbumsDialog(model, albumAccount, target) { showAlbumShare = false }
    }
    if (showChatPhotos) ChatPhotoGalleryDialog(photoMessages) { showChatPhotos = false }
    LaunchedEffect(model.sniffiesInboxGeneration) { showDrawer = false }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    var showMessageSearch by rememberSaveable { mutableStateOf(false) }
    var messageQuery by rememberSaveable { mutableStateOf("") }
    val messageNeedle = if (showMessageSearch) messageQuery.trim() else ""
    val shownMessages = if (messageNeedle.isEmpty()) messages else messages.filter {
        it.text?.contains(messageNeedle, ignoreCase = true) == true
    }

    suspend fun load() {
        val requested = target
        val account = model.grindrEmail
        val convoId = requested.conversationId
        if (convoId == null) {
            loaded = true
            return
        }
        try {
            val thread = model.thread(requested)
            if (requested != target || (requested.source == Source.grindr && account != model.grindrEmail)) return
            messages = thread.messages
            galleryAccount = if (requested.source == Source.grindr) account else null
            galleryConversation = convoId
            theirReadId = thread.theirReadId
            error = null
            thread.messages.lastOrNull { !it.mine }?.let { incoming ->
                model.markRead(target, incoming)
                model.awayRespond(target, thread.messages)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (requested != target || (requested.source == Source.grindr && account != model.grindrEmail)) return
            galleryAccount = null
            galleryConversation = null
            error = e.message ?: "Could not load the chat."
        }
        loaded = true
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            scope.launch {
                sending = true
                try {
                    val convoId = model.sendPhoto(context, uri, target)
                    if (target.conversationId == null && convoId != null) {
                        target = target.copy(conversationId = convoId)
                    } else {
                        load()
                    }
                    model.refreshChats()
                } catch (e: Exception) {
                    error = e.message ?: "Could not send the photo."
                }
                sending = false
            }
        }
    }

    val sendAccounts = if (target.source == Source.sniffies) model.sendableSniffiesAccounts() else emptyList()
    val accountKey = if (target.source == Source.sniffies) (target.accountKey ?: model.primarySniffiesKey) else null
    val chatAccent = when {
        target.source == Source.grindr -> model.accountColor("grindr")
        else -> model.accountColor(accountKey)
    }

    fun switchTo(nextKey: String) {
        val next = model.switchAccount(target, nextKey) ?: return
        target = next
        messages = emptyList()
        theirReadId = null
        error = null
        sendError = null
        loaded = next.conversationId == null
        showDrawer = false
    }

    LaunchedEffect(target.conversationId, target.accountKey) {
        while (true) {
            load()
            delay(6_000)
        }
    }
    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) listState.animateScrollToItem(messages.size - 1)
    }

    fun send() {
        val text = draft
        if (text.isBlank() || sending) return
        sending = true
        sendError = null
        scope.launch {
            try {
                val convoId = model.send(target, text)
                if (draft == text) draft = ""
                if (target.conversationId == null && convoId != null) {
                    target = target.copy(conversationId = convoId)
                } else {
                    load()
                }
                model.refreshChats()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                sendError = "Could not confirm delivery. Check the thread before sending again."
            } finally {
                sending = false
            }
        }
    }

    Column(Modifier.fillMaxSize().background(CB.background)) {
        TopAppBar(
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = CB.text)
                }
            },
            title = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.clickable { onOpenProfile(model.cardFor(target)) },
                ) {
                    Avatar(model.photoFor(target), target.source, false, size = 28, seed = target.userId, ring = chatAccent)
                    Text(
                        target.title,
                        style = LocalTextStyle.current.copy(fontWeight = FontWeight.Bold, color = CB.text).onlineGlow(model.onlineFor(target)),
                        maxLines = 1,
                    )
                }
            },
            actions = {
                TextButton(onClick = {
                    showMessageSearch = !showMessageSearch
                    if (!showMessageSearch) messageQuery = ""
                }) { Text(if (showMessageSearch) "Close" else "Search", color = chatAccent) }
                if (photoMessages.isNotEmpty()) {
                    TextButton(onClick = { showChatPhotos = true }) { Text("Photos") }
                }
                Box(Modifier.padding(end = 12.dp)) {
                    if (model.individualAIEnabled) {
                        IndividualAIToggle(model, target.conversationId)
                    } else {
                        SourceTag(target.source, tint = chatAccent)
                    }
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = CB.background, titleContentColor = CB.text),
        )
        if (showMessageSearch) {
            SearchField(
                value = messageQuery,
                onValueChange = { messageQuery = it },
                placeholder = "Search in this chat",
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            )
            if (messageNeedle.isNotEmpty()) {
                Text(
                    shownMessages.size.toString() + (if (shownMessages.size == 1) " message found" else " messages found"),
                    color = CB.muted, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
                )
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (!loaded && target.conversationId != null) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = CB.blue)
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (loaded && messages.isEmpty()) {
                        item {
                            Text(
                                if (target.conversationId == null) "Say hi." else "No messages yet.",
                                color = CB.muted,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.fillMaxWidth().padding(top = 32.dp),
                            )
                        }
                    }
                    items(shownMessages, key = { it.id }) { message ->
                        Bubble(
                            message, seen = message.id == theirReadId, accent = chatAccent,
                            onOpenPhoto = { if (message.image.isNotEmpty()) onOpenPhoto(message.image) },
                            onOpenProfile = onOpenProfile,
                            cardForRef = { model.cardForRef(it) },
                        )
                    }
                }
            }
        }
        (sendError ?: error)?.let {
            Text(it, color = CB.danger, fontSize = 13.sp, modifier = Modifier
                .padding(horizontal = 12.dp, vertical = 4.dp)
                .semantics { liveRegion = LiveRegionMode.Polite })
        }
        if (sendAccounts.size >= 2) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    Modifier
                        .clip(RoundedCornerShape(50))
                        .background(chatAccent)
                        .clickable {
                            val index = sendAccounts.indexOfFirst { it.key == accountKey }
                            val next = sendAccounts[(if (index < 0) 0 else index + 1) % sendAccounts.size]
                            switchTo(next.key)
                        }
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                        .semantics { contentDescription = "Sending account. Tap to switch." },
                ) {
                    Text(
                        "Sending as ${model.accountShortName(accountKey)}  ⇄",
                        color = CB.ink,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
                Text("Tap to switch account", color = CB.muted, fontSize = 11.sp)
            }
        }
        Row(
            Modifier
                .fillMaxWidth()
                .background(CB.background)
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            IconButton(onClick = { showDrawer = true }, enabled = !sending) {
                Icon(PhotoGlyph, contentDescription = "Photos", tint = chatAccent, modifier = Modifier.size(24.dp))
            }
            if (albumAccount != null) {
                TextButton(onClick = { showAlbumShare = true }, enabled = !sending) { Text("Albums", color = chatAccent) }
            }
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it; sendError = null },
                placeholder = { Text("Message") },
                modifier = Modifier.weight(1f).heightIn(max = 130.dp),
                shape = RoundedCornerShape(20.dp),
                maxLines = 5,
            )
            Button(
                onClick = { send() },
                enabled = !sending && draft.isNotBlank(),
                colors = ButtonDefaults.buttonColors(containerColor = chatAccent, contentColor = CB.ink),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
            ) {
                Text(if (sending) "Sending…" else "Send", fontWeight = FontWeight.Bold)
            }
        }
        if (showDrawer) {
            PhotoDrawerDialog(
                model = model,
                hint = "Sends in this chat.",
                takenOnGrindrAvailable = target.source == Source.grindr,
                onSaved = { photo ->
                    sending = true
                    try {
                        val convoId = model.sendDrawerPhoto(photo, target)
                        if (target.conversationId == null && convoId != null) {
                            target = target.copy(conversationId = convoId)
                        } else {
                            load()
                        }
                        model.refreshChats()
                    } finally {
                        sending = false
                    }
                },
                onNew = { bytes, takenOnGrindr ->
                    sending = true
                    try {
                        val convoId = model.sendPhotoBytes(bytes, target, takenOnGrindr)
                        if (target.conversationId == null && convoId != null) {
                            target = target.copy(conversationId = convoId)
                        } else {
                            load()
                        }
                        model.refreshChats()
                    } finally {
                        sending = false
                    }
                },
                onClose = { showDrawer = false },
            )
        }
    }
}

@Composable
fun Bubble(
    message: Message,
    seen: Boolean,
    accent: Color = CB.blue,
    onOpenPhoto: (() -> Unit)? = null,
    onOpenProfile: ((Card) -> Unit)? = null,
    cardForRef: ((ProfileRef) -> Card)? = null,
) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = if (message.mine) Arrangement.End else Arrangement.Start,
    ) {
        Column(
            Modifier.widthIn(max = 280.dp),
            horizontalAlignment = if (message.mine) Alignment.End else Alignment.Start,
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            val text = message.text
            if (message.image.isNotEmpty()) {
                // Photos stay as a small picture tile in the chat. Tap to open full size.
                RemoteImage(
                    message.image,
                    modifier = Modifier.size(150.dp).clip(RoundedCornerShape(14.dp)),
                    fill = true,
                    privacy = true,
                    onTap = onOpenPhoto,
                )
            } else if (text.isNullOrEmpty() && message.at != null) {
                // A photo message whose file could not be read: keep a small icon row.
                Box(
                    Modifier.size(150.dp).clip(RoundedCornerShape(14.dp)).background(CB.card),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(PhotoGlyph, contentDescription = "Photo", tint = CB.muted, modifier = Modifier.size(36.dp))
                }
            }
            if (!text.isNullOrEmpty()) {
                val links = remember(text) { ProfileLinks.linksIn(text) }
                val bubbleModifier = Modifier
                    .clip(RoundedCornerShape(16.dp))
                    .background(if (message.mine) accent else CB.card)
                    .padding(horizontal = 12.dp, vertical = 8.dp)
                    .clearAndSetSemantics { contentDescription = if (message.mine) "You: $text" else "From contact: $text" }
                if (links.isEmpty()) {
                    Text(text, color = if (message.mine) CB.ink else CB.text, modifier = bubbleModifier)
                } else {
                    val context = LocalContext.current
                    val linkColor = if (message.mine) CB.ink else CB.blue
                    val annotated = remember(text, linkColor) {
                        buildAnnotatedString {
                            append(text)
                            for (link in links) {
                                addStyle(
                                    SpanStyle(textDecoration = TextDecoration.Underline, fontWeight = FontWeight.SemiBold, color = linkColor),
                                    link.start, link.end,
                                )
                                addStringAnnotation("link", link.url, link.start, link.end)
                            }
                        }
                    }
                    ClickableText(
                        text = annotated,
                        style = LocalTextStyle.current.copy(color = if (message.mine) CB.ink else CB.text),
                        modifier = bubbleModifier,
                        onClick = { offset ->
                            val hit = annotated.getStringAnnotations("link", offset, offset).firstOrNull() ?: return@ClickableText
                            val url = hit.item
                            val ref = ProfileLinks.fromLink(url)
                            if (ref != null && onOpenProfile != null && cardForRef != null) {
                                onOpenProfile(cardForRef(ref))
                            } else if (!openInBrowser(context, url)) {
                                // Not a web link and not a profile: leave it as plain text.
                            }
                        },
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                message.at?.let {
                    Text(DateFormat.getTimeFormat(LocalContext.current).format(Date(it)), color = CB.muted, fontSize = 10.sp)
                }
                if (seen) Text("· Seen", color = CB.muted, fontSize = 10.sp)
            }
        }
    }
}

package website.ctrlaltorion.opengriffies

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Place
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.delay

/** Every screen that the back stack can hold. */
sealed class Screen {
    data class Profile(val card: Card) : Screen()
    data class Chat(val target: ChatTarget) : Screen()
    data class PlaceDetail(val place: Place) : Screen()
    data object Harem : Screen()
    data class SavedProfile(val item: HaremProfile) : Screen()
    data class EditProfile(val accountKey: String) : Screen()
    data object Filters : Screen()
    data object MapPicker : Screen()
    data object Views : Screen()
    data object Albums : Screen()
    data class Album(val item: SharedAlbum) : Screen()
    data object BlockedPairs : Screen()
    data class Spot(val spot: ProfileSpot) : Screen()
}

/** What a widget tap or refresh asked the app to open. */
data class WidgetOpen(
    val kind: String,
    val tab: Int = 0,
    val refresh: Boolean = false,
    val source: String? = null,
    val conversationId: String? = null,
    val userId: String? = null,
    val name: String? = null,
    val photo: String? = null,
)

private fun parseWidgetOpen(intent: Intent?): WidgetOpen? {
    if (intent == null) return null
    val kind = intent.getStringExtra("widget_open")
    val refresh = intent.getBooleanExtra("widget_refresh", false)
    if (kind == null && !refresh) return null
    return WidgetOpen(
        kind = kind ?: "",
        tab = intent.getIntExtra("widget_tab", 0),
        refresh = refresh,
        source = intent.getStringExtra("source"),
        conversationId = intent.getStringExtra("conversationId"),
        userId = intent.getStringExtra("userId"),
        name = intent.getStringExtra("name"),
        photo = intent.getStringExtra("photo"),
    )
}

class MainActivity : ComponentActivity() {
    private lateinit var model: AppModel
    private var widgetOpen by mutableStateOf<WidgetOpen?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        model = AppState.model(applicationContext)
        PrivacyState.on = model.privacyMode
        NetworkLogosState.on = model.networkLogos
        widgetOpen = parseWidgetOpen(intent)
        setContent {
            OpenGriffiesTheme {
                Root(
                    model = model,
                    widgetOpen = widgetOpen,
                    onWidgetHandled = { widgetOpen = null },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        widgetOpen = parseWidgetOpen(intent)
    }

    override fun onResume() {
        super.onResume()
        AppState.foreground = true
        val prefs = getSharedPreferences("opengriffies", MODE_PRIVATE)
        val active = prefs.getBoolean("backgroundActive", true)
        if (model.backgroundActive != active) model.updateBackgroundActive(active)
        KeepAliveService.sync(applicationContext, model)
    }

    override fun onPause() {
        AppState.foreground = false
        super.onPause()
    }
}

private fun cardTitle(card: Card): String {
    val parts = ArrayList<String>()
    if (card.name.isNotEmpty()) parts.add(card.name)
    card.age?.let { parts.add(it.toString()) }
    return parts.joinToString(" · ").ifEmpty { card.source.label }
}

@Composable
fun Root(
    model: AppModel,
    widgetOpen: WidgetOpen? = null,
    onWidgetHandled: () -> Unit = {},
) {
    var tab by remember { mutableStateOf(0) }
    var stack by remember { mutableStateOf(listOf<Screen>()) }
    var photoView by remember { mutableStateOf<List<String>?>(null) }
    val context = LocalContext.current

    // Privacy mode and the network logo toggle follow the settings.
    LaunchedEffect(model.privacyMode) { PrivacyState.on = model.privacyMode }
    LaunchedEffect(model.networkLogos) { NetworkLogosState.on = model.networkLogos }

    // Keep the background keeper in step with the setting and sign-in.
    val notifPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(model.signedInAnywhere, model.backgroundActive) {
        KeepAliveService.sync(context, model)
        if (
            Build.VERSION.SDK_INT >= 33 &&
            model.signedInAnywhere && model.backgroundActive &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    // Handle a tap or refresh from a home screen widget.
    LaunchedEffect(widgetOpen) {
        val open = widgetOpen ?: return@LaunchedEffect
        if (open.refresh) model.refreshAll()
        if (open.kind == "chat" && !open.userId.isNullOrBlank() && open.source != null) {
            val source = if (open.source == "grindr") Source.grindr else Source.sniffies
            val convo = model.conversations.firstOrNull {
                it.source == source && if (source == Source.sniffies) {
                    it.conversationId == open.conversationId && it.userId == open.userId
                } else (it.conversationId == open.conversationId || it.userId == open.userId)
            }
            val target = if (convo != null) {
                model.chatTargetFor(convo)
            } else if (source == Source.grindr) {
                val title = listOfNotNull(open.name?.takeIf { it.isNotBlank() }, source.label).firstOrNull() ?: source.label
                ChatTarget(
                    conversationId = open.conversationId,
                    userId = open.userId,
                    source = source,
                    title = title,
                    photo = listOfNotNull(open.photo?.takeIf { it.isNotBlank() }),
                )
            } else null
            tab = 1
            stack = target?.let { listOf(Screen.Chat(it)) } ?: emptyList()
        } else if (open.kind == "tab") {
            tab = open.tab.coerceIn(0, 4)
            stack = emptyList()
        }
        onWidgetHandled()
    }

    LaunchedEffect(model.signedInAnywhere) {
        if (model.signedInAnywhere && !model.gridLoadedOnce) model.refreshAll()
    }
    LaunchedEffect(model.sniffiesInboxGeneration) { photoView = null }

    // Keep the inbox fresh while signed in.
    LaunchedEffect(model.signedInAnywhere) {
        while (model.signedInAnywhere) {
            if (AppState.foreground) model.refreshChats()
            delay(20_000)
        }
    }

    BackHandler(enabled = stack.isNotEmpty()) {
        stack = stack.dropLast(1)
    }

    Box(Modifier.fillMaxSize()) {
        val current = stack.lastOrNull()
        if (!model.signedInAnywhere) {
            WelcomeScreen(model)
        } else if (current != null) {
            when (current) {
                is Screen.Profile -> ProfileScreen(
                    model = model,
                    card = current.card,
                    onBack = { stack = stack.dropLast(1) },
                    onChat = { stack = stack + Screen.Chat(it) },
                    onOpenProfile = { stack = stack.dropLast(1) + Screen.Profile(it) },
                    onOpenPhoto = { photoView = it },
                    onOpenSpot = { stack = stack + Screen.Spot(it) },
                )
                is Screen.Chat -> if (model.isCurrentChat(current.target)) ChatScreen(
                    model = model,
                    initial = current.target,
                    onBack = { stack = stack.dropLast(1) },
                    onOpenProfile = { stack = stack + Screen.Profile(it) },
                    onOpenPhoto = { photoView = it },
                )
                else LaunchedEffect(current) { stack = emptyList() }
                is Screen.Spot -> ProfileSpotScreen(
                    spot = current.spot,
                    onBack = { stack = stack.dropLast(1) },
                )
                is Screen.PlaceDetail -> PlaceDetailScreen(
                    model = model,
                    place = current.place,
                    onBack = { stack = stack.dropLast(1) },
                    onOpenProfile = { stack = stack + Screen.Profile(it) },
                    onOpenPhoto = { photoView = it },
                )
                Screen.Harem -> HaremScreen(
                    model = model,
                    onBack = { stack = stack.dropLast(1) },
                    onOpen = { stack = stack + Screen.SavedProfile(it) },
                )
                is Screen.SavedProfile -> HaremProfileScreen(
                    model = model,
                    item = current.item,
                    onBack = { stack = stack.dropLast(1) },
                    onRemoved = { stack = stack.dropLast(1) },
                    onOpenProfile = { stack = stack + Screen.Profile(it) },
                )
                is Screen.EditProfile -> EditProfileScreen(model, accountKey = current.accountKey, onBack = { stack = stack.dropLast(1) })
                Screen.Filters -> FiltersScreen(model, onBack = { stack = stack.dropLast(1) })
                Screen.MapPicker -> MapPickerScreen(model, onBack = { stack = stack.dropLast(1) })
                Screen.Views -> ViewsScreen(
                    model = model,
                    onBack = { stack = stack.dropLast(1) },
                    onOpenProfile = { stack = stack + Screen.Profile(it) },
                )
                Screen.Albums -> AlbumsScreen(
                    model = model,
                    onBack = { stack = stack.dropLast(1) },
                    onOpen = { stack = stack + Screen.Album(it) },
                )
                is Screen.Album -> AlbumScreen(
                    model = model,
                    item = current.item,
                    onBack = { stack = stack.dropLast(1) },
                    onOpenPhoto = { photoView = it },
                )
                Screen.BlockedPairs -> BlockedPairsScreen(
                    model = model,
                    onBack = { stack = stack.dropLast(1) },
                    onOpenProfile = { stack = stack + Screen.Profile(it) },
                )
            }
        } else {
            Scaffold(
                containerColor = CB.background,
                bottomBar = {
                    NavigationBar(containerColor = CB.card) {
                        NavigationBarItem(
                            selected = tab == 0,
                            onClick = { tab = 0 },
                            icon = { Icon(Icons.Default.Home, contentDescription = "Nearby") },
                            label = { Text("Nearby") },
                        )
                        NavigationBarItem(
                            selected = tab == 1,
                            onClick = { tab = 1 },
                            icon = {
                                if (model.unreadTotal > 0) {
                                    BadgedBox(badge = { Badge { Text(model.unreadTotal.toString()) } }) {
                                        Icon(Icons.Default.Email, contentDescription = "Chats")
                                    }
                                } else {
                                    Icon(Icons.Default.Email, contentDescription = "Chats")
                                }
                            },
                            label = { Text("Chats") },
                        )
                        NavigationBarItem(
                            selected = tab == 2,
                            onClick = { tab = 2 },
                            icon = { Icon(Icons.Default.Place, contentDescription = "Places") },
                            label = { Text("Places") },
                        )
                        NavigationBarItem(
                            selected = tab == 3,
                            onClick = { tab = 3 },
                            icon = { Icon(Icons.Default.Face, contentDescription = "Community") },
                            label = { Text("Community") },
                        )
                        NavigationBarItem(
                            selected = tab == 4,
                            onClick = { tab = 4 },
                            icon = { Icon(Icons.Default.Person, contentDescription = "Accounts") },
                            label = { Text("Accounts") },
                        )
                    }
                },
            ) { pad ->
                Box(Modifier.padding(pad).fillMaxSize()) {
                    when (tab) {
                        0 -> GridScreen(
                            model = model,
                            onOpen = { stack = stack + Screen.Profile(it) },
                            onFilters = { stack = stack + Screen.Filters },
                            onHarem = { stack = stack + Screen.Harem },
                            onViews = { stack = stack + Screen.Views },
                            onMap = { stack = stack + Screen.MapPicker },
                        )
                        1 -> ChatsScreen(
                            model = model,
                            onOpen = { stack = stack + Screen.Chat(model.chatTargetFor(it)) },
                            onOpenProfile = { stack = stack + Screen.Profile(it) },
                        )
                        2 -> PlacesScreen(model) { stack = stack + Screen.PlaceDetail(it) }
                        3 -> androidx.compose.runtime.key(model.sniffiesInboxGeneration) {
                            CommunityScreen(
                                model = model,
                                onOpenProfile = { stack = stack + Screen.Profile(it) },
                                onOpenHarem = { stack = stack + Screen.Harem },
                                onOpenPhoto = { photoView = it },
                            )
                        }
                        else -> AccountsScreen(
                            model = model,
                            onEditProfile = { key -> stack = stack + Screen.EditProfile(key) },
                            onMap = { stack = stack + Screen.MapPicker },
                            onViews = { stack = stack + Screen.Views },
                            onOpenAlbums = { stack = stack + Screen.Albums },
                            onBlocked = { stack = stack + Screen.BlockedPairs },
                        )
                    }
                }
            }
        }

        photoView?.let { urls ->
            PhotoViewerDialog(urls) { photoView = null }
        }

        model.notice?.let { message ->
            AlertDialog(
                onDismissRequest = { model.notice = null },
                title = { Text("OpenGriffies") },
                text = { Text(message) },
                confirmButton = {
                    TextButton(onClick = { model.notice = null }) { Text("OK") }
                },
                containerColor = CB.card,
                textContentColor = CB.text,
                titleContentColor = CB.text,
            )
        }
    }
}

package website.ctrlaltorion.opengriffies

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HaremScreen(model: AppModel, onBack: () -> Unit, onOpen: (HaremProfile) -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    val sorted = ProfileSorting.sortHarem(
        model.harem.filter { ProfileSorting.matchesHarem(it, query) },
        model.haremSort,
    ) { model.lastChatAt(it.source, it.userId) }
    Column(Modifier.fillMaxSize().background(CB.background)) {
        TopAppBar(
            navigationIcon = {
                IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = CB.text) }
            },
            title = { Text("Harem", fontWeight = FontWeight.Bold) },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = CB.background, titleContentColor = CB.text),
        )
        if (model.harem.isNotEmpty()) {
            SearchSortRow(
                query = query,
                onQuery = { query = it },
                placeholder = "Search saved profiles",
                sort = model.haremSort,
                options = listOf(ProfileSort.Saved, ProfileSort.Distance, ProfileSort.Online, ProfileSort.Name, ProfileSort.RecentChat),
                onSort = { model.updateHaremSort(it) },
            )
        }
        if (sorted.isEmpty() && model.harem.isNotEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("No saved profile matches this search.", color = CB.muted, textAlign = TextAlign.Center)
            }
        } else if (sorted.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    "Your Harem is empty.\nTap the heart on a profile or community post to save it here.",
                    color = CB.muted,
                    textAlign = TextAlign.Center,
                )
            }
        } else {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(minSize = 110.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
                contentPadding = PaddingValues(2.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                items(sorted, key = { it.id }) { item ->
                    HaremCell(model, item) { onOpen(item) }
                }
            }
        }
    }
}

@Composable
private fun HaremCell(model: AppModel, item: HaremProfile, onClick: () -> Unit) {
    Box(
        Modifier
            .aspectRatio(1f)
            .clip(RoundedCornerShape(2.dp))
            .background(CB.card)
            .clickable { onClick() },
    ) {
        val file = item.photos.firstOrNull()?.let { File(model.haremPhotoPath(it)) }
        if (file != null && file.exists()) {
            AsyncImage(
                model = file,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Text("👤", fontSize = 36.sp, modifier = Modifier.align(Alignment.Center))
        }
        Box(Modifier.align(Alignment.TopStart).padding(5.dp)) { SourceTag(item.source) }
        Text("♥", color = CB.danger, fontSize = 14.sp, modifier = Modifier.align(Alignment.TopEnd).padding(5.dp))
        val parts = ArrayList<String>()
        if (item.name.isNotEmpty()) parts.add(item.name)
        item.age?.let { parts.add(it.toString()) }
        val caption = parts.joinToString(" · ").ifEmpty { item.source.label }
        Box(
            Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .background(androidx.compose.ui.graphics.Brush.verticalGradient(listOf(androidx.compose.ui.graphics.Color.Transparent, androidx.compose.ui.graphics.Color.Black.copy(alpha = 0.75f))))
                .padding(6.dp),
        ) {
            Text(
                caption,
                style = LocalTextStyle.current.copy(
                    color = androidx.compose.ui.graphics.Color.White,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                ).onlineGlow(item.online),
                maxLines = 1,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HaremProfileScreen(
    model: AppModel,
    item: HaremProfile,
    onBack: () -> Unit,
    onRemoved: () -> Unit,
    onOpenProfile: (Card) -> Unit,
) {
    val context = LocalContext.current
    var confirmRemove by remember { mutableStateOf(false) }
    val heading = listOfNotNull(item.name.takeIf { it.isNotEmpty() }, item.age?.toString()).joinToString(", ").ifEmpty { item.source.label }
    Column(Modifier.fillMaxSize().background(CB.background)) {
        TopAppBar(
            navigationIcon = {
                IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = CB.text) }
            },
            title = {
                Text(
                    heading,
                    style = LocalTextStyle.current.copy(fontWeight = FontWeight.Bold, color = CB.text).onlineGlow(item.online),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            actions = { Box(Modifier.padding(end = 12.dp)) { SourceTag(item.source) } },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = CB.background, titleContentColor = CB.text),
        )
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            val photos = item.photos.mapNotNull { name -> File(model.haremPhotoPath(name)).takeIf { it.exists() } }
            if (photos.isEmpty()) {
                Box(Modifier.fillMaxWidth().aspectRatio(4f / 5f).background(CB.card), contentAlignment = Alignment.Center) {
                    Text("👤", fontSize = 64.sp)
                }
            } else {
                val pager = rememberPagerState(pageCount = { photos.size })
                HorizontalPager(state = pager, modifier = Modifier.fillMaxWidth().aspectRatio(4f / 5f)) { page ->
                    AsyncImage(model = photos[page], contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                }
            }
            Text(
                heading,
                style = LocalTextStyle.current.copy(color = CB.text, fontSize = 22.sp, fontWeight = FontWeight.Bold).onlineGlow(item.online),
            )
            Units.miles(item.distanceMiles)?.let { Text("📍 $it", color = CB.muted) }
            if (item.blurb.isNotEmpty()) Text(item.blurb, color = CB.text)
            val saved = SimpleDateFormat("MMM d, h:mm a", Locale.US).format(Date(item.savedAt))
            Text("♥ Saved $saved", color = CB.muted, fontSize = 12.sp)
            for (row in item.stats) {
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    Text(row.label, color = CB.muted, modifier = Modifier.weight(1f))
                    Text(row.value, color = CB.text, textAlign = TextAlign.End)
                }
            }
            val reference = ProfileLinks.display(item.source, item.userId)
            Text(
                reference,
                color = CB.blue,
                textDecoration = TextDecoration.Underline,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(onClickLabel = "Open profile") { onOpenProfile(model.cardForHarem(item)) }
                    .padding(vertical = 12.dp, horizontal = 4.dp),
            )
            Button(
                onClick = { onOpenProfile(model.cardForHarem(item)) },
                colors = ButtonDefaults.buttonColors(containerColor = CB.blue, contentColor = CB.ink),
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Open profile", fontWeight = FontWeight.Bold) }
            if (item.source == Source.sniffies) {
                OutlinedButton(
                    onClick = {
                        val link = ProfileLink.string(item.userId)
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("profile", link))
                        model.notice = "Copied $link"
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Copy profile link") }
            }
            Button(
                onClick = { confirmRemove = true },
                colors = ButtonDefaults.buttonColors(containerColor = CB.danger, contentColor = CB.ink),
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Remove from Harem") }
        }
    }
    if (confirmRemove) {
        AlertDialog(
            onDismissRequest = { confirmRemove = false },
            title = { Text("Remove from Harem?") },
            text = { Text("This deletes the saved copy of ${heading}.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmRemove = false
                    model.removeHared(item)
                    onRemoved()
                }) { Text("Remove", color = CB.danger) }
            },
            dismissButton = { TextButton(onClick = { confirmRemove = false }) { Text("Cancel") } },
            containerColor = CB.card,
            textContentColor = CB.text,
            titleContentColor = CB.text,
        )
    }
}

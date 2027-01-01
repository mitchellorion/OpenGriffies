package website.ctrlaltorion.opengriffies

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.AsyncImage
import kotlinx.coroutines.launch

/** Full-screen photo viewer with pinch zoom, double-tap zoom and Close. */
@Composable
fun PhotoViewerDialog(urls: List<String>, respectsPrivacy: Boolean = false, onClose: () -> Unit) {
    var scale by remember { mutableStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    val state = rememberTransformableState { zoom, pan, _ ->
        val next = (scale * zoom).coerceIn(1f, 6f)
        scale = next
        offset = if (next <= 1f) Offset.Zero else Offset(offset.x + pan.x, offset.y + pan.y)
    }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            if (respectsPrivacy && PrivacyState.on) {
                RemoteImage(urls, modifier = Modifier.fillMaxSize(), fill = false)
            } else AsyncImage(
                model = urls.firstOrNull(),
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        translationX = offset.x
                        translationY = offset.y
                    }
                    .transformable(state)
                    .clickable(onClick = onClose),
            )
            IconButton(
                onClick = onClose,
                modifier = Modifier.align(Alignment.TopEnd).padding(12.dp),
            ) {
                Icon(Icons.Default.Close, contentDescription = "Close photo", tint = Color.White)
            }
        }
    }
}

/** An in-memory gallery of regular photos from the currently loaded chat. */
@Composable
fun ChatPhotoGalleryDialog(photos: List<Message>, onClose: () -> Unit) {
    var selectedId by remember { mutableStateOf<String?>(null) }
    val selected = photos.firstOrNull { it.id == selectedId }
    LaunchedEffect(photos, selectedId) {
        if (selected == null) selectedId = null
    }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Column(Modifier.fillMaxSize().background(CB.background).safeDrawingPadding().padding(12.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("Chat photos", color = CB.text, fontWeight = FontWeight.Bold)
                IconButton(onClick = onClose) {
                    Icon(Icons.Default.Close, contentDescription = "Close chat photos", tint = CB.text)
                }
            }
            if (photos.isEmpty()) Text("No chat photos available.", color = CB.muted)
            LazyVerticalGrid(columns = GridCells.Adaptive(96.dp), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                itemsIndexed(photos, key = { _, photo -> photo.id }) { index, photo ->
                    RemoteImage(
                        photo.image,
                        modifier = Modifier.aspectRatio(1f).background(CB.card)
                            .semantics { contentDescription = "Chat photo ${index + 1}" },
                        onTap = { selectedId = photo.id },
                    )
                }
            }
        }
    }
    if (selected != null) PhotoViewerDialog(selected.image, respectsPrivacy = true) { selectedId = null }
}

/** The Photo drawer: saved chat photos from Sniffies and Grindr, plus a New photo button. */
@Composable
fun PhotoDrawerDialog(
    model: AppModel,
    hint: String,
    takenOnGrindrAvailable: Boolean = false,
    onSaved: suspend (DrawerPhoto) -> Unit,
    onNew: suspend (ByteArray, Boolean) -> Unit,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var photos by remember { mutableStateOf<List<DrawerPhoto>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var picked by remember { mutableStateOf<Uri?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            error = null
            picked = uri
        }
    }
    LaunchedEffect(Unit) {
        photos = model.drawerPhotos()
        if (photos.isEmpty() && !model.signedInAnywhere) error = "Sign in to Sniffies or Grindr first."
        loading = false
    }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize().background(CB.background).padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Photos", color = CB.text, fontSize = 20.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                OutlinedButton(onClick = onClose) { Text("Close") }
            }
            if (hint.isNotEmpty()) {
                Text(hint, color = CB.muted, fontSize = 12.sp, modifier = Modifier.padding(vertical = 6.dp))
            }
            error?.let { Text(it, color = CB.danger, fontSize = 13.sp, modifier = Modifier.padding(vertical = 4.dp)) }
            if (loading) {
                Box(Modifier.fillMaxWidth().padding(top = 40.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = CB.blue)
                }
            } else if (photos.isEmpty()) {
                Text("No saved photos yet. Tap New photo to send one.", color = CB.muted, modifier = Modifier.padding(vertical = 20.dp))
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(minSize = 88.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(vertical = 8.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    itemsIndexed(photos, key = { _, photo -> photo.id }) { index, photo ->
                        val label = stringResource(R.string.saved_photo_accessibility, index + 1, photo.source.label)
                        val sendLabel = stringResource(R.string.send_saved_photo_accessibility)
                        Box(
                            Modifier
                                .aspectRatio(1f)
                                .background(CB.card, RoundedCornerShape(10.dp))
                                .semantics { contentDescription = label }
                                .clickable(enabled = !busy, role = Role.Button, onClickLabel = sendLabel) {
                                    scope.launch {
                                        busy = true
                                        error = null
                                        try {
                                            onSaved(photo)
                                            onClose()
                                        } catch (e: Exception) {
                                            error = e.message ?: "Could not send that photo."
                                        }
                                        busy = false
                                    }
                                },
                        ) {
                            AsyncImage(
                                model = photo.urls.firstOrNull(),
                                contentDescription = null,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize(),
                            )
                            Box(Modifier.align(Alignment.TopStart).padding(4.dp)) { SourceTag(photo.source) }
                        }
                    }
                }
            }
            Button(
                onClick = { picker.launch("image/*") },
                enabled = !busy,
                colors = ButtonDefaults.buttonColors(containerColor = CB.blue, contentColor = CB.ink),
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp).heightIn(min = 48.dp),
            ) {
                Text("New photo", fontWeight = FontWeight.Bold)
            }
        }
    }
    picked?.let { uri ->
        PhotoCropDialog(
            context = context,
            uri = uri,
            takenOnGrindrAvailable = takenOnGrindrAvailable,
            onSend = { bytes, stamp ->
                onNew(bytes, stamp)
                picked = null
                onClose()
            },
            onCancel = { picked = null },
        )
    }
}

/** Editor for a new photo: crop, flip, rotate and the Taken on Grindr switch. */
@Composable
private fun PhotoCropDialog(
    context: Context,
    uri: Uri,
    takenOnGrindrAvailable: Boolean,
    onSend: suspend (ByteArray, Boolean) -> Unit,
    onCancel: () -> Unit,
) {
    var raw by remember { mutableStateOf<ByteArray?>(null) }
    var base by remember { mutableStateOf<Bitmap?>(null) }
    var steps by remember { mutableStateOf<List<ImagePrep.EditStep>>(emptyList()) }
    var crop by remember { mutableStateOf(ImagePrep.CropBox(0f, 0f, 1f, 1f)) }
    var stamp by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(uri) {
        try {
            val loaded = withContext(Dispatchers.IO) {
                val bytes = ImagePrep.read(context, uri)
                bytes to ImagePrep.preview(bytes)
            }
            raw = loaded.first
            base = loaded.second
        } catch (e: Exception) {
            error = e.message ?: "That photo couldn't be read."
        }
    }
    val shown = remember(base, steps) { base?.let { ImagePrep.applySteps(it, steps) } }
    fun addStep(step: ImagePrep.EditStep) {
        steps = steps + step
        // A turned photo is a different frame; the crop opens up again.
        crop = ImagePrep.CropBox(0f, 0f, 1f, 1f)
    }
    Dialog(
        onDismissRequest = onCancel,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        // Keep every control clear of the status bar, navigation bar, cutouts and keyboard,
        // and keep the buttons reachable in landscape by moving them beside the photo.
        BoxWithConstraints(
            Modifier.fillMaxSize().background(CB.background).safeDrawingPadding().imePadding().padding(12.dp),
        ) {
            val landscape = maxWidth > maxHeight
            val send: () -> Unit = {
                val bytes = raw
                if (bytes != null) {
                    val st = steps
                    val c = crop
                    scope.launch {
                        busy = true
                        error = null
                        try {
                            val out = withContext(Dispatchers.IO) {
                                if (st.isEmpty() && c.untouched) bytes else ImagePrep.edit(bytes, st, c)
                            }
                            onSend(out, stamp)
                        } catch (e: Exception) {
                            error = e.message ?: "Could not send that photo."
                        }
                        busy = false
                    }
                }
            }
            if (landscape) {
                Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    PhotoPreviewArea(shown, error, crop, stamp, { crop = it }, Modifier.weight(1f).fillMaxHeight())
                    Column(
                        Modifier.width(300.dp).fillMaxHeight().verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        PhotoEditorHeader(onCancel, busy)
                        error?.let { Text(it, color = CB.danger, fontSize = 13.sp) }
                        PhotoEditorControls(
                            busy = busy, ready = base != null, canReset = steps.isNotEmpty() || !crop.untouched,
                            takenOnGrindrAvailable = takenOnGrindrAvailable, stamp = stamp, onStamp = { stamp = it },
                            onFlip = { addStep(ImagePrep.EditStep.Flip) },
                            onRotate = { addStep(ImagePrep.EditStep.Rotate) },
                            onReset = {
                                steps = emptyList()
                                crop = ImagePrep.CropBox(0f, 0f, 1f, 1f)
                            },
                        )
                        PhotoSendButton(busy, base != null, send)
                    }
                }
            } else {
                Column(Modifier.fillMaxSize()) {
                    PhotoEditorHeader(onCancel, busy)
                    error?.let { Text(it, color = CB.danger, fontSize = 13.sp, modifier = Modifier.padding(vertical = 4.dp)) }
                    PhotoPreviewArea(shown, error, crop, stamp, { crop = it }, Modifier.fillMaxWidth().weight(1f))
                    Column(
                        Modifier.fillMaxWidth().heightIn(max = 260.dp).verticalScroll(rememberScrollState()).padding(top = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        PhotoEditorControls(
                            busy = busy, ready = base != null, canReset = steps.isNotEmpty() || !crop.untouched,
                            takenOnGrindrAvailable = takenOnGrindrAvailable, stamp = stamp, onStamp = { stamp = it },
                            onFlip = { addStep(ImagePrep.EditStep.Flip) },
                            onRotate = { addStep(ImagePrep.EditStep.Rotate) },
                            onReset = {
                                steps = emptyList()
                                crop = ImagePrep.CropBox(0f, 0f, 1f, 1f)
                            },
                        )
                    }
                    PhotoSendButton(busy, base != null, send)
                }
            }
        }
    }
}

@Composable
private fun PhotoEditorHeader(onCancel: () -> Unit, busy: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Add photo", color = CB.text, fontSize = 20.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
        OutlinedButton(onClick = onCancel, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
    }
}

@Composable
private fun PhotoPreviewArea(
    img: Bitmap?,
    error: String?,
    crop: ImagePrep.CropBox,
    stamp: Boolean,
    onCrop: (ImagePrep.CropBox) -> Unit,
    modifier: Modifier,
) {
    BoxWithConstraints(modifier, contentAlignment = Alignment.Center) {
        if (img == null) {
            if (error == null) CircularProgressIndicator(color = CB.blue)
        } else {
            val ratio = img.width.toFloat() / img.height.toFloat()
            val maxW = maxWidth.value
            val maxH = maxHeight.value
            val frameW = if (maxW / maxH > ratio) maxH * ratio else maxW
            val frameH = frameW / ratio
            PhotoCropFrame(
                bitmap = img,
                crop = crop,
                stamp = stamp,
                frameW = frameW.dp,
                frameH = frameH.dp,
                onCrop = onCrop,
            )
        }
    }
}

@Composable
private fun PhotoEditorControls(
    busy: Boolean,
    ready: Boolean,
    canReset: Boolean,
    takenOnGrindrAvailable: Boolean,
    stamp: Boolean,
    onStamp: (Boolean) -> Unit,
    onFlip: () -> Unit,
    onRotate: () -> Unit,
    onReset: () -> Unit,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
        OutlinedButton(onClick = onFlip, enabled = !busy && ready, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Flip") }
        OutlinedButton(onClick = onRotate, enabled = !busy && ready, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Rotate") }
    }
    OutlinedButton(onClick = onReset, enabled = !busy && canReset, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Reset edits") }
    if (takenOnGrindrAvailable) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.weight(1f)) {
                Text("Taken on Grindr watermark", color = CB.text, fontWeight = FontWeight.Bold)
                Text("Include the timestamp to certify the authenticity and recency of your photo", color = CB.muted, fontSize = 12.sp)
            }
            Switch(checked = stamp, onCheckedChange = onStamp, enabled = !busy)
        }
    }
}

@Composable
private fun PhotoSendButton(busy: Boolean, ready: Boolean, onSend: () -> Unit) {
    Button(
        onClick = onSend,
        enabled = !busy && ready,
        colors = ButtonDefaults.buttonColors(containerColor = CB.blue, contentColor = CB.ink),
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp).heightIn(min = 48.dp),
    ) {
        Text(if (busy) "Sending…" else "Send", fontWeight = FontWeight.Bold)
    }
}

/** The photo with the crop window drawn over it, and corner handles to resize it. */
@Composable
private fun PhotoCropFrame(
    bitmap: Bitmap,
    crop: ImagePrep.CropBox,
    stamp: Boolean,
    frameW: Dp,
    frameH: Dp,
    onCrop: (ImagePrep.CropBox) -> Unit,
) {
    var framePx by remember { mutableStateOf(IntSize.Zero) }
    val currentCrop by rememberUpdatedState(crop)
    val currentOnCrop by rememberUpdatedState(onCrop)
    Box(
        Modifier
            .size(frameW, frameH)
            .onSizeChanged { framePx = it }
            .clip(RoundedCornerShape(12.dp))
            .background(Color.Black),
    ) {
        Image(
            bitmap = bitmap.asImageBitmap(),
            contentDescription = "What is being added",
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
        Canvas(Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            if (w <= 0f || h <= 0f) return@Canvas
            val left = crop.x * w
            val top = crop.y * h
            val right = (crop.x + crop.w) * w
            val bottom = (crop.y + crop.h) * h
            val shade = Color.Black.copy(alpha = 0.5f)
            drawRect(shade, topLeft = Offset(0f, 0f), size = Size(w, top))
            drawRect(shade, topLeft = Offset(0f, bottom), size = Size(w, h - bottom))
            drawRect(shade, topLeft = Offset(0f, top), size = Size(left, bottom - top))
            drawRect(shade, topLeft = Offset(right, top), size = Size(w - right, bottom - top))
        }
        // Drag the window itself to move it.
        Box(
            Modifier
                .offset(x = frameW * crop.x, y = frameH * crop.y)
                .size(frameW * crop.w, frameH * crop.h)
                .border(3.dp, Color.White.copy(alpha = 0.6f), RoundedCornerShape(12.dp))
                .pointerInput(Unit) {
                    var from = currentCrop
                    detectDragGestures(
                        onDragStart = { from = currentCrop },
                        onDrag = { change, drag ->
                            change.consume()
                            val fw = framePx.width.toFloat().coerceAtLeast(1f)
                            val fh = framePx.height.toFloat().coerceAtLeast(1f)
                            currentOnCrop(movedCrop("move", from, drag.x / fw * 100f, drag.y / fh * 100f))
                        },
                    )
                },
        ) {
            if (stamp) {
                Box(
                    Modifier
                        .align(Alignment.BottomStart)
                        .padding(8.dp)
                        .background(Color.Black.copy(alpha = 0.65f), RoundedCornerShape(50))
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    Text("just now", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
        for (mode in listOf("nw", "ne", "sw", "se")) {
            val west = mode == "nw" || mode == "sw"
            val north = mode == "nw" || mode == "ne"
            val hx = if (west) crop.x else crop.x + crop.w
            val hy = if (north) crop.y else crop.y + crop.h
            Box(
                Modifier
                    .offset(x = frameW * hx - 18.dp, y = frameH * hy - 18.dp)
                    .size(36.dp)
                    .pointerInput(mode) {
                        var from = currentCrop
                        detectDragGestures(
                            onDragStart = { from = currentCrop },
                            onDrag = { change, drag ->
                                change.consume()
                                val fw = framePx.width.toFloat().coerceAtLeast(1f)
                                val fh = framePx.height.toFloat().coerceAtLeast(1f)
                                currentOnCrop(movedCrop(mode, from, drag.x / fw * 100f, drag.y / fh * 100f))
                            },
                        )
                    },
            ) {
                Canvas(Modifier.fillMaxSize()) {
                    val stroke = 2.dp.toPx()
                    val arm = 8.dp.toPx()
                    val corner = Offset(size.width / 2f, size.height / 2f)
                    val hx = if (west) 1f else -1f
                    val vy = if (north) 1f else -1f
                    drawLine(Color.White, corner, corner + Offset(arm * hx, 0f), stroke, cap = StrokeCap.Round)
                    drawLine(Color.White, corner, corner + Offset(0f, arm * vy), stroke, cap = StrokeCap.Round)
                }
            }
        }
    }
}

private fun clampPct(value: Float, low: Float, high: Float): Float = minOf(maxOf(value, low), high)

/** The crop window after a move (mode "move") or a corner drag ("nw", "ne", "sw", "se"). */
private fun movedCrop(mode: String, from: ImagePrep.CropBox, dx: Float, dy: Float): ImagePrep.CropBox {
    val minPct = 15f
    val x = from.x * 100f
    val y = from.y * 100f
    val w = from.w * 100f
    val h = from.h * 100f
    if (mode == "move") {
        return ImagePrep.CropBox(
            clampPct(x + dx, 0f, 100f - w) / 100f,
            clampPct(y + dy, 0f, 100f - h) / 100f,
            from.w,
            from.h,
        )
    }
    val west = mode == "nw" || mode == "sw"
    val north = mode == "nw" || mode == "ne"
    val right = x + w
    val bottom = y + h
    val nx = if (west) clampPct(x + dx, 0f, right - minPct) else x
    val ny = if (north) clampPct(y + dy, 0f, bottom - minPct) else y
    val nw = if (west) right - nx else clampPct(w + dx, minPct, 100f - nx)
    val nh = if (north) bottom - ny else clampPct(h + dy, minPct, 100f - ny)
    return ImagePrep.CropBox(nx / 100f, ny / 100f, nw / 100f, nh / 100f)
}

package app.castpanel.ui.screens

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.unit.dp
import app.castpanel.ui.CastPanelState
import app.castpanel.net.AmbientPhoto
import kotlinx.coroutines.delay

@Composable
fun AmbientPhotosScreen(state: CastPanelState, onBack: () -> Unit = {}) {
    val status by state.ambientStatus.collectAsState()
    val photos by state.ambientPhotos.collectAsState()
    val selected by state.ambientPhotosAlbum.collectAsState()
    val rotations by state.photoRotation.collectAsState()
    val thumbVersion by state.photoThumbVersion.collectAsState()
    val photoItemVersions by state.photoItemVersions.collectAsState()
    val error by state.ambientError.collectAsState()
    val undoDelete by state.ambientUndoDelete.collectAsState()
    var openedPhoto by remember { mutableStateOf<AmbientPhoto?>(null) }
    var photoLimit by remember(selected) { mutableIntStateOf(24) }
    var showDuration by remember { mutableIntStateOf(30) }
    var selectionMode by remember { mutableStateOf(false) }
    val selectedIds = remember { mutableStateListOf<String>() }
    var pendingResync by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        while (true) { state.refreshAmbient(); delay(10_000) }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        TextButton(onClick = onBack) { Text("← Settings") }
        Text(if (selected == null) "Photo albums" else "Album photos",
            style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(12.dp))
        if (selected == null) {
            status?.links.orEmpty().forEach { album ->
                Card(Modifier.fillMaxWidth().padding(bottom = 10.dp)
                    .clickable { state.loadAmbientAlbumPhotos(album.url) }) {
                    Column(Modifier.padding(12.dp)) {
                        val bmp by produceState<ImageBitmap?>(null, album.url, thumbVersion) {
                            value = state.ambientAlbumCover(album.url)
                        }
                        Box(Modifier.fillMaxWidth().height(150.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant),
                            contentAlignment = Alignment.Center) {
                            bmp?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
                            if (bmp == null) CircularProgressIndicator(Modifier.size(24.dp))
                        }
                        Text(album.name ?: album.title ?: "Album", style = MaterialTheme.typography.titleMedium)
                        Text("${album.count} photos", style = MaterialTheme.typography.bodySmall)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            TextButton(onClick = { pendingResync = album.url }) {
                                Text("Resync")
                            }
                        }
                    }
                }
            }
            if (status?.links.isNullOrEmpty()) Text("Add an album in Settings → Ambient slideshow.")
        } else {
            TextButton(onClick = { state.clearAmbientPhotoAlbum() }) { Text("← Albums") }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = {
                    selectionMode = !selectionMode
                    if (!selectionMode) selectedIds.clear()
                }) { Text(if (selectionMode) "Done" else "Select") }
            }
            if (photos.isEmpty()) Text("Loading photos…")
            photos.take(photoLimit).chunked(3).forEach { row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    row.forEach { photo ->
                        val rot = rotations["$selected|${photo.id}"] ?: 0
                        val photoKey = "$selected|${photo.id}"
                        val itemVersion = photoItemVersions[photoKey] ?: 0
                        val bmp by produceState<ImageBitmap?>(null, selected, photo.id, itemVersion) {
                            value = state.ambientPhotoThumbnail(selected!!, photo.id)
                        }
                        var menuOpen by remember(photo.id) { mutableStateOf(false) }
                        Box(Modifier.weight(1f).aspectRatio(1f).padding(bottom = 6.dp)
                            .clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceVariant)
                            .clickable {
                                if (selectionMode) {
                                    if (photo.id in selectedIds) selectedIds.remove(photo.id) else selectedIds.add(photo.id)
                                } else openedPhoto = photo
                            }, contentAlignment = Alignment.Center) {
                            bmp?.let { Image(it, null, Modifier.fillMaxSize().graphicsLayer { rotationZ = rot.toFloat() }, contentScale = ContentScale.Crop) }
                            if (selectionMode) {
                                Checkbox(checked = photo.id in selectedIds, onCheckedChange = {
                                    if (it) selectedIds.add(photo.id) else selectedIds.remove(photo.id)
                                }, modifier = Modifier.align(Alignment.TopStart))
                            }
                            if (!selectionMode) {
                                Box(Modifier.align(Alignment.TopEnd).padding(2.dp)) {
                                    IconButton(onClick = { menuOpen = true }, modifier = Modifier.size(28.dp)) {
                                        Icon(Icons.Filled.MoreVert, contentDescription = "Photo options", modifier = Modifier.size(18.dp))
                                    }
                                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                                        DropdownMenuItem(text = { Text("Rotate left") }, onClick = {
                                            state.rotateAmbientPhoto(selected!!, photo.id, -90)
                                            menuOpen = false
                                        })
                                        DropdownMenuItem(text = { Text("Rotate right") }, onClick = {
                                            state.rotateAmbientPhoto(selected!!, photo.id, 90)
                                            menuOpen = false
                                        })
                                        DropdownMenuItem(text = { Text("Delete") }, onClick = {
                                            state.deleteAmbientPhoto(selected!!, photo.id)
                                            menuOpen = false
                                        })
                                    }
                                }
                            }
                        }
                    }
                    repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
            if (photos.size > photoLimit) {
                TextButton(onClick = { photoLimit += 24 }) { Text("Load more photos") }
            }
            undoDelete?.let {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = { state.undoAmbientDelete() }) { Text("Undo delete (${it.photos.size})") }
                }
            }
            if (selectionMode && selectedIds.isNotEmpty()) {
                Button(onClick = {
                    val ids = selectedIds.toList()
                    state.deleteAmbientPhotos(selected!!, ids)
                    selectedIds.clear()
                    selectionMode = false
                }) { Text("Delete ${selectedIds.size}") }
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }

    pendingResync?.let { url ->
        AlertDialog(
            onDismissRequest = { pendingResync = null },
            title = { Text("Resync album?") },
            text = { Text("Re-download and re-index all photos in this album. This may take a while.") },
            confirmButton = {
                TextButton(onClick = {
                    state.resyncAmbientAlbum(url)
                    pendingResync = null
                }) { Text("Resync") }
            },
            dismissButton = {
                TextButton(onClick = { pendingResync = null }) { Text("Cancel") }
            },
        )
    }

    openedPhoto?.let { photo ->
        val album = selected ?: return@let
        val imageFocusRequester = remember(photo.id) { FocusRequester() }
        val rot = rotations["$album|${photo.id}"] ?: 0
        val photoKey = "$album|${photo.id}"
        val itemVersion = photoItemVersions[photoKey] ?: 0
        val bmp by produceState<ImageBitmap?>(null, album, photo.id, itemVersion) {
            value = state.ambientPhotoOriginal(album, photo.id)
        }
        val currentIndex = photos.indexOfFirst { it.id == photo.id }.coerceAtLeast(0)
        LaunchedEffect(photo.id, bmp) {
            if (bmp != null) imageFocusRequester.requestFocus()
        }
        fun showRelative(delta: Int) {
            val next = (currentIndex + delta).coerceIn(0, photos.lastIndex.coerceAtLeast(0))
            if (photos.isNotEmpty()) openedPhoto = photos[next]
        }
        Dialog(onDismissRequest = { openedPhoto = null }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Column(Modifier.fillMaxSize().navigationBarsPadding().imePadding()
                .background(MaterialTheme.colorScheme.surface).padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                if (bmp == null) {
                    CircularProgressIndicator(Modifier.weight(1f).wrapContentSize())
                } else {
                    Image(bmp!!, "Selected photo", Modifier.weight(1f).fillMaxWidth()
                        .graphicsLayer { rotationZ = rot.toFloat() }
                        .onPreviewKeyEvent { event ->
                            if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                            when (event.key) {
                                Key.DirectionLeft -> { showRelative(-1); true }
                                Key.DirectionRight -> { showRelative(1); true }
                                else -> false
                            }
                        }
                        .focusRequester(imageFocusRequester)
                        .focusable()
                        .pointerInput(currentIndex, photos.size) {
                            var total = 0f
                            detectHorizontalDragGestures(
                                onHorizontalDrag = { _, drag -> total += drag },
                                onDragEnd = {
                                    if (total > 90f) showRelative(-1)
                                    else if (total < -90f) showRelative(1)
                                    total = 0f
                                },
                            )
                        }, contentScale = ContentScale.Fit)
                }
                Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                    TextButton(onClick = { showRelative(-1) }, enabled = currentIndex > 0) { Text("← Previous") }
                    Text("${currentIndex + 1} / ${photos.size}", modifier = Modifier.align(Alignment.CenterVertically))
                    TextButton(onClick = { showRelative(1) }, enabled = currentIndex < photos.lastIndex) { Text("Next →") }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(20.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { state.rotateAmbientPhoto(album, photo.id, -90) }) { Text("↶ Left") }
                    TextButton(onClick = { state.rotateAmbientPhoto(album, photo.id, 90) }) { Text("Right ↷") }
                    TextButton(onClick = { openedPhoto = null }) { Text("Done") }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = {
                        showDuration = when (showDuration) { 15 -> 30; 30 -> 60; 60 -> 120; else -> 15 }
                    }) { Text("Duration: ${showDuration}s") }
                    Button(onClick = { state.showAmbientPhoto(album, photo.id, showDuration) }) {
                        Text("Show on TV")
                    }
                    TextButton(onClick = { state.deleteAmbientPhoto(album, photo.id); openedPhoto = null }) {
                        Text("Delete", color = MaterialTheme.colorScheme.error)
                    }
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall) }
                Text("Rotation previews immediately and syncs to the Pi after 2.5 seconds.", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

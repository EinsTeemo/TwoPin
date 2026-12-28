package app.twopin.duo

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.itemsIndexed
import androidx.compose.foundation.lazy.staggeredgrid.rememberLazyStaggeredGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The profile photo, or a circle with the first letter of the name. */
@Composable
fun Avatar(name: String, mine: Boolean, size: Int, face: String?) {
    Box(
        Modifier.size(size.dp).clip(CircleShape).background(if (mine) Color(0xFF5865F2) else Color(0xFF0B7A75)).clearAndSetSemantics {},
        Alignment.Center,
    ) {
        if (face == null) {
            Text(name.trim().take(1).uppercase(), color = Color.White, fontSize = (size * 0.45f).sp, fontWeight = FontWeight.SemiBold)
        } else {
            AsyncImage(Files.of(face), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        }
    }
}

/** A photo or GIF inside the space given by [modifier]. */
@Composable
fun Picture(media: Media, modifier: Modifier, file: Int = Message.HERE, whole: Boolean = false) {
    var failed by remember(media) { mutableStateOf(false) }
    Box(modifier, Alignment.Center) {
        when {
            file == Message.LOADING -> CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 3.dp)
            file == Message.GONE || failed -> Text(
                if (media.gif) "GIF not available" else "Photo not available", Modifier.padding(8.dp),
                style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center,
            )
            else -> AsyncImage(
                media.url ?: Files.of(media.id!!), if (media.gif) "GIF" else "Photo", Modifier.fillMaxSize(),
                contentScale = if (whole) ContentScale.Fit else ContentScale.Crop, onError = { failed = true },
            )
        }
    }
}

/** The size in the chat: up to 240 x 300. Very long pictures are cropped. */
fun Modifier.preview(media: Media): Modifier {
    val ratio = (media.w.toFloat() / media.h).coerceIn(0.4f, 3f)
    return if (ratio > 0.8f) size(240.dp, (240 / ratio).dp) else size((300 * ratio).dp, 300.dp)
}

/** One photo or GIF on the whole screen. Two fingers or a double tap zoom. */
@Composable
fun Viewer(media: Media, close: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var note by remember { mutableStateOf<String?>(null) }
    var zoom by remember { mutableFloatStateOf(1f) }
    var shift by remember { mutableStateOf(Offset.Zero) }

    fun save() {
        scope.launch {
            note = try {
                Files.saveToAlbum(context, media)
                "Saved to your photos"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                "Could not save"
            }
        }
    }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { if (it) save() else note = "Saving is not allowed" }
    LaunchedEffect(note) {
        delay(2500)
        note = null
    }
    BackHandler(onBack = close)
    BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black)) {
        val w = constraints.maxWidth
        val h = constraints.maxHeight
        fun move(to: Offset) {
            val x = w * (zoom - 1) / 2
            val y = h * (zoom - 1) / 2
            shift = Offset(to.x.coerceIn(-x, x), to.y.coerceIn(-y, y))
        }
        Picture(
            media,
            Modifier.fillMaxSize()
                .pointerInput(w, h) {
                    detectTransformGestures { center, pan, change, _ ->
                        val before = zoom
                        zoom = (zoom * change).coerceIn(1f, 6f)
                        val from = center - Offset(w / 2f, h / 2f)
                        move((shift - from) * (zoom / before) + from + pan)
                    }
                }
                .pointerInput(w, h) {
                    detectTapGestures(onDoubleTap = { at ->
                        val from = at - Offset(w / 2f, h / 2f)
                        if (zoom > 1f) {
                            zoom = 1f
                            shift = Offset.Zero
                        } else {
                            zoom = 2.5f
                            move(from * -1.5f)
                        }
                    })
                }
                .graphicsLayer {
                    scaleX = zoom
                    scaleY = zoom
                    translationX = shift.x
                    translationY = shift.y
                },
            whole = true,
        )
        Row(Modifier.fillMaxWidth().safeDrawingPadding().padding(8.dp), Arrangement.SpaceBetween) {
            val button = Modifier.background(Color.Black.copy(alpha = 0.5f), CircleShape)
            IconButton(close, button) { Icon(painterResource(R.drawable.ic_close), "Close", tint = Color.White) }
            if (media.id != null) {
                IconButton({
                    val permission = Manifest.permission.WRITE_EXTERNAL_STORAGE
                    if (Build.VERSION.SDK_INT < 29 && context.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) ask.launch(permission)
                    else save()
                }, button) { Icon(painterResource(R.drawable.ic_save), "Save to photos", tint = Color.White) }
            }
        }
        note?.let {
            Text(
                it, Modifier.align(Alignment.BottomCenter).safeDrawingPadding().padding(24.dp)
                    .background(Color(0xE6313338), RoundedCornerShape(20.dp)).padding(horizontal = 18.dp, vertical = 10.dp),
                Color.White,
            )
        }
    }
}

/** What both people have pinned. A tap leads to the message. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PinnedSheet(messages: List<Message>, name: (Message) -> String, look: Look, jump: (Message) -> Unit, close: () -> Unit) {
    val context = LocalContext.current
    ModalBottomSheet(close, containerColor = look.back, contentColor = look.text) {
        Text("Pinned messages", Modifier.padding(horizontal = 20.dp), look.strong, style = MaterialTheme.typography.titleMedium)
        if (messages.isEmpty()) {
            Text("Hold a message and choose Pin. Pinned messages appear here on both phones.", Modifier.padding(20.dp), look.soft)
        }
        LazyColumn(Modifier.padding(top = 8.dp)) {
            items(messages, { it.id }) { m ->
                Row(
                    Modifier.fillMaxWidth().clickable { jump(m) }.padding(start = 20.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                    Arrangement.spacedBy(12.dp), Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        val time = DateUtils.formatDateTime(context, m.time * 1000, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_MONTH)
                        Text("${name(m)} · $time", color = look.soft, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(m.text.ifBlank { if (m.media?.gif == true) "GIF" else "Photo" }, color = look.text, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    }
                    m.media?.let { Picture(it, Modifier.size(48.dp).clip(RoundedCornerShape(6.dp)).background(look.field).clearAndSetSemantics {}, m.file) }
                    IconButton({ runCatching { Chat.pin(m, false) } }) { Icon(painterResource(R.drawable.ic_close), "Unpin", Modifier.size(20.dp), look.soft) }
                }
                HorizontalDivider(Modifier.padding(horizontal = 20.dp), color = look.line)
            }
        }
    }
}

/** Search on KLIPY. Its rules ask for the wording of the search field and the "Powered by" line. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GifSheet(savedKey: String?, look: Look, send: (Media) -> Unit, close: () -> Unit) {
    var changing by rememberSaveable { mutableStateOf(false) }
    ModalBottomSheet(close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = look.back, contentColor = look.text) {
        Column(Modifier.fillMaxSize().imePadding().padding(horizontal = 16.dp), Arrangement.spacedBy(12.dp)) {
            if (savedKey == null || changing) GifKey(look) { changing = false } else GifSearch(savedKey, look, send) { changing = true }
        }
    }
}

@Composable
private fun GifKey(look: Look, done: () -> Unit) {
    val links = LocalUriHandler.current
    var key by rememberSaveable { mutableStateOf("") }
    var problem by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    Text("Set up GIFs", color = look.strong, style = MaterialTheme.typography.titleMedium)
    Text(
        "The GIF search comes from KLIPY and needs a free key. Create one in KLIPY's Partner Panel and paste it here. The other phone gets it by itself.\n\n" +
            "KLIPY sees your searches and the internet address of both phones when a GIF is shown, but not your chat.",
    )
    TextButton({ runCatching { links.openUri("https://partner.klipy.com/api-keys") } }) { Text("Open the Partner Panel") }
    OutlinedTextField(
        key, { key = it; problem = null }, Modifier.fillMaxWidth(), label = { Text("KLIPY key") }, singleLine = true,
        keyboardOptions = KeyboardOptions(KeyboardCapitalization.None, autoCorrectEnabled = false),
    )
    problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    Button(
        {
            busy = true
            scope.launch {
                try {
                    Klipy.search(key.trim(), "", 1)
                    Chat.setGifKey(key)
                    done()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    problem = if (e is Klipy.WrongKey) "KLIPY did not accept this key." else "KLIPY could not be reached."
                }
                busy = false
            }
        },
        enabled = key.isNotBlank() && !busy,
    ) { Text(if (busy) "Checking…" else "Save") }
}

@Composable
private fun GifSearch(key: String, look: Look, send: (Media) -> Unit, changeKey: () -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    val gifs = remember { mutableStateListOf<Klipy.Gif>() }
    var page by remember { mutableIntStateOf(1) }
    var more by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    var wrongKey by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(true) }
    val grid = rememberLazyStaggeredGridState()

    suspend fun load(number: Int) {
        loading = true
        problem = null
        try {
            val result = Klipy.search(key, query, number)
            if (number == 1) {
                gifs.clear()
                grid.scrollToItem(0)
            }
            gifs += result.gifs
            page = number
            more = result.more
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            wrongKey = e is Klipy.WrongKey
            problem = if (e is Klipy.WrongKey || e.message?.startsWith("Too many") == true) e.message else "KLIPY could not be reached."
            more = false
        }
        loading = false
    }
    LaunchedEffect(query) {
        if (query.isNotEmpty()) delay(500) // not for every letter
        load(1)
    }
    val end by remember { derivedStateOf { more && !loading && (grid.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0) >= gifs.size - 8 } }
    LaunchedEffect(end) { if (end) load(page + 1) }

    OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), placeholder = { Text("Search KLIPY") }, singleLine = true, shape = RoundedCornerShape(26.dp))
    problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    if (wrongKey) TextButton(changeKey) { Text("Change the key") }
    Box(Modifier.fillMaxWidth()) {
        LazyVerticalStaggeredGrid(
            StaggeredGridCells.Adaptive(150.dp), Modifier.fillMaxSize(), grid,
            verticalItemSpacing = 6.dp, horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            itemsIndexed(gifs) { _, gif ->
                Picture(
                    gif.small,
                    Modifier.fillMaxWidth().aspectRatio((gif.small.w.toFloat() / gif.small.h).coerceIn(0.4f, 3f)).clip(RoundedCornerShape(8.dp))
                        .background(look.field).clickable(onClickLabel = "Send") { send(gif.large) },
                )
            }
        }
        if (loading && gifs.isEmpty()) CircularProgressIndicator(Modifier.align(Alignment.TopCenter).padding(40.dp))
        if (!loading && gifs.isEmpty() && problem == null) Text("Nothing found", Modifier.align(Alignment.TopCenter).padding(40.dp), look.soft)
        Text(
            "Powered by KLIPY",
            Modifier.align(Alignment.BottomCenter).padding(bottom = 10.dp).background(look.back, CircleShape).padding(horizontal = 12.dp, vertical = 5.dp),
            look.soft, style = MaterialTheme.typography.labelMedium,
        )
    }
}

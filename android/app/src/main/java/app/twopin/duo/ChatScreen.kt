package app.twopin.duo

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.content.consume
import androidx.compose.foundation.content.contentReceiver
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ChatScreen(close: () -> Unit) {
    val context = LocalContext.current
    val chat by Chat.state.collectAsState()
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val text = rememberTextFieldState()
    val drafts = Chat.drafts
    var preparing by remember { mutableStateOf(false) }
    var open by remember { mutableStateOf<Media?>(null) }
    var showPins by rememberSaveable { mutableStateOf(false) }
    var showGifs by rememberSaveable { mutableStateOf(false) }
    var flash by remember { mutableStateOf<String?>(null) }
    var fresh by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }

    BackHandler(onBack = close)
    LifecycleResumeEffect(Unit) {
        Chat.visible = true
        onPauseOrDispose { Chat.visible = false }
    }
    val askNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(Unit) {
        val permission = Manifest.permission.POST_NOTIFICATIONS
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
            askNotifications.launch(permission)
        }
    }

    val messages = chat.shown
    val heights = remember { HashMap<String, Int>() }
    // More than half a screen above the newest message.
    val away by remember {
        derivedStateOf {
            val below = Chat.state.value.shown.takeLast(list.firstVisibleItemIndex).sumOf { heights[it.id] ?: 100 }
            below + list.firstVisibleItemScrollOffset > list.layoutInfo.viewportSize.height / 2
        }
    }
    // Decided only when the user scrolls, as new messages also push the visible ones up.
    var reading by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) { snapshotFlow { list.isScrollInProgress }.drop(1).collect { if (!it) reading = away } }
    // Follows new messages, but not while older ones are being read.
    var last by remember { mutableStateOf(messages.lastOrNull()?.id) }
    LaunchedEffect(messages.lastOrNull()?.id) {
        val m = messages.lastOrNull()
        if (m == null || m.id == last) return@LaunchedEffect
        last = m.id
        if (m.mine || !reading && !list.isScrollInProgress) {
            list.scrollToItem(0)
            reading = false
        } else fresh = true
    }
    LaunchedEffect(reading) { if (!reading) fresh = false }
    LaunchedEffect(Unit) { snapshotFlow { text.text.toString() }.drop(1).collect { problem = null } }

    fun jump(m: Message) {
        val at = messages.lastIndex - messages.indexOfFirst { it.id == m.id }
        if (at > messages.lastIndex) return
        scope.launch {
            list.scrollToItem(at, -list.layoutInfo.viewportSize.height / 3)
            reading = away
            flash = m.id
            delay(1500)
            flash = null
        }
    }

    fun addDrafts(uris: List<Uri>) {
        if (uris.isEmpty()) return
        preparing = true
        problem = null
        scope.launch {
            for (uri in uris) {
                if (drafts.size >= Chat.MAX_DRAFTS) {
                    problem = "Up to ${Chat.MAX_DRAFTS} photos at a time."
                    break
                }
                try {
                    drafts += Files.prepare(context, uri)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    problem = if (e is IllegalArgumentException) e.message else "This photo cannot be opened."
                }
            }
            preparing = false
        }
    }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(Chat.MAX_DRAFTS), ::addDrafts)

    fun send(media: List<Media>, words: String): Boolean {
        try {
            if (Chat.send(words, media)) return true
            problem = "This message is too long."
        } catch (e: Exception) {
            problem = "Could not store the message on this phone."
        }
        return false
    }

    val look = if (isSystemInDarkTheme()) Look.dark else Look.light
    val peer = chat.peer ?: "Other phone"
    val me = Store.state.collectAsState().value.name

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().background(look.back).safeDrawingPadding().imePadding()) {
            Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = 4.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(close) { Icon(painterResource(R.drawable.ic_back), "Back", tint = look.strong) }
                Avatar(peer, false, 32, chat.face(false))
                Text(
                    peer, Modifier.weight(1f).padding(start = 12.dp), look.strong, style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                IconButton({ focus.clearFocus(); showPins = true }) { Icon(painterResource(R.drawable.ic_pin), "Pinned messages", tint = look.soft) }
            }
            HorizontalDivider(color = look.line)
            Box(Modifier.fillMaxWidth().weight(1f)) {
                if (messages.isEmpty()) {
                    Column(
                        Modifier.align(Alignment.Center).padding(32.dp), Arrangement.spacedBy(12.dp), Alignment.CenterHorizontally,
                    ) {
                        Avatar(peer, false, 72, chat.face(false))
                        Text(
                            "This is the start of your chat with $peer. It is end-to-end encrypted and stored only on your two phones.",
                            color = look.soft, textAlign = TextAlign.Center,
                        )
                    }
                }
                LazyColumn(
                    Modifier.fillMaxSize(), list, PaddingValues(vertical = 12.dp), reverseLayout = true, verticalArrangement = Arrangement.Bottom,
                ) {
                    items(messages.size, { messages[messages.lastIndex - it].id }) {
                        val i = messages.lastIndex - it
                        // One column, as the reversed list would put the date below its message.
                        val m = messages[i]
                        Column(Modifier.onSizeChanged { heights[m.id] = it.height }.background(if (m.id == flash) MaterialTheme.colorScheme.primary.copy(alpha = 0.18f) else Color.Transparent)) {
                            Entry(messages, i, if (m.mine) me else peer, chat.face(m.mine), chat.pinned.any { it.id == m.id }, look) {
                                focus.clearFocus()
                                open = it
                            }
                        }
                    }
                }
                if (reading) {
                    FilledIconButton(
                        {
                            scope.launch {
                                list.scrollToItem(0)
                                reading = false
                            }
                        }, Modifier.align(Alignment.BottomEnd).padding(16.dp).size(44.dp),
                        colors = if (fresh) IconButtonDefaults.filledIconButtonColors()
                        else IconButtonDefaults.filledIconButtonColors(containerColor = look.field, contentColor = look.strong),
                    ) { Icon(painterResource(R.drawable.ic_down), if (fresh) "New messages below" else "Back to the newest message", Modifier.size(22.dp)) }
                }
            }
            (problem ?: chat.problem)?.let {
                Text(it, Modifier.padding(horizontal = 16.dp, vertical = 4.dp), color = MaterialTheme.colorScheme.error)
            }
            if (chat.keys.session == null) {
                Text(
                    "Waiting for the other phone. Open the new TwoPin version there once, so that both can agree on their keys.",
                    Modifier.padding(horizontal = 16.dp, vertical = 4.dp), color = look.soft,
                )
            }
            if (drafts.isNotEmpty() || preparing) {
                LazyRow(
                    Modifier.fillMaxWidth().padding(top = 6.dp), contentPadding = PaddingValues(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
                ) {
                    items(drafts, { it.id!! }) { m ->
                        Box {
                            Picture(m, Modifier.padding(top = 6.dp, end = 6.dp).size(72.dp).clip(RoundedCornerShape(8.dp)).background(look.field))
                            FilledIconButton(
                                { drafts.remove(m); Files.delete(m.id!!) }, Modifier.align(Alignment.TopEnd).size(26.dp),
                                colors = IconButtonDefaults.filledIconButtonColors(containerColor = look.strong, contentColor = look.back),
                            ) { Icon(painterResource(R.drawable.ic_close), "Remove", Modifier.size(14.dp)) }
                        }
                    }
                    if (preparing) item { CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 3.dp) }
                }
            }
            Row(
                Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Bottom,
            ) {
                FilledIconButton(
                    { pick.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                    Modifier.padding(bottom = 6.dp).size(44.dp), enabled = !preparing,
                    colors = IconButtonDefaults.filledIconButtonColors(look.field, look.strong, look.field, look.soft),
                ) { Icon(painterResource(R.drawable.ic_add), "Add photos") }
                TextField(
                    // Also takes GIFs and pictures from the keyboard.
                    text, Modifier.weight(1f).contentReceiver { content ->
                        val uris = mutableListOf<Uri>()
                        val rest = content.consume { item -> item.uri?.also { uris += it } != null }
                        addDrafts(uris)
                        rest
                    },
                    placeholder = { Text("Message $peer", maxLines = 1, overflow = TextOverflow.Ellipsis) }, lineLimits = TextFieldLineLimits.MultiLine(1, 5),
                    trailingIcon = {
                        TextButton({ focus.clearFocus(); showGifs = true }) { Text("GIF", color = look.soft, fontWeight = FontWeight.Bold) }
                    },
                    shape = RoundedCornerShape(26.dp),
                    colors = TextFieldDefaults.colors(
                        focusedTextColor = look.strong, unfocusedTextColor = look.strong,
                        focusedContainerColor = look.field, unfocusedContainerColor = look.field,
                        focusedPlaceholderColor = look.soft, unfocusedPlaceholderColor = look.soft,
                        focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent,
                    ),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                )
                FilledIconButton(
                    {
                        if (send(drafts.toList(), text.text.toString())) {
                            text.clearText()
                            drafts.clear()
                        }
                    },
                    Modifier.padding(bottom = 4.dp).size(48.dp), enabled = (text.text.isNotBlank() || drafts.isNotEmpty()) && !preparing,
                    colors = IconButtonDefaults.filledIconButtonColors(disabledContainerColor = look.field, disabledContentColor = look.soft),
                ) { Icon(painterResource(R.drawable.ic_send), "Send") }
            }
        }
        open?.let { Viewer(it) { open = null } }
    }
    if (showPins) {
        PinnedSheet(chat.pinned, { if (it.mine) me else peer }, look, { showPins = false; jump(it) }) { showPins = false }
    }
    if (showGifs) {
        GifSheet(chat.gifKey, look, { if (send(listOf(it), "")) showGifs = false }) { showGifs = false }
    }
}

class Look(val back: Color, val field: Color, val line: Color, val strong: Color, val text: Color, val soft: Color) {
    companion object {
        val dark = Look(Color(0xFF313338), Color(0xFF3F4248), Color(0xFF26282C), Color(0xFFF2F3F5), Color(0xFFDBDEE1), Color(0xFFA5ABB3))
        val light = Look(Color.White, Color(0xFFEBEDEF), Color(0xFFE1E3E6), Color(0xFF060607), Color(0xFF2E3338), Color(0xFF5C5E66))
    }
}

/** Messages of one person within five minutes share one avatar, name and time. */
@Composable
private fun Entry(all: List<Message>, i: Int, name: String, face: String?, pinned: Boolean, look: Look, open: (Media) -> Unit) {
    val context = LocalContext.current
    fun day(m: Message) = Instant.ofEpochSecond(m.time).atZone(ZoneId.systemDefault()).toLocalDate()
    fun newDay(k: Int) = k == 0 || day(all[k]) != day(all[k - 1])
    fun starts(k: Int) = newDay(k) || all[k].mine != all[k - 1].mine || all[k].time - all[k - 1].time > 300

    val m = all[i]
    if (newDay(i)) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            HorizontalDivider(Modifier.weight(1f), color = look.line)
            Text(
                DateUtils.formatDateTime(context, m.time * 1000, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_YEAR),
                Modifier.padding(horizontal = 8.dp), look.soft, style = MaterialTheme.typography.labelSmall,
            )
            HorizontalDivider(Modifier.weight(1f), color = look.line)
        }
    }
    val starts = starts(i)
    var menu by remember { mutableStateOf(false) }
    val hold = { menu = true }
    Row(
        Modifier.fillMaxWidth().background(if (menu) MaterialTheme.colorScheme.primary.copy(alpha = 0.18f) else Color.Transparent)
            .combinedClickable(null, null, onLongClickLabel = "Options", onLongClick = hold) {}
            .padding(start = 16.dp, end = 16.dp, top = if (starts) 16.dp else 3.dp),
    ) {
        if (starts) Avatar(name, m.mine, 40, face) else Spacer(Modifier.width(40.dp))
        Column(Modifier.padding(start = 12.dp)) {
            if (starts) {
                Row {
                    Text(
                        name, Modifier.weight(1f, fill = false).alignByBaseline(), look.strong, fontWeight = FontWeight.SemiBold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    val time = DateUtils.formatDateTime(context, m.time * 1000, DateUtils.FORMAT_SHOW_TIME)
                    Text(
                        if (m.mine) "$time · ${m.status}" else time, Modifier.padding(start = 8.dp).alignByBaseline(), look.soft,
                        style = MaterialTheme.typography.labelSmall, maxLines = 1,
                    )
                }
            }
            Box {
                Column {
                    if (m.text.isNotEmpty()) Text(m.text, color = look.text)
                    m.media?.let {
                        Picture(
                            it,
                            Modifier.padding(vertical = 3.dp).preview(it).clip(RoundedCornerShape(8.dp)).background(look.field)
                                .combinedClickable(
                                    onClickLabel = "Enlarge", onLongClickLabel = "Options", onLongClick = hold,
                                    onClick = { if (m.file == Message.HERE) open(it) },
                                ),
                            m.file,
                        )
                    }
                }
                // In the gap beside the message, so that the text does not move.
                if (pinned) {
                    Icon(painterResource(R.drawable.ic_pinned), "Pinned", Modifier.offset((-14).dp, 5.dp).size(13.dp), MaterialTheme.colorScheme.primary)
                }
            }
            Box {
                DropdownMenu(menu, { menu = false }) {
                    if (m.text.isNotEmpty()) {
                        DropdownMenuItem({ Text("Copy") }, {
                            menu = false
                            context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Message", m.text))
                        })
                    }
                    DropdownMenuItem({ Text(if (pinned) "Unpin" else "Pin") }, {
                        menu = false
                        runCatching { Chat.pin(m, !pinned) }
                    })
                }
            }
            // Shown on its own only where it differs from the line above the group.
            if (m.mine && !starts && m.status != all[(i downTo 0).first(::starts)].status) {
                Text(m.status, color = look.soft, style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

private val Message.status get() = if (delivered) "Delivered" else if (epoch != null) "Sent" else "Waiting to send"

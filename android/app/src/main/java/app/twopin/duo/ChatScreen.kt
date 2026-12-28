package app.twopin.duo

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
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

@Composable
fun ChatScreen(close: () -> Unit) {
    val context = LocalContext.current
    val chat by Chat.state.collectAsState()
    val list = rememberLazyListState()
    var text by rememberSaveable { mutableStateOf("") }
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
    LaunchedEffect(chat.messages.size) { list.scrollToItem(0) }

    val look = if (isSystemInDarkTheme()) Look.dark else Look.light
    val peer = chat.peer ?: "Other phone"
    val me = Store.state.collectAsState().value.name

    Column(Modifier.fillMaxSize().background(look.back).safeDrawingPadding().imePadding()) {
        Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 16.dp, top = 4.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(close) { Icon(painterResource(R.drawable.ic_back), "Back", tint = look.strong) }
            Avatar(peer, false, 32)
            Text(
                peer, Modifier.weight(1f).padding(start = 12.dp), look.strong, style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        HorizontalDivider(color = look.line)
        Box(Modifier.fillMaxWidth().weight(1f)) {
            if (chat.messages.isEmpty()) {
                Column(
                    Modifier.align(Alignment.Center).padding(32.dp), Arrangement.spacedBy(12.dp), Alignment.CenterHorizontally,
                ) {
                    Avatar(peer, false, 72)
                    Text(
                        "This is the start of your chat with $peer. It is end-to-end encrypted and stored only on your two phones.",
                        color = look.soft, textAlign = TextAlign.Center,
                    )
                }
            }
            val messages = chat.messages
            LazyColumn(
                Modifier.fillMaxSize(), list, PaddingValues(vertical = 12.dp), reverseLayout = true, verticalArrangement = Arrangement.Bottom,
            ) {
                items(messages.size, { messages[messages.lastIndex - it].id }) {
                    val i = messages.lastIndex - it
                    // One column, as the reversed list would put the date below its message.
                    Column { Entry(messages, i, if (messages[i].mine) me else peer, look) }
                }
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
        Row(
            Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Bottom,
        ) {
            TextField(
                text, { text = it; problem = null }, Modifier.weight(1f),
                placeholder = { Text("Message $peer", maxLines = 1, overflow = TextOverflow.Ellipsis) }, maxLines = 5,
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
                    try {
                        if (Chat.send(text)) text = "" else problem = "This message is too long."
                    } catch (e: Exception) {
                        problem = "Could not store the message on this phone."
                    }
                },
                Modifier.padding(bottom = 4.dp).size(48.dp), enabled = text.isNotBlank(),
                colors = IconButtonDefaults.filledIconButtonColors(disabledContainerColor = look.field, disabledContentColor = look.soft),
            ) { Icon(painterResource(R.drawable.ic_send), "Send") }
        }
    }
}

private class Look(val back: Color, val field: Color, val line: Color, val strong: Color, val text: Color, val soft: Color) {
    companion object {
        val dark = Look(Color(0xFF313338), Color(0xFF3F4248), Color(0xFF26282C), Color(0xFFF2F3F5), Color(0xFFDBDEE1), Color(0xFFA5ABB3))
        val light = Look(Color.White, Color(0xFFEBEDEF), Color(0xFFE1E3E6), Color(0xFF060607), Color(0xFF2E3338), Color(0xFF5C5E66))
    }
}

@Composable
private fun Avatar(name: String, mine: Boolean, size: Int) {
    Box(
        Modifier.size(size.dp).background(if (mine) Color(0xFF5865F2) else Color(0xFF0B7A75), CircleShape).clearAndSetSemantics {},
        Alignment.Center,
    ) {
        Text(name.trim().take(1).uppercase(), color = Color.White, fontSize = (size * 0.45f).sp, fontWeight = FontWeight.SemiBold)
    }
}

/** Messages of one person within five minutes share one avatar, name and time. */
@Composable
private fun Entry(all: List<Message>, i: Int, name: String, look: Look) {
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
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = if (starts) 16.dp else 3.dp)) {
        if (starts) Avatar(name, m.mine, 40) else Spacer(Modifier.width(40.dp))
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
            SelectionContainer { Text(m.text, color = look.text) }
            // Shown on its own only where it differs from the line above the group.
            if (m.mine && !starts && m.status != all[(i downTo 0).first(::starts)].status) {
                Text(m.status, color = look.soft, style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

private val Message.status get() = if (delivered) "Delivered" else if (epoch != null) "Sent" else "Waiting to send"

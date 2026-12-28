package app.twopin.duo

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect

@Composable
fun ChatScreen(close: () -> Unit) {
    val context = LocalContext.current
    val chat by Chat.state.collectAsState()
    val list = rememberLazyListState()
    var text by rememberSaveable { mutableStateOf("") }
    var problem by remember { mutableStateOf<String?>(null) }
    var confirmDelete by rememberSaveable { mutableStateOf(false) }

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

    Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(close) { Text("Back") }
            Text("Messages", Modifier.weight(1f).padding(start = 4.dp), style = MaterialTheme.typography.titleLarge)
            if (chat.messages.isNotEmpty()) TextButton({ confirmDelete = true }) { Text("Delete all") }
        }
        Box(Modifier.fillMaxWidth().weight(1f)) {
            if (chat.messages.isEmpty()) {
                Text(
                    "No messages yet. They are end-to-end encrypted and stored only on your two phones.",
                    Modifier.align(Alignment.Center).padding(32.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            LazyColumn(
                Modifier.fillMaxSize(), list, PaddingValues(horizontal = 16.dp, vertical = 8.dp), reverseLayout = true,
                verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.Bottom),
            ) {
                items(chat.messages.asReversed(), key = { it.id }) { Bubble(it) }
            }
        }
        (problem ?: chat.problem)?.let {
            Text(it, Modifier.padding(horizontal = 16.dp, vertical = 4.dp), color = MaterialTheme.colorScheme.error)
        }
        if (chat.keys.session == null) {
            Text(
                "Waiting for the other phone. Open the new TwoPin version there once, so that both can agree on their keys.",
                Modifier.padding(horizontal = 16.dp, vertical = 4.dp), color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Row(
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 12.dp, top = 6.dp, bottom = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Bottom,
        ) {
            OutlinedTextField(
                text, { text = it; problem = null }, Modifier.weight(1f), placeholder = { Text("Message") }, maxLines = 5,
                shape = RoundedCornerShape(24.dp),
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
            )
            Button(
                {
                    try {
                        if (Chat.send(text)) text = "" else problem = "This message is too long."
                    } catch (e: Exception) {
                        problem = "Could not store the message on this phone."
                    }
                },
                Modifier.padding(bottom = 4.dp), enabled = text.isNotBlank(),
            ) { Text("Send") }
        }
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete all messages?") },
            text = { Text("They are deleted on this phone only. Messages that were not sent yet are lost.") },
            confirmButton = { TextButton({ Chat.deleteAll(); confirmDelete = false }) { Text("Delete") } },
            dismissButton = { TextButton({ confirmDelete = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun Bubble(m: Message) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth(), horizontalAlignment = if (m.mine) Alignment.End else Alignment.Start) {
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = if (m.mine) colors.primary else colors.surfaceVariant,
        ) {
            SelectionContainer { Text(m.text, Modifier.widthIn(max = 290.dp).padding(horizontal = 14.dp, vertical = 9.dp)) }
        }
        val flags = DateUtils.FORMAT_SHOW_TIME or if (DateUtils.isToday(m.time * 1000)) 0 else DateUtils.FORMAT_SHOW_DATE
        val status = when {
            !m.mine -> ""
            m.delivered -> " · Delivered"
            m.epoch != null -> " · Sent"
            else -> " · Waiting to send"
        }
        Text(
            DateUtils.formatDateTime(context, m.time * 1000, flags) + status,
            Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant,
        )
    }
}

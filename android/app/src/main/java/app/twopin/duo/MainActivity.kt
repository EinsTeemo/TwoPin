package app.twopin.duo

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import android.os.PowerManager
import android.provider.Settings
import android.text.format.DateUtils
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import coil3.ImageLoader
import coil3.SingletonImageLoader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class MainActivity : ComponentActivity() {
    private var chatOpen by mutableStateOf(false)

    /** A tap on a message notification leads straight to the chat. */
    private fun openChatFrom(intent: Intent) {
        if (intent.getBooleanExtra(Chat.EXTRA_OPEN, false)) chatOpen = true
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openChatFrom(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("chat", chatOpen)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // GIFs of KLIPY must not be stored, so there is no cache on the disk.
        SingletonImageLoader.setSafe { ImageLoader.Builder(it).diskCache(null).build() }
        Store.init(this)
        Chat.init(this)
        if (savedInstanceState == null) openChatFrom(intent) else chatOpen = savedInstanceState.getBoolean("chat")
        setContent {
            val colors = if (isSystemInDarkTheme()) {
                darkColorScheme(
                    primary = Color(0xFF5AD1C4), onPrimary = Color(0xFF00302C), secondaryContainer = Color(0xFF1F4E52),
                )
            } else {
                lightColorScheme(primary = Color(0xFF0B7A75), secondaryContainer = Color(0xFFCDEBE8))
            }
            MaterialTheme(colors) {
                Surface(Modifier.fillMaxSize()) {
                    val state by Store.state.collectAsState()
                    LaunchedEffect(state.pairing) { PartnerWidget.update(applicationContext) }
                    val owner = LocalLifecycleOwner.current
                    LaunchedEffect(state.pairing) {
                        if (state.pairing == null) return@LaunchedEffect
                        MailJob.schedule(applicationContext)
                        owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                            ChatService.start(applicationContext)
                            Chat.listen(this@MainActivity)
                            try {
                                awaitCancellation()
                            } finally {
                                Chat.stopListening(this@MainActivity)
                            }
                        }
                    }
                    when {
                        state.pairing == null -> SetupScreen()
                        chatOpen -> ChatScreen { chatOpen = false }
                        else -> HomeScreen(state) { chatOpen = true }
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        // Brings the service back if Android or the phone maker's battery manager ended it.
        val s = Store.state.value
        if (s.sharing && s.pairing != null && !LocationService.running && LocationService.hasLocationPermission(this)) {
            LocationService.start(this)
        }
    }
}

@Composable
private fun SetupScreen() {
    var name by rememberSaveable { mutableStateOf("") }
    var joining by rememberSaveable { mutableStateOf(true) }
    var code by rememberSaveable { mutableStateOf("") }
    var server by rememberSaveable { mutableStateOf("") }
    var token by rememberSaveable { mutableStateOf("") }
    var problem by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    Column(
        Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("TwoPin", style = MaterialTheme.typography.headlineMedium)
        Text("Pair this phone with the other one.")
        OutlinedTextField(name, { name = it.take(30) }, Modifier.fillMaxWidth(), label = { Text("Your name") }, singleLine = true)
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            SegmentedButton(joining, { joining = true }, SegmentedButtonDefaults.itemShape(0, 2)) { Text("I have a code") }
            SegmentedButton(!joining, { joining = false }, SegmentedButtonDefaults.itemShape(1, 2)) { Text("First phone") }
        }
        if (joining) {
            OutlinedTextField(code, { code = it }, Modifier.fillMaxWidth(), label = { Text("Pairing code") }, maxLines = 4)
        } else {
            OutlinedTextField(
                server, { server = it }, Modifier.fillMaxWidth(),
                label = { Text("Server address") }, placeholder = { Text("https://loc.example.com") }, singleLine = true,
            )
            OutlinedTextField(token, { token = it }, Modifier.fillMaxWidth(), label = { Text("Access token") }, singleLine = true)
        }
        problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Button(
            enabled = !busy && name.isNotBlank(),
            onClick = {
                problem = null
                busy = true
                scope.launch {
                    try {
                        val pairing = if (joining) Pairing.join(code) else Pairing.create(server, token)
                        Api.fetchPartner(pairing) // proves that address, token and key work
                        Store.update { it.copy(pairing = pairing, name = name.trim()) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: IllegalArgumentException) {
                        problem = e.message
                    } catch (e: Exception) {
                        problem = "Could not connect: ${e.message}"
                    }
                    busy = false
                }
            },
        ) { Text(if (busy) "Connecting…" else "Connect") }
    }
}

@Composable
private fun HomeScreen(state: AppState, openChat: () -> Unit) {
    val context = LocalContext.current
    val pairing = state.pairing ?: return
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    var partner by remember { mutableStateOf<Position?>(null) }
    var loaded by remember { mutableStateOf(false) }
    var fetchProblem by remember { mutableStateOf<String?>(null) }
    var now by remember { mutableStateOf(System.currentTimeMillis() / 1000) }
    var resumes by remember { mutableIntStateOf(0) }
    var centered by remember { mutableIntStateOf(0) }
    var updating by remember { mutableStateOf(false) }
    var showPairing by rememberSaveable { mutableStateOf(false) }
    var faceProblem by remember { mutableStateOf<String?>(null) }
    val pickFace = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) {
            scope.launch {
                faceProblem = try {
                    Chat.setFace(Files.prepareFace(context, uri))
                    null
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    "This photo cannot be used."
                }
            }
        }
    }

    suspend fun refresh() {
        try {
            val p = Api.fetchPartner(pairing)
            // Ignore anything older than what is already on screen.
            if (p == null || p.time >= (partner?.time ?: 0)) partner = p
            loaded = true
            fetchProblem = null
            if (p != null) Chat.meet(p.name)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            fetchProblem = "Could not refresh: ${e.message}"
        }
        now = System.currentTimeMillis() / 1000
    }

    LaunchedEffect(pairing) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            resumes++
            while (true) {
                refresh()
                delay(20_000)
            }
        }
    }

    LaunchedEffect(partner) { if (loaded) PartnerWidget.update(context.applicationContext) }

    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        resumes++
        if (LocationService.hasLocationPermission(context) && Store.state.value.sharing) LocationService.start(context)
    }
    fun setSharing(on: Boolean) {
        Store.update { it.copy(sharing = on, sendProblem = null) }
        if (on) {
            if (LocationService.hasLocationPermission(context)) LocationService.start(context)
            else permissions.launch(firstPermissions())
        } else {
            LocationService.stop(context)
            scope.launch {
                try {
                    Api.removeMine(pairing)
                } catch (e: Exception) {
                    Store.update { it.copy(sendProblem = "Stopped, but your last position is still on the server for up to 24 hours.") }
                }
            }
        }
    }

    /** Sends this phone's position if it is sharing, and gets the newest one of the other phone. */
    fun updateNow() {
        updating = true
        scope.launch {
            try {
                val before = Store.state.value.lastSent
                val sending = Store.state.value.sharing && LocationService.hasLocationPermission(context)
                if (sending) {
                    Store.update { it.copy(sendProblem = null) }
                    LocationService.start(context)
                }
                refresh()
                if (sending) {
                    withTimeoutOrNull(60_000) {
                        Store.state.first { it.lastSent != before || it.sendProblem != null || !it.sharing }
                    }
                }
                now = System.currentTimeMillis() / 1000
            } finally {
                updating = false
            }
        }
    }

    Column(Modifier.fillMaxSize()) {
        PartnerMap(partner, centered, Modifier.fillMaxWidth().weight(1f))
        Column(
            Modifier.fillMaxWidth().weight(1.25f).verticalScroll(rememberScrollState())
                .navigationBarsPadding().padding(horizontal = 20.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            val p = partner
            val chat by Chat.state.collectAsState()
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Avatar(p?.name ?: chat.peer ?: "Other phone", false, 44, chat.face(false))
                Column(
                    Modifier.weight(1f).padding(start = 12.dp).clickable(enabled = p != null, onClickLabel = "Center the map") { centered++ },
                ) {
                    Text(p?.name ?: chat.peer ?: "Other phone", style = MaterialTheme.typography.titleLarge)
                    Text(
                        when {
                            p != null -> "${ago(p.time, now)} · within ${p.accuracy.toInt()} m · " +
                                if (p.everyMinutes > 0) "every ${p.everyMinutes} min" else "updates on movement"
                            loaded -> "Not sharing right now"
                            else -> "Loading…"
                        },
                    )
                    if (p != null && p.isOverdue(now)) {
                        Text("Update overdue: phone may be off or offline", color = MaterialTheme.colorScheme.error)
                    }
                    fetchProblem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
                if (p != null) TextButton({ openInMaps(context, p) }) { Text("Directions") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                FilledTonalButton(::updateNow, enabled = !updating) { Text(if (updating) "Updating…" else "Update now") }
                if (chat.unread > 0) Button(openChat) { Text("Messages (${chat.unread} new)") }
                else FilledTonalButton(openChat) { Text("Messages") }
            }

            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Share my location", style = MaterialTheme.typography.titleMedium)
                    Text(
                        when {
                            !state.sharing -> "Off"
                            state.lastSent == 0L -> "Waiting for the first position"
                            else -> "Last sent ${ago(state.lastSent, now)}"
                        },
                    )
                }
                Switch(state.sharing, ::setSharing)
            }
            state.sendProblem?.let { Text(it, color = MaterialTheme.colorScheme.error) }

            Text("Send every")
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                Store.INTERVALS.forEachIndexed { i, minutes ->
                    SegmentedButton(
                        selected = state.interval == minutes,
                        onClick = {
                            if (state.interval != minutes) {
                                Store.update { it.copy(interval = minutes) }
                                if (state.sharing && LocationService.hasLocationPermission(context)) LocationService.start(context)
                            }
                        },
                        shape = SegmentedButtonDefaults.itemShape(i, Store.INTERVALS.size),
                        icon = {},
                    ) { Text("$minutes min") }
                }
            }

            // Read again after each return from the system settings.
            val missing = remember(resumes, state.sharing) { missingSetup(context, state.sharing) }
            missing.forEach { item ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(item.text, Modifier.weight(1f), color = MaterialTheme.colorScheme.error)
                    TextButton({ item.fix(context, permissions::launch) }) { Text("Fix") }
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                val face = chat.face(true)
                Avatar(state.name, true, 44, face)
                Column(Modifier.weight(1f).padding(start = 12.dp)) {
                    Text("My profile photo", style = MaterialTheme.typography.titleMedium)
                    faceProblem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
                if (face != null) TextButton({ runCatching { Chat.setFace(null) } }) { Text("Remove") }
                TextButton({ pickFace.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }) {
                    Text(if (face == null) "Choose" else "Change")
                }
            }
            TextButton({ showPairing = true }) { Text("Pairing") }
        }
    }

    if (showPairing) {
        AlertDialog(
            onDismissRequest = { showPairing = false },
            title = { Text("Pairing") },
            text = {
                Text(
                    (if (pairing.role == "a") {
                        "Copy the pairing code and paste it into TwoPin on the other phone. " +
                            "Anyone with this code can see both locations and take part in the chat, so send it privately and delete the message afterwards."
                    } else {
                        "This phone joined with a pairing code. Unpair to use a different one."
                    }) + "\n\nUnpairing also deletes the messages and photos on this phone.",
                )
            },
            confirmButton = {
                if (pairing.role == "a") {
                    TextButton({ copySecret(context, pairing.code()); showPairing = false }) { Text("Copy code") }
                } else {
                    TextButton({ showPairing = false }) { Text("Close") }
                }
            },
            dismissButton = {
                TextButton({
                    showPairing = false
                    if (state.sharing) setSharing(false)
                    ChatService.stop(context)
                    Chat.forget(pairing)
                    MailJob.cancel(context)
                    Store.update { it.copy(pairing = null, lastSent = 0) }
                }) { Text("Unpair") }
            },
        )
    }
}

private fun ago(time: Long, now: Long): String =
    if (now - time < 60) "just now"
    else DateUtils.getRelativeTimeSpanString(time * 1000, now * 1000, DateUtils.MINUTE_IN_MILLIS).toString()

private fun openInMaps(context: Context, p: Position) {
    val uri = Uri.parse("geo:${p.lat},${p.lon}?q=${p.lat},${p.lon}(${Uri.encode(p.name)})")
    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, uri)) }
}

private fun copySecret(context: Context, text: String) {
    val clip = ClipData.newPlainText("TwoPin pairing code", text)
    if (Build.VERSION.SDK_INT >= 33) {
        clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
    }
    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
}

private fun firstPermissions() = buildList {
    add(Manifest.permission.ACCESS_FINE_LOCATION)
    add(Manifest.permission.ACCESS_COARSE_LOCATION)
    if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
}.toTypedArray()

private class SetupItem(val text: String, val fix: (Context, (Array<String>) -> Unit) -> Unit)

@SuppressLint("BatteryLife") // Private app; without the exemption Android delays updates while the phone rests.
private fun missingSetup(context: Context, sharing: Boolean): List<SetupItem> = buildList {
    fun granted(p: String) = context.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
    val appSettings = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
    if (sharing && !granted(Manifest.permission.ACCESS_FINE_LOCATION)) {
        add(SetupItem("Precise location is not allowed") { c, _ -> c.startActivity(appSettings) })
    } else if (sharing && Build.VERSION.SDK_INT >= 29 && !granted(Manifest.permission.ACCESS_BACKGROUND_LOCATION)) {
        add(SetupItem("Set location to \"Allow all the time\"") { _, ask ->
            ask(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION))
        })
    }
    if (!context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)) {
        add(SetupItem("Battery optimisation will delay messages and updates") { c, _ ->
            c.startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${c.packageName}")),
            )
        })
    }
}

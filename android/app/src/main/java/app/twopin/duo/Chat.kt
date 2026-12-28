package app.twopin.duo

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.os.SystemClock
import android.util.AtomicFile
import android.util.Log
import androidx.compose.runtime.mutableStateListOf
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom

data class Message(
    val id: String,
    val mine: Boolean,
    val text: String,
    val time: Long,
    /** The server run that holds this message, or null while it was not uploaded. */
    val epoch: String? = null,
    val uploaded: Long = 0,
    val delivered: Boolean = false,
    /** The encrypted form, kept until the message was delivered, and the session it belongs to. */
    val blob: String? = null,
    val session: String? = null,
    /** A [Mail.Text] kind. Only [Mail.TEXT] appears in the chat. */
    val kind: String = Mail.TEXT,
    val media: Media? = null,
    val file: Int = HERE,
    /** For [Mail.PIN]: the message, and whether it is pinned. */
    val ref: String? = null,
    val on: Boolean = false,
) {
    val hidden get() = kind != Mail.TEXT

    /** One line for notifications and lists. */
    val summary get() = text.ifBlank { if (media?.gif == true) "Sent a GIF" else "Sent a photo" }

    companion object {
        // Whether the photo or GIF of this message is on this phone.
        const val HERE = 0
        const val LOADING = 1
        const val GONE = 2
    }
}

data class ChatState(
    val messages: List<Message> = emptyList(),
    val unread: Int = 0,
    val keys: Keys = Keys(),
    /** The other phone wants to be alerted through ntfy. */
    val alert: Boolean = false,
    /** The name of the other person. */
    val peer: String? = null,
    val problem: String? = null,
) {
    val shown by lazy { messages.filter { !it.hidden } }

    /** Newest pin first. */
    val pinned by lazy {
        val byId = shown.associateBy { it.id }
        messages.filter { it.kind == Mail.PIN && it.on }.sortedByDescending { it.time }.mapNotNull { byId[it.ref] }
    }

    /** The profile photo of this person, a file in [Files]. */
    fun face(mine: Boolean): String? =
        messages.lastOrNull { it.kind == Mail.FACE && it.mine == mine }?.takeIf { it.file == Message.HERE }?.media?.id

    val gifKey get() = messages.lastOrNull { it.kind == Mail.KEY }?.text?.ifBlank { null }
}

/**
 * The chat. Messages are stored only on the two phones. The server keeps a message until the other phone has
 * stored it; that phone then confirms it with an encrypted receipt and removes it from the server.
 *
 * It has its own connection and does not depend on location sharing. All changes happen on the main thread.
 */
object Chat {
    const val MAX_DRAFTS = 5
    const val EXTRA_OPEN = "openChat"
    private const val TAG = "TwoPin"
    private const val CHANNEL = "messages"
    private const val NOTIFICATION = 2
    private const val RESEND_AFTER = 7 * 24 * 3600L // the server forgets undelivered messages after this time
    private const val WAIT = 50

    private lateinit var app: Context
    private lateinit var file: AtomicFile
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val flow = MutableStateFlow(ChatState())
    val state: StateFlow<ChatState> get() = flow
    private val pushing = Mutex()
    private val pulling = Mutex()
    private val listeners = mutableSetOf<Any>()
    private var loop: Job? = null
    private var lastAnswer = 0L
    private lateinit var awake: PowerManager.WakeLock

    /** True while the chat is on the screen. */
    var visible = false
        set(value) {
            field = value
            if (value) markRead()
        }

    fun init(context: Context) {
        if (::app.isInitialized) return
        app = context.applicationContext
        file = AtomicFile(File(app.filesDir, "chat.json"))
        Files.init(app)
        awake = app.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "twopin:messages").apply { setReferenceCounted(false) }
        app.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Messages", NotificationManager.IMPORTANCE_HIGH),
        )
        if (!file.baseFile.exists()) return Files.keepOnly(emptySet())
        try {
            val json = JSONObject(file.readFully().decodeToString())
            val list = json.getJSONArray("messages")
            flow.value = ChatState(
                List(list.length()) { i ->
                    val m = list.getJSONObject(i)
                    Message(
                        m.getString("id"), m.getBoolean("mine"), m.getString("text"), m.getLong("time"),
                        m.optString("epoch").ifEmpty { null }, m.optLong("uploaded"), m.optBoolean("delivered"),
                        m.optString("blob").ifEmpty { null }, m.optString("session").ifEmpty { null },
                        m.optString("kind", Mail.TEXT), m.optJSONObject("media")?.let(Media::from), m.optInt("file"),
                        m.optString("ref").ifEmpty { null }, m.optBoolean("on"),
                    )
                },
                json.getInt("unread"),
                json.optJSONObject("keys")?.let(Keys::from) ?: Keys(),
                json.optBoolean("alert"),
                json.optString("peer").ifEmpty { null },
            )
            Files.keepOnly(flow.value.messages.mapNotNullTo(HashSet()) { it.media?.id })
        } catch (e: Exception) {
            Log.w(TAG, "Could not read the chat", e)
            file.baseFile.renameTo(File(app.filesDir, "chat-damaged.json"))
        }
    }

    // --- Actions of the user

    /** Photos chosen but not sent yet. */
    val drafts = mutableStateListOf<Media>()

    /** Returns false if the text is too long. It goes with the first of the photos. */
    fun send(text: String, media: List<Media> = emptyList()): Boolean {
        val now = System.currentTimeMillis() / 1000
        val new = if (media.isEmpty()) listOf(Message(newId(), true, text.trim(), now))
        else media.mapIndexed { i, m -> Message(newId(), true, if (i == 0) text.trim() else "", now, media = m) }
        if (content(new[0], Store.state.value.name).bytes().size > Sealed.MAX_MAIL) return false
        add(new)
        return true
    }

    /** The photo beside the own messages, on both phones. Null removes it. */
    fun setFace(media: Media?) = add(listOf(Message(newId(), true, "", System.currentTimeMillis() / 1000, kind = Mail.FACE, media = media)))

    /** Pins are the same on both phones. */
    fun pin(message: Message, on: Boolean) =
        add(listOf(Message(newId(), true, "", System.currentTimeMillis() / 1000, kind = Mail.PIN, ref = message.id, on = on)))

    /** The key for the GIF search. The other phone gets it too, so that it has to be entered only once. */
    fun setGifKey(key: String) = add(listOf(Message(newId(), true, key.trim(), System.currentTimeMillis() / 1000, kind = Mail.KEY)))

    private fun add(new: List<Message>) {
        val pairing = Store.state.value.pairing ?: return
        change { s ->
            // Later than what it replaces, even if the clocks of the phones differ.
            s.copy(messages = newest(s.messages + new.map { n ->
                val old = if (n.hidden) s.messages.filter { it.slot == n.slot }.maxOfOrNull { it.time } else null
                if (old != null && old >= n.time) n.copy(time = old + 1) else n
            }))
        }
        scope.launch { attempt { push(pairing) } }
    }

    /** What a hidden message is about. Only the newest one about the same thing counts. */
    private val Message.slot get() = when (kind) {
        Mail.FACE -> "face $mine"
        Mail.PIN -> "pin $ref"
        else -> kind
    }

    private fun newest(all: List<Message>): List<Message> {
        val last = all.filter { it.hidden }.groupBy { it.slot }.values
            .mapTo(HashSet()) { same -> same.maxWith(compareBy<Message> { it.time }.thenBy { it.id }).id }
        return all.filter { !it.hidden || it.id in last }
    }

    /** Remembers the name of the other person, also for times when that phone shares no location. */
    fun meet(name: String) {
        if (name.isNotBlank() && name != flow.value.peer) change { it.copy(peer = name) }
    }

    /** Unpairing: nothing stays on this phone, and what still waits on the server is removed. */
    fun forget(pairing: Pairing) {
        flow.value = ChatState()
        file.delete()
        File(app.filesDir, "chat-damaged.json").delete()
        Files.keepOnly(emptySet())
        drafts.clear()
        notifications().cancel(NOTIFICATION)
        scope.launch { runCatching { Api.clearMail(pairing) } }
    }

    private fun markRead() {
        notifications().cancel(NOTIFICATION)
        if (flow.value.unread > 0) change { it.copy(unread = 0) }
    }

    // --- Exchange with the server

    /** Keeps the connection open while at least one owner listens: the service, or the app on the screen. */
    fun listen(owner: Any) {
        listeners += owner
        // After a long rest the connection may be dead without this phone knowing.
        if (loop == null || SystemClock.elapsedRealtime() - lastAnswer > (WAIT + 15) * 1000L) reconnect()
    }

    fun stopListening(owner: Any) {
        listeners -= owner
        if (listeners.isEmpty()) {
            loop?.cancel()
            loop = null
        }
    }

    /** Starts over, for example on a new network. */
    fun reconnect() {
        if (listeners.isEmpty()) return
        loop?.cancel()
        loop = scope.launch {
            var failures = 0
            while (true) {
                failures = if (attempt { exchange(WAIT) }) 0 else failures + 1
                // On the screen it keeps trying often. In the background the pauses grow, and a new network ends them.
                delay(if (failures == 0) 50L else if (listeners.size > 1) 10_000L else minOf(10_000L shl minOf(failures, 5), 300_000L))
            }
        }
    }

    /** One look at the mailbox without the open connection. */
    suspend fun check() {
        if (!pulling.isLocked) attempt { exchange(0) }
    }

    private suspend fun attempt(block: suspend () -> Unit): Boolean = try {
        block()
        flow.update { it.copy(problem = null) }
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "Messages: ${e.javaClass.simpleName}")
        flow.update { it.copy(problem = if (e is Refused || e is IllegalStateException) e.message else "No connection to the server") }
        false
    }

    private suspend fun exchange(wait: Int) {
        val pairing = Store.state.value.pairing ?: return
        val ready = flow.value.keys.prepared(pairing.role, ::newId)
        if (ready != flow.value.keys) change { it.copy(keys = ready) }
        // What the server does not take must not keep this phone from receiving.
        val refused = try {
            push(pairing)
            null
        } catch (e: Refused) {
            flow.update { it.copy(problem = e.message) }
            e
        }
        // After a restart the server has lost waiting messages.
        pull(pairing, wait)?.let { push(pairing, it) }
        refused?.let { throw it }
    }

    /** Uploads new messages, and undelivered ones that the server no longer has. */
    private suspend fun push(pairing: Pairing, knownEpoch: String? = null) = pushing.withLock {
        var epoch = knownEpoch
        var refused: Refused? = null
        val skipped = HashSet<String>()
        while (true) {
            val now = System.currentTimeMillis() / 1000
            fun due(at: String?, uploaded: Long) =
                at == null || (epoch != null && at != epoch) || now - uploaded > RESEND_AFTER

            val hello = flow.value.keys.hello
            if (hello != null && due(hello.epoch, hello.uploaded)) {
                epoch = Api.putMail(pairing, hello.id, Sealed.wrap(JSONObject(hello.packet), pairing.key, pairing.role, hello.id), false)
                if (Store.state.value.pairing != pairing) break
                change { s ->
                    if (s.keys.hello?.id != hello.id) s
                    else s.copy(keys = s.keys.copy(hello = hello.copy(epoch = epoch, uploaded = now)))
                }
                continue
            }
            val session = flow.value.keys.session ?: break // the text waits until both phones have agreed on keys
            val m = flow.value.messages.firstOrNull {
                it.mine && !it.delivered && it.id !in skipped && (it.session != session.id || due(it.epoch, it.uploaded))
            } ?: break
            if (m.session != session.id || m.blob == null) {
                val blob = seal(content(m, Store.state.value.name), pairing, m.id)
                edit { if (it.id == m.id) it.copy(blob = blob, session = session.id, epoch = null) else it }
                continue
            }
            // The photo first, so that it is there when the message arrives.
            val photo = m.media?.takeIf { it.id != null && Files.has(it.id) }
            var photoEpoch: String? = null
            if (photo != null) {
                try {
                    val data = withContext(Dispatchers.IO) { Sealed.lockFile(Files.of(photo.id!!).readBytes(), photo) }
                    photoEpoch = Api.putFile(pairing, photo.id!!, data)
                } catch (e: Refused) {
                    refused = e // other messages can go on
                    skipped += m.id
                    continue
                }
                if (Store.state.value.pairing != pairing) break
            }
            epoch = Api.putMail(pairing, m.id, m.blob, flow.value.alert && !m.hidden)
            if (Store.state.value.pairing != pairing) break
            // If the server restarted between the two, the photo is lost and both are sent again.
            edit { if (it.id == m.id && it.blob == m.blob) it.copy(epoch = photoEpoch ?: epoch, uploaded = now) else it }
        }
        refused?.let { throw it }
    }

    private suspend fun pull(pairing: Pairing, wait: Int): String? = pulling.withLock {
        val box = Api.fetchMail(pairing, wait)
        lastAnswer = SystemClock.elapsedRealtime()
        // Long enough to store and confirm messages, or to ask again before the phone goes back to sleep.
        awake.acquire(if (box.waiting.isEmpty()) 1_000 else 20_000)
        if (Store.state.value.pairing != pairing) return@withLock null // unpaired in the meantime
        val stored = mutableListOf<String>()
        val finished = mutableListOf<String>()
        val new = mutableListOf<Message>()
        val photos = HashMap<String, Media>()
        val delivered = mutableSetOf<String>()
        var sender = ""
        var unreadable = false
        val before = flow.value.keys
        var keys = before
        var alert = flow.value.alert
        val now = System.currentTimeMillis() / 1000
        val known = flow.value.run { messages.mapTo(HashSet()) { it.id } }
        for (envelope in box.waiting) {
            val packet = try {
                Sealed.unwrap(envelope.blob, pairing.key, pairing.partnerRole, envelope.id)
            } catch (e: Exception) {
                unreadable = true
                continue
            }
            val mail = try {
                if (packet.getString("k") == "msg") {
                    // Without the session the message is dropped: its sender encrypts it again once both have a new one.
                    keys.open(packet, pairing.partnerRole, envelope.id, now)?.let { (next, plain) ->
                        keys = next
                        Mail.from(plain)
                    }
                } else {
                    keys = keys.take(packet, pairing.key, pairing.role, ::newId)
                    null
                }
            } catch (e: Exception) {
                // A second copy is normal after a broken connection. Anything else means that the keys no longer match.
                if (envelope.id !in known && !keys.passed(packet)) {
                    Log.w(TAG, "Messages: new keys needed")
                    keys = keys.renew(pairing.role, ::newId, packet.optString("s"))
                }
                if (envelope.id in known) stored += envelope.id else finished += envelope.id
                continue
            }
            if (mail != null) alert = mail.push
            when (mail) {
                is Mail.Text -> {
                    stored += envelope.id
                    sender = mail.from
                    mail.media?.takeIf { it.id != null }?.let { photos[envelope.id] = it }
                    if (envelope.id !in known) {
                        new += Message(
                            envelope.id, false, mail.text, mail.time, kind = mail.kind, media = mail.media,
                            file = if (mail.media?.id != null) Message.LOADING else Message.HERE, ref = mail.ref, on = mail.on,
                        )
                    }
                }
                is Mail.Got -> {
                    delivered += mail.ids
                    finished += envelope.id
                }
                null -> finished += envelope.id
            }
        }
        new.sortBy { it.time }
        // Saved first. Only then may the server forget them.
        if (new.isNotEmpty() || delivered.isNotEmpty() || keys != before || alert != flow.value.alert) {
            // New keys can mean that the other phone lost its data. It gets the profile photo and the key again.
            val again = before.session != null && keys.session?.id != before.session?.id
            change { s ->
                s.copy(
                    messages = newest(
                        s.messages.map {
                            when {
                                !it.mine -> it
                                again && (it.kind == Mail.FACE || it.kind == Mail.KEY) -> it.copy(delivered = false, blob = null, epoch = null)
                                it.id in delivered -> it.copy(delivered = true, blob = null)
                                else -> it
                            }
                        } + new,
                    ),
                    keys = keys, alert = alert, peer = sender.ifBlank { null } ?: s.peer,
                    unread = if (visible) 0 else s.unread + new.count { !it.hidden },
                )
            }
        }
        new.lastOrNull { !it.hidden }?.let { if (!visible) notify(sender, it.summary) }
        val saved = flow.value.messages.associateBy { it.id }
        saved.forEach { (id, m) -> if (!m.mine && m.media?.id != null) photos.putIfAbsent(id, m.media) }
        val (withPhoto, plain) = stored.partition { it in photos }
        confirm(pairing, plain)
        for (id in plain + finished) Api.removeMail(pairing, id)
        // Photos come last, as they take longest. Until one is stored, it stays on the server with its message.
        for (id in withPhoto) {
            val photo = photos.getValue(id)
            if (id in saved && !Files.has(photo.id!!)) {
                awake.acquire(90_000)
                val data = Api.fetchFile(pairing, photo.id)
                val complete = data != null && withContext(Dispatchers.IO) {
                    val open = try {
                        Sealed.unlockFile(data, photo)
                    } catch (e: Exception) {
                        null // damaged; asking again would not help
                    }
                    if (open != null) Files.write(photo.id, open)
                    open != null
                }
                if (Store.state.value.pairing != pairing) {
                    Files.delete(photo.id)
                    return@withLock null
                }
                edit { if (it.id == id) it.copy(file = if (complete) Message.HERE else Message.GONE) else it }
            }
            Api.removeFile(pairing, photo.id!!)
            confirm(pairing, listOf(id))
            Api.removeMail(pairing, id)
        }
        if (box.waiting.isNotEmpty()) awake.acquire(1_000)
        if (unreadable) throw IllegalStateException("The other phone uses a different pairing code or TwoPin version.")
        box.epoch
    }

    // --- Helpers

    private suspend fun confirm(pairing: Pairing, stored: List<String>) {
        for (ids in stored.chunked(100)) {
            val id = newId()
            try {
                Api.putMail(pairing, id, seal(Mail.Got(ids), pairing, id), false)
            } catch (e: Refused) {
                if (e.code != 507) throw e // a full mailbox must not block this one
            }
        }
    }

    private fun content(m: Message, name: String) = Mail.Text(name, m.text, m.time, kind = m.kind, media = m.media, ref = m.ref, on = m.on)

    /** Uses up one key. The next state is stored before the result can be sent. */
    private fun seal(mail: Mail, p: Pairing, id: String): String {
        val session = checkNotNull(flow.value.keys.session)
        val (next, packet) = session.seal(mail.bytes(), p.role, id)
        change { it.copy(keys = it.keys.copy(session = next)) }
        return Sealed.wrap(packet, p.key, p.role, id)
    }

    private fun newId() = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

    private fun edit(each: (Message) -> Message) = change { it.copy(messages = it.messages.map(each)) }

    /** Writes the file before the new state counts. Throws if the phone cannot store it. */
    private fun change(block: (ChatState) -> ChatState) {
        val next = block(flow.value)
        val list = JSONArray()
        for (m in next.messages) {
            list.put(
                JSONObject().put("id", m.id).put("mine", m.mine).put("text", m.text).put("time", m.time)
                    .put("epoch", m.epoch).put("uploaded", m.uploaded).put("delivered", m.delivered)
                    .put("blob", m.blob).put("session", m.session)
                    .put("kind", m.kind).put("media", m.media?.json()).put("file", m.file).put("ref", m.ref).put("on", m.on),
            )
        }
        val json = JSONObject().put("messages", list).put("unread", next.unread)
            .put("keys", next.keys.json()).put("alert", next.alert).put("peer", next.peer)
        val out = file.startWrite()
        try {
            out.write(json.toString().toByteArray())
        } catch (e: Exception) {
            file.failWrite(out)
            throw e
        }
        file.finishWrite(out)
        // Files of replaced profile photos.
        val used = next.messages.mapNotNullTo(HashSet()) { it.media?.id }
        flow.value.messages.forEach { m -> m.media?.id?.let { if (it !in used) Files.delete(it) } }
        flow.value = next
    }

    private fun notifications() = app.getSystemService(NotificationManager::class.java)

    private fun notify(sender: String, text: String) {
        val open = Intent(app, MainActivity::class.java).putExtra(EXTRA_OPEN, true)
        notifications().notify(
            NOTIFICATION,
            NotificationCompat.Builder(app, CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(sender)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setAutoCancel(true)
                .setContentIntent(
                    PendingIntent.getActivity(app, 1, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT),
                )
                .build(),
        )
    }
}

/** About every 15 minutes: makes sure that the connection for messages is alive, and looks for messages itself if not. */
class MailJob : JobService() {
    private var job: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        Store.init(this)
        Chat.init(this)
        ChatService.start(this)
        job = MainScope().launch {
            Chat.check()
            jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        job?.cancel()
        return false
    }

    companion object {
        private const val ID = 1

        fun schedule(context: Context) {
            val jobs = context.getSystemService(JobScheduler::class.java)
            if (jobs.getPendingJob(ID) != null) return
            jobs.schedule(
                JobInfo.Builder(ID, ComponentName(context, MailJob::class.java))
                    .setPeriodic(15 * 60_000L)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPersisted(true)
                    .build(),
            )
        }

        fun cancel(context: Context) = context.getSystemService(JobScheduler::class.java).cancel(ID)
    }
}

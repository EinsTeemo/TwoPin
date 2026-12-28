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
import android.os.SystemClock
import android.util.AtomicFile
import android.util.Log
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
)

data class ChatState(
    val messages: List<Message> = emptyList(),
    val unread: Int = 0,
    /** Received messages that were deleted here. A repeated delivery must not bring them back. */
    val deleted: List<String> = emptyList(),
    val problem: String? = null,
)

/**
 * The chat. Messages are stored only on the two phones. The server keeps a message until the other phone has
 * stored it; that phone then confirms it with an encrypted receipt and removes it from the server.
 *
 * All changes happen on the main thread.
 */
object Chat {
    const val EXTRA_OPEN = "openChat"
    private const val TAG = "TwoPin"
    private const val CHANNEL = "messages"
    private const val NOTIFICATION = 2
    private const val RESEND_AFTER = 7 * 24 * 3600L // the server forgets undelivered messages after this time
    private const val MAX_BLOB = 7900

    private lateinit var app: Context
    private lateinit var file: AtomicFile
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val flow = MutableStateFlow(ChatState())
    val state: StateFlow<ChatState> get() = flow
    private val pushing = Mutex()
    private val pulling = Mutex()
    private var lastActivity = -LIVE_FOR

    /** True while the chat is on the screen. */
    var visible = false
        set(value) {
            field = value
            if (value) markRead()
        }

    /** A conversation is going on: a message was sent or received in the last ten minutes. */
    val live get() = SystemClock.elapsedRealtime() - lastActivity < LIVE_FOR
    private const val LIVE_FOR = 10 * 60_000L

    fun init(context: Context) {
        if (::app.isInitialized) return
        app = context.applicationContext
        file = AtomicFile(File(app.filesDir, "chat.json"))
        app.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Messages", NotificationManager.IMPORTANCE_HIGH),
        )
        if (!file.baseFile.exists()) return
        try {
            val json = JSONObject(file.readFully().decodeToString())
            val list = json.getJSONArray("messages")
            val gone = json.getJSONArray("deleted")
            flow.value = ChatState(
                List(list.length()) { i ->
                    val m = list.getJSONObject(i)
                    Message(
                        m.getString("id"), m.getBoolean("mine"), m.getString("text"), m.getLong("time"),
                        m.optString("epoch").ifEmpty { null }, m.optLong("uploaded"), m.optBoolean("delivered"),
                    )
                },
                json.getInt("unread"),
                List(gone.length()) { gone.getString(it) },
            )
        } catch (e: Exception) {
            Log.w(TAG, "Could not read the chat", e)
            file.baseFile.renameTo(File(app.filesDir, "chat-damaged.json"))
        }
    }

    // --- Actions of the user

    /** Returns false if the text is too long. */
    fun send(text: String): Boolean {
        val s = Store.state.value
        val pairing = s.pairing ?: return false
        val message = Message(newId(), true, text.trim(), System.currentTimeMillis() / 1000)
        if (seal(message, s.name, pairing).length > MAX_BLOB) return false
        change { it.copy(messages = it.messages + message) }
        lastActivity = SystemClock.elapsedRealtime()
        scope.launch { attempt { push(pairing) } }
        return true
    }

    fun deleteAll() = change { s ->
        s.copy(
            messages = emptyList(), unread = 0,
            deleted = (s.deleted + s.messages.filter { !it.mine }.map { it.id }).takeLast(5000),
        )
    }

    /** Unpairing: nothing stays on this phone, and what still waits on the server is removed. */
    fun forget(pairing: Pairing) {
        flow.value = ChatState()
        file.delete()
        File(app.filesDir, "chat-damaged.json").delete()
        notifications().cancel(NOTIFICATION)
        scope.launch { runCatching { Api.clearMail(pairing) } }
    }

    private fun markRead() {
        notifications().cancel(NOTIFICATION)
        if (flow.value.unread > 0) change { it.copy(unread = 0) }
    }

    // --- Exchange with the server

    /** Runs while the app is on the screen. New messages arrive at once. */
    suspend fun follow() {
        while (true) {
            val ok = attempt { exchange(25) }
            delay(if (ok) 500 else 15_000)
        }
    }

    /** One look at the mailbox from the background. False means it failed or another one is running. */
    suspend fun check(wait: Int = 0): Boolean {
        if (pulling.isLocked) return false
        return attempt { exchange(wait) }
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
        push(pairing)
        // After a restart the server has lost waiting messages.
        pull(pairing, wait)?.let { push(pairing, it) }
    }

    /** Uploads new messages, and undelivered ones that the server no longer has. */
    private suspend fun push(pairing: Pairing, knownEpoch: String? = null) = pushing.withLock {
        var epoch = knownEpoch
        while (true) {
            val now = System.currentTimeMillis() / 1000
            val m = flow.value.messages.firstOrNull {
                it.mine && !it.delivered &&
                    (it.epoch == null || (epoch != null && it.epoch != epoch) || now - it.uploaded > RESEND_AFTER)
            } ?: break
            epoch = Api.putMail(pairing, m.id, seal(m, Store.state.value.name, pairing))
            if (Store.state.value.pairing != pairing) break
            edit { if (it.id == m.id) it.copy(epoch = epoch, uploaded = now) else it }
        }
    }

    private suspend fun pull(pairing: Pairing, wait: Int): String? = pulling.withLock {
        val box = Api.fetchMail(pairing, wait)
        if (Store.state.value.pairing != pairing) return@withLock null // unpaired in the meantime
        val stored = mutableListOf<String>()
        val finished = mutableListOf<String>()
        val new = mutableListOf<Message>()
        val delivered = mutableSetOf<String>()
        var sender = ""
        var unreadable = false
        val known = flow.value.run { messages.mapTo(HashSet()) { it.id } + deleted }
        for (envelope in box.waiting) {
            val mail = try {
                Sealed.openMail(envelope.blob, pairing.key, pairing.partnerRole, envelope.id)
            } catch (e: Exception) {
                unreadable = true
                continue
            }
            when (mail) {
                is Mail.Text -> {
                    stored += envelope.id
                    sender = mail.from
                    if (envelope.id !in known) new += Message(envelope.id, false, mail.text, mail.time)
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
        if (new.isNotEmpty() || delivered.isNotEmpty()) {
            change { s ->
                s.copy(
                    messages = s.messages.map { if (it.mine && it.id in delivered) it.copy(delivered = true) else it } + new,
                    unread = if (visible) 0 else s.unread + new.size,
                )
            }
        }
        if (new.isNotEmpty()) {
            lastActivity = SystemClock.elapsedRealtime()
            if (!visible) notify(sender, new.last().text)
        }
        for (ids in stored.chunked(100)) {
            val id = newId()
            try {
                Api.putMail(pairing, id, Sealed.sealMail(Mail.Got(ids), pairing.key, pairing.role, id))
            } catch (e: Refused) {
                if (e.code != 507) throw e // a full mailbox must not block this one
            }
        }
        for (id in stored + finished) Api.removeMail(pairing, id)
        if (unreadable) throw IllegalStateException("A message was encrypted with a different pairing code.")
        box.epoch
    }

    // --- Helpers

    private fun seal(m: Message, name: String, p: Pairing) =
        Sealed.sealMail(Mail.Text(name, m.text, m.time), p.key, p.role, m.id)

    private fun newId() = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

    private fun edit(each: (Message) -> Message) = change { it.copy(messages = it.messages.map(each)) }

    /** Writes the file before the new state counts. Throws if the phone cannot store it. */
    private fun change(block: (ChatState) -> ChatState) {
        val next = block(flow.value)
        val list = JSONArray()
        for (m in next.messages) {
            list.put(
                JSONObject().put("id", m.id).put("mine", m.mine).put("text", m.text).put("time", m.time)
                    .put("epoch", m.epoch).put("uploaded", m.uploaded).put("delivered", m.delivered),
            )
        }
        val json = JSONObject().put("messages", list).put("unread", next.unread).put("deleted", JSONArray(next.deleted))
        val out = file.startWrite()
        try {
            out.write(json.toString().toByteArray())
        } catch (e: Exception) {
            file.failWrite(out)
            throw e
        }
        file.finishWrite(out)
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

/** Looks for messages about every 15 minutes, also while location sharing is off. */
class MailJob : JobService() {
    private var job: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        Store.init(this)
        Chat.init(this)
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

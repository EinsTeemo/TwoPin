package app.twopin.duo

import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/** The server answered, but not with what was asked for. */
class Refused(message: String, val code: Int = 0) : IOException(message)

object Api {
    class Envelope(val id: String, val blob: String)
    class Mailbox(val epoch: String, val waiting: List<Envelope>)

    suspend fun send(pairing: Pairing, position: Position) {
        val body = JSONObject().put("d", Sealed.seal(position, pairing.key, pairing.role)).toString()
        call(pairing, "PUT", pairing.role, body.toByteArray())
    }

    /** Null means the other phone is not sharing right now. */
    suspend fun fetchPartner(pairing: Pairing): Position? {
        val answer = call(pairing, "GET", pairing.partnerRole, null) ?: return null
        return Sealed.open(JSONObject(answer.decodeToString()).getString("d"), pairing.key, pairing.partnerRole)
    }

    suspend fun removeMine(pairing: Pairing) {
        call(pairing, "DELETE", pairing.role, null)
    }

    /** Answers at once if messages are waiting, otherwise after up to [wait] seconds. */
    suspend fun fetchMail(pairing: Pairing, wait: Int): Mailbox {
        val answer = call(pairing, "GET", "mail/${pairing.role}?wait=$wait", null, 15_000 + wait * 1000)
            ?: throw Refused("The server needs the update for messages")
        val json = JSONObject(answer.decodeToString())
        val list = json.getJSONArray("m")
        return Mailbox(
            json.getString("e"),
            List(list.length()) { i -> list.getJSONObject(i).let { Envelope(it.getString("id"), it.getString("d")) } },
        )
    }

    /**
     * Puts a sealed message into the other phone's mailbox. Returns the epoch of the server.
     * With [alert], the server tells ntfy if the other phone does not fetch the message within seconds.
     */
    suspend fun putMail(pairing: Pairing, id: String, blob: String, alert: Boolean): String {
        val body = JSONObject().put("d", blob).toString()
        val topic = if (alert) Sealed.topic(pairing.key, pairing.partnerRole) else null
        return JSONObject(call(pairing, "PUT", "mail/${pairing.partnerRole}/$id", body.toByteArray(), topic = topic)!!.decodeToString()).getString("e")
    }

    /** Removes a message this phone has stored. */
    suspend fun removeMail(pairing: Pairing, id: String) {
        call(pairing, "DELETE", "mail/${pairing.role}/$id", null)
    }

    /** Leaves an encrypted photo for the other phone. Returns the epoch of the server. */
    suspend fun putFile(pairing: Pairing, id: String, data: ByteArray): String =
        JSONObject(call(pairing, "PUT", "file/${pairing.partnerRole}/$id", data, 60_000)!!.decodeToString()).getString("e")

    /** Null means that the server does not have it (any more). */
    suspend fun fetchFile(pairing: Pairing, id: String): ByteArray? = call(pairing, "GET", "file/${pairing.role}/$id", null, 30_000)

    suspend fun removeFile(pairing: Pairing, id: String) {
        call(pairing, "DELETE", "file/${pairing.role}/$id", null)
    }

    suspend fun clearMail(pairing: Pairing) {
        call(pairing, "DELETE", "mail/${pairing.role}", null)
        call(pairing, "DELETE", "mail/${pairing.partnerRole}", null)
    }

    private const val OLD_SERVER = "The server needs the update for photos"
    private val threads = Executors.newCachedThreadPool()

    /** Cancelling closes the connection at once, even while it waits for an answer. */
    private suspend fun call(
        p: Pairing, method: String, slot: String, body: ByteArray?, timeout: Int = 15_000, topic: String? = null,
    ): ByteArray? = suspendCancellableCoroutine { waiting ->
        val c = URL("${p.url}/v1/$slot").openConnection() as HttpURLConnection
        waiting.invokeOnCancellation { threads.execute { c.disconnect() } }
        threads.execute { waiting.resumeWith(runCatching { exchange(c, p, method, slot, body, timeout, topic) }) }
    }

    private fun exchange(
        c: HttpURLConnection, p: Pairing, method: String, slot: String, body: ByteArray?, timeout: Int, topic: String?,
    ): ByteArray? {
        var reusable = false
        try {
            c.requestMethod = method
            c.connectTimeout = 15_000
            c.readTimeout = timeout
            c.instanceFollowRedirects = false
            c.setRequestProperty("Authorization", "Bearer ${p.token}")
            if (topic != null) c.setRequestProperty("X-Notify", topic)
            if (body != null) {
                c.doOutput = true
                c.setFixedLengthStreamingMode(body.size)
                c.setRequestProperty("Content-Type", if (slot.startsWith("file/")) "application/octet-stream" else "application/json")
                c.outputStream.use { it.write(body) }
            }
            return when (val code = c.responseCode) {
                200 -> c.inputStream.use { it.readBytes() }.also { reusable = true }
                404 -> if (method == "GET") null else throw Refused(
                    when {
                        slot.startsWith("mail/") -> "The server needs the update for messages"
                        slot.startsWith("file/") -> OLD_SERVER
                        else -> "Server address is wrong (404)"
                    },
                    404,
                )
                413 -> throw Refused(if (slot.startsWith("file/")) OLD_SERVER else "Server answered with error 413", 413)
                401 -> throw Refused("Server rejected the access token")
                507 -> throw Refused("Too many messages are waiting for the other phone", 507)
                else -> throw Refused("Server answered with error $code", code)
            }
        } finally {
            if (!reusable) c.disconnect() // otherwise the next request saves the battery a new connection
        }
    }
}

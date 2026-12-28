package app.twopin.duo

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** The server answered, but not with what was asked for. */
class Refused(message: String, val code: Int = 0) : IOException(message)

object Api {
    class Envelope(val id: String, val blob: String)
    class Mailbox(val epoch: String, val waiting: List<Envelope>)

    suspend fun send(pairing: Pairing, position: Position) {
        val body = JSONObject().put("d", Sealed.seal(position, pairing.key, pairing.role)).toString()
        call(pairing, "PUT", pairing.role, body)
    }

    /** Null means the other phone is not sharing right now. */
    suspend fun fetchPartner(pairing: Pairing): Position? {
        val answer = call(pairing, "GET", pairing.partnerRole, null) ?: return null
        return Sealed.open(JSONObject(answer).getString("d"), pairing.key, pairing.partnerRole)
    }

    suspend fun removeMine(pairing: Pairing) {
        call(pairing, "DELETE", pairing.role, null)
    }

    /** Answers at once if messages are waiting, otherwise after up to [wait] seconds. */
    suspend fun fetchMail(pairing: Pairing, wait: Int): Mailbox {
        val answer = call(pairing, "GET", "mail/${pairing.role}?wait=$wait", null, 15_000 + wait * 1000)
            ?: throw Refused("The server needs the update for messages")
        val json = JSONObject(answer)
        val list = json.getJSONArray("m")
        return Mailbox(
            json.getString("e"),
            List(list.length()) { i -> list.getJSONObject(i).let { Envelope(it.getString("id"), it.getString("d")) } },
        )
    }

    /** Puts a sealed message into the other phone's mailbox. Returns the epoch of the server. */
    suspend fun putMail(pairing: Pairing, id: String, blob: String): String {
        val body = JSONObject().put("d", blob).toString()
        return JSONObject(call(pairing, "PUT", "mail/${pairing.partnerRole}/$id", body)!!).getString("e")
    }

    /** Removes a message this phone has stored. */
    suspend fun removeMail(pairing: Pairing, id: String) {
        call(pairing, "DELETE", "mail/${pairing.role}/$id", null)
    }

    suspend fun clearMail(pairing: Pairing) {
        call(pairing, "DELETE", "mail/${pairing.role}", null)
        call(pairing, "DELETE", "mail/${pairing.partnerRole}", null)
    }

    private suspend fun call(p: Pairing, method: String, slot: String, body: String?, timeout: Int = 15_000): String? =
        withContext(Dispatchers.IO) {
            val c = URL("${p.url}/v1/$slot").openConnection() as HttpURLConnection
            try {
                c.requestMethod = method
                c.connectTimeout = 15_000
                c.readTimeout = timeout
                c.instanceFollowRedirects = false
                c.setRequestProperty("Authorization", "Bearer ${p.token}")
                if (body != null) {
                    c.doOutput = true
                    c.setRequestProperty("Content-Type", "application/json")
                    c.outputStream.use { it.write(body.toByteArray()) }
                }
                when (val code = c.responseCode) {
                    200 -> c.inputStream.use { it.readBytes().decodeToString() }
                    404 -> if (method == "GET") null else 
                        throw Refused(
                            if (slot.startsWith("mail/")) "The server needs the update for messages" else "Server address is wrong (404)",
                        )
                    401 -> throw Refused("Server rejected the access token")
                    507 -> throw Refused("Too many messages are waiting for the other phone", 507)
                    else -> throw Refused("Server answered with error $code", code)
                }
            } finally {
                c.disconnect()
            }
        }
}

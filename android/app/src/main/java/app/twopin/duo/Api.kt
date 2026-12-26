package app.twopin.duo

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

object Api {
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

    private suspend fun call(p: Pairing, method: String, slot: String, body: String?): String? =
        withContext(Dispatchers.IO) {
            val c = URL("${p.url}/v1/$slot").openConnection() as HttpURLConnection
            try {
                c.requestMethod = method
                c.connectTimeout = 15_000
                c.readTimeout = 15_000
                c.instanceFollowRedirects = false
                c.setRequestProperty("Authorization", "Bearer ${p.token}")
                if (body != null) {
                    c.doOutput = true
                    c.setRequestProperty("Content-Type", "application/json")
                    c.outputStream.use { it.write(body.toByteArray()) }
                }
                when (val code = c.responseCode) {
                    200 -> c.inputStream.use { it.readBytes().decodeToString() }
                    404 -> if (method == "GET") null else throw IOException("Server address is wrong (404)")
                    401 -> throw IOException("Server rejected the access token")
                    else -> throw IOException("Server answered with error $code")
                }
            } finally {
                c.disconnect()
            }
        }
}

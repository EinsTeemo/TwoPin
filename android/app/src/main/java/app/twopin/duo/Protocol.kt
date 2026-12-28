package app.twopin.duo

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Everything both phones must agree on. Keep in sync with Protocol.swift. */

/** role is this phone's slot on the server: "a" created the pairing, "b" joined it. */
data class Pairing(val url: String, val token: String, val key: ByteArray, val role: String) {
    val partnerRole get() = if (role == "a") "b" else "a"

    /** The code the first phone shows and the second phone pastes. */
    fun code(): String {
        val json = JSONObject().put("u", url).put("t", token).put("k", b64url(key)).toString()
        return PREFIX + b64url(json.toByteArray())
    }

    companion object {
        private const val PREFIX = "twopin1."

        fun create(serverAddress: String, token: String): Pairing {
            require(token.trim().length >= 32) { "The access token looks incomplete." }
            val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
            return Pairing(cleanUrl(serverAddress), token.trim(), key, "a")
        }

        fun join(code: String): Pairing {
            val text = code.filterNot { it.isWhitespace() }
            require(text.startsWith(PREFIX)) { "This is not a TwoPin pairing code." }
            try {
                val json = JSONObject(String(Base64.getUrlDecoder().decode(text.removePrefix(PREFIX))))
                val key = Base64.getUrlDecoder().decode(json.getString("k"))
                require(key.size == 32)
                return Pairing(cleanUrl(json.getString("u")), json.getString("t"), key, "b")
            } catch (e: Exception) {
                throw IllegalArgumentException("The pairing code is damaged or incomplete.")
            }
        }

        private fun b64url(b: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(b)

        /** HTTPS is required; plain HTTP is accepted only for a test server on the same computer. */
        fun cleanUrl(input: String): String {
            var s = input.trim().trimEnd('/')
            if (!s.contains("://")) s = "https://$s"
            val uri = runCatching { URI(s) }.getOrNull()
            val local = uri?.host == "127.0.0.1"
            require(uri?.host != null && (uri.scheme == "https" || (uri.scheme == "http" && local))) {
                "Enter the server address as https://…"
            }
            return s
        }
    }
}

data class Position(
    val name: String,
    val lat: Double,
    val lon: Double,
    val accuracy: Double,
    val time: Long,
    /** 0 means battery saver on an iPhone: sent on movement, not at fixed times. */
    val everyMinutes: Int,
) {
    /** True once about two updates in a row are missing. */
    fun isOverdue(now: Long) = everyMinutes > 0 && now - time > everyMinutes * 120 + 60
}

/** What travels through the mailbox of the other phone. */
sealed interface Mail {
    data class Text(val from: String, val text: String, val time: Long) : Mail

    /** Confirms that these messages are stored on the receiving phone. */
    data class Got(val ids: List<String>) : Mail
}

/** AES-256-GCM, laid out as base64(nonce 12 | ciphertext | tag 16). */
object Sealed {
    private fun aad(role: String) = "twopin1:$role".toByteArray()

    /** Bound to sender and id, so the server cannot return a message to its sender or repeat it under a new id. */
    private fun mailAad(role: String, id: String) = "twopin1:mail:$role:$id".toByteArray()

    /** HKDF-SHA256 without salt: messages get their own key, separate from the one for positions. */
    private fun mailKey(key: ByteArray): ByteArray {
        fun hmac(k: ByteArray, data: ByteArray) =
            Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(k, "HmacSHA256")); doFinal(data) }
        return hmac(hmac(ByteArray(32), key), "twopin1:mail".toByteArray() + 1)
    }

    fun seal(p: Position, key: ByteArray, role: String): String {
        val json = JSONObject()
            .put("name", p.name).put("lat", p.lat).put("lon", p.lon)
            .put("acc", p.accuracy).put("ts", p.time).put("every", p.everyMinutes)
        return encrypt(json, key, aad(role))
    }

    fun sealMail(m: Mail, key: ByteArray, role: String, id: String): String {
        val json = when (m) {
            is Mail.Text -> JSONObject().put("kind", "text").put("from", m.from).put("text", m.text).put("ts", m.time)
            is Mail.Got -> JSONObject().put("kind", "got").put("ids", JSONArray(m.ids))
        }
        return encrypt(json, mailKey(key), mailAad(role, id))
    }

    /** Null means a kind of message that this version does not know. */
    fun openMail(blob: String, key: ByteArray, role: String, id: String): Mail? {
        val j = decrypt(blob, mailKey(key), mailAad(role, id))
        return when (j.getString("kind")) {
            "text" -> Mail.Text(j.getString("from"), j.getString("text"), j.getLong("ts"))
            "got" -> j.getJSONArray("ids").let { ids -> Mail.Got(List(ids.length()) { ids.getString(it) }) }
            else -> null
        }
    }

    private fun encrypt(json: JSONObject, key: ByteArray, aad: ByteArray): String {
        val nonce = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad)
        return Base64.getEncoder().encodeToString(nonce + cipher.doFinal(json.toString().toByteArray()))
    }

    private fun decrypt(blob: String, key: ByteArray, aad: ByteArray): JSONObject {
        val raw = Base64.getDecoder().decode(blob)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, raw, 0, 12))
        cipher.updateAAD(aad)
        return JSONObject(String(cipher.doFinal(raw, 12, raw.size - 12)))
    }

    fun open(blob: String, key: ByteArray, role: String): Position {
        val j = decrypt(blob, key, aad(role))
        return Position(
            j.getString("name"), j.getDouble("lat"), j.getDouble("lon"),
            j.getDouble("acc"), j.getLong("ts"), j.getInt("every"),
        )
    }
}

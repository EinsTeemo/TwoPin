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

/** What travels through the mailbox of the other phone. push: the sender wants to be alerted through ntfy. */
sealed interface Mail {
    val push: Boolean

    data class Text(val from: String, val text: String, val time: Long, override val push: Boolean = false) : Mail

    /** Confirms that these messages are stored on the receiving phone. */
    data class Got(val ids: List<String>, override val push: Boolean = false) : Mail

    fun bytes(): ByteArray = when (this) {
        is Text -> JSONObject().put("kind", "text").put("from", from).put("text", text).put("ts", time)
        is Got -> JSONObject().put("kind", "got").put("ids", JSONArray(ids))
    }.put("push", push).toString().toByteArray()

    companion object {
        /** Null means a kind of message that this version does not know. */
        fun from(bytes: ByteArray): Mail? {
            val j = JSONObject(String(bytes))
            val push = j.optBoolean("push")
            return when (j.getString("kind")) {
                "text" -> Text(j.getString("from"), j.getString("text"), j.getLong("ts"), push)
                "got" -> j.getJSONArray("ids").let { ids -> Got(List(ids.length()) { ids.getString(it) }, push) }
                else -> null
            }
        }
    }
}

/** AES-256-GCM, laid out as base64(nonce 12 | ciphertext | tag 16). */
object Sealed {
    private fun aad(role: String) = "twopin1:$role".toByteArray()

    /** Bound to sender and id, so the server cannot return a message to its sender or repeat it under a new id. */
    private fun mailAad(role: String, id: String) = "twopin2:mail:$role:$id".toByteArray()

    /** Messages get their own key, separate from the one for positions. */
    private fun mailKey(key: ByteArray) = hkdf(key, ByteArray(32), "twopin2:mail", 32)

    fun hmac(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(data) }

    fun hkdf(input: ByteArray, salt: ByteArray, info: String, count: Int): ByteArray {
        val prk = hmac(salt, input)
        var block = ByteArray(0)
        var out = ByteArray(0)
        var i = 1
        while (out.size < count) {
            block = hmac(prk, block + info.toByteArray() + i++.toByte())
            out += block
        }
        return out.copyOf(count)
    }

    /** The name under which ntfy reaches the phone with this role. Both phones know it, and it gives nothing away. */
    fun topic(key: ByteArray, role: String) =
        "twopin-" + hkdf(key, ByteArray(32), "twopin2:ntfy:$role", 16).joinToString("") { "%02x".format(it) }

    /** Every packet is filled up with spaces to one of these sizes, which hides its real length. */
    private val SIZES = listOf(512, 1024, 2048, 5800)

    /** The longest [Mail] that fits. */
    const val MAX_MAIL = 4000

    /** The outer layer around every packet. It hides who is at which point of the conversation. */
    fun wrap(packet: JSONObject, key: ByteArray, role: String, id: String): String {
        val plain = packet.toString().toByteArray()
        val size = SIZES.first { it >= plain.size }
        return lock(plain + ByteArray(size - plain.size) { 32 }, mailKey(key), mailAad(role, id))
    }

    fun unwrap(blob: String, key: ByteArray, role: String, id: String) =
        JSONObject(String(unlock(blob, mailKey(key), mailAad(role, id))))

    fun seal(p: Position, key: ByteArray, role: String): String {
        val json = JSONObject()
            .put("name", p.name).put("lat", p.lat).put("lon", p.lon)
            .put("acc", p.accuracy).put("ts", p.time).put("every", p.everyMinutes)
        return lock(json.toString().toByteArray(), key, aad(role))
    }

    fun lock(plain: ByteArray, key: ByteArray, aad: ByteArray): String {
        val nonce = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad)
        return Base64.getEncoder().encodeToString(nonce + cipher.doFinal(plain))
    }

    fun unlock(blob: String, key: ByteArray, aad: ByteArray): ByteArray {
        val raw = Base64.getDecoder().decode(blob)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, raw, 0, 12))
        cipher.updateAAD(aad)
        return cipher.doFinal(raw, 12, raw.size - 12)
    }

    fun open(blob: String, key: ByteArray, role: String): Position {
        val j = JSONObject(String(unlock(blob, key, aad(role))))
        return Position(
            j.getString("name"), j.getDouble("lat"), j.getDouble("lon"),
            j.getDouble("acc"), j.getLong("ts"), j.getInt("every"),
        )
    }
}

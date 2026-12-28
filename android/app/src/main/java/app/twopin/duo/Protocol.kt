package app.twopin.duo

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.nio.ByteBuffer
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

/**
 * A photo or GIF of a message. Either a file with its own [id] and [key], which passes through the server encrypted,
 * or a GIF from KLIPY with its [url], which both phones load directly from there.
 */
data class Media(val id: String?, val key: String?, val url: String?, val w: Int, val h: Int, val gif: Boolean = false) {
    fun json(): JSONObject = JSONObject().put("id", id).put("key", key).put("url", url).put("w", w).put("h", h).put("gif", gif)

    companion object {
        private val ID = Regex("[0-9a-f]{32}")

        /** Null if anything about it is not as expected. The id becomes a file name, and the address is opened. */
        fun from(j: JSONObject): Media? {
            val m = Media(
                j.optString("id").ifEmpty { null }, j.optString("key").ifEmpty { null }, j.optString("url").ifEmpty { null },
                j.optInt("w"), j.optInt("h"), j.optBoolean("gif"),
            )
            val file = m.id?.matches(ID) == true && runCatching { Base64.getDecoder().decode(m.key).size == 32 }.getOrDefault(false)
            return m.takeIf { m.w in 1..100_000 && m.h in 1..100_000 && if (m.url == null) file else m.id == null && isKlipy(m.url) }
        }

        fun isKlipy(url: String): Boolean {
            val u = runCatching { URI(url) }.getOrNull() ?: return false
            return u.scheme == "https" && u.host?.endsWith(".klipy.com") == true && u.port == -1 && u.userInfo == null
        }
    }
}

/** What travels through the mailbox of the other phone. push: the sender wants to be alerted through ntfy. */
sealed interface Mail {
    val push: Boolean

    /**
     * A message of the chat, or something that is delivered like one but not shown as one. See [kind]:
     * [FACE] is the sender's profile photo (none: removed), [PIN] pins or unpins the message [ref],
     * and [KEY] is the access key for KLIPY.
     */
    data class Text(
        val from: String, val text: String, val time: Long, override val push: Boolean = false,
        val kind: String = TEXT, val media: Media? = null, val ref: String? = null, val on: Boolean = false,
    ) : Mail

    /** Confirms that these messages are stored on the receiving phone. */
    data class Got(val ids: List<String>, override val push: Boolean = false) : Mail

    fun bytes(): ByteArray = when (this) {
        is Text -> JSONObject().put("kind", kind).put("from", from).put("text", text).put("ts", time)
            .put("media", media?.json()).put("ref", ref).put("on", if (kind == PIN) on else null)
        is Got -> JSONObject().put("kind", "got").put("ids", JSONArray(ids))
    }.put("push", push).toString().toByteArray()

    companion object {
        const val TEXT = "text"
        const val FACE = "face"
        const val PIN = "pin"
        const val KEY = "key"

        /** Null means a kind of message that this version does not know. */
        fun from(bytes: ByteArray): Mail? {
            val j = JSONObject(String(bytes))
            val push = j.optBoolean("push")
            return when (val kind = j.getString("kind")) {
                TEXT, FACE, PIN, KEY -> Text(
                    j.getString("from"), j.optString("text"), j.getLong("ts"), push, kind,
                    j.optJSONObject("media")?.let(Media::from), j.optString("ref").ifEmpty { null }, j.optBoolean("on"),
                )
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

    private const val BLOCK = 65536

    /** The largest photo or GIF. The server accepts 8 MiB, with padding and encryption. */
    const val MAX_FILE = 127 * BLOCK - 4

    /** Each file has a random key of its own. Its size is rounded up to a multiple of 64 KiB. */
    fun lockFile(data: ByteArray, m: Media): ByteArray {
        val plain = ByteBuffer.allocate((data.size + 4 + BLOCK - 1) / BLOCK * BLOCK).putInt(data.size).put(data).array()
        return lockRaw(plain, Base64.getDecoder().decode(m.key), "twopin2:file:${m.id}".toByteArray())
    }

    fun unlockFile(raw: ByteArray, m: Media): ByteArray {
        val plain = unlockRaw(raw, Base64.getDecoder().decode(m.key), "twopin2:file:${m.id}".toByteArray())
        val size = ByteBuffer.wrap(plain).int
        require(size in 0..plain.size - 4)
        return plain.copyOfRange(4, 4 + size)
    }

    fun lock(plain: ByteArray, key: ByteArray, aad: ByteArray): String = Base64.getEncoder().encodeToString(lockRaw(plain, key, aad))

    fun unlock(blob: String, key: ByteArray, aad: ByteArray): ByteArray = unlockRaw(Base64.getDecoder().decode(blob), key, aad)

    private fun lockRaw(plain: ByteArray, key: ByteArray, aad: ByteArray): ByteArray {
        val nonce = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad)
        return nonce + cipher.doFinal(plain)
    }

    private fun unlockRaw(raw: ByteArray, key: ByteArray, aad: ByteArray): ByteArray {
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

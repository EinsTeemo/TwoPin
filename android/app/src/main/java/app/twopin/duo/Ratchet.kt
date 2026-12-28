package app.twopin.duo

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.crypto.KeyAgreement

/**
 * The keys of the chat, after Signal's Double Ratchet (https://signal.org/docs/specifications/doubleratchet/).
 * Every message gets its own key, which is deleted after use. The pairing code only proves who is who.
 * Built from P-256, HKDF-SHA256, HMAC-SHA256 and AES-256-GCM. Keep in sync with Ratchet.swift.
 */

private fun b64(b: ByteArray): String = Base64.getEncoder().encodeToString(b)
private fun raw(s: String): ByteArray = Base64.getDecoder().decode(s)

/** pub is the X9.63 point, priv is only ever read on this phone. Both base64. */
data class KeyPair(val pub: String, val priv: String) {
    fun json(): JSONObject = JSONObject().put("pub", pub).put("priv", priv)

    companion object {
        fun from(j: JSONObject) = KeyPair(j.getString("pub"), j.getString("priv"))
    }
}

object Curve {
    private val P256: ECParameterSpec = AlgorithmParameters.getInstance("EC")
        .apply { init(ECGenParameterSpec("secp256r1")) }.getParameterSpec(ECParameterSpec::class.java)

    fun newPair(): KeyPair {
        val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        fun fixed(i: BigInteger) = i.toByteArray().let { b -> ByteArray(32) { b.getOrElse(b.size - 32 + it) { 0 } } }
        val w = (pair.public as ECPublicKey).w
        return KeyPair(b64(byteArrayOf(4) + fixed(w.affineX) + fixed(w.affineY)), b64(pair.private.encoded))
    }

    fun agree(own: KeyPair, theirs: String): ByteArray {
        val p = raw(theirs)
        require(p.size == 65 && p[0] == 4.toByte())
        val point = ECPoint(BigInteger(1, p.copyOfRange(1, 33)), BigInteger(1, p.copyOfRange(33, 65)))
        val keys = KeyFactory.getInstance("EC")
        return KeyAgreement.getInstance("ECDH").run {
            init(keys.generatePrivate(PKCS8EncodedKeySpec(raw(own.priv))))
            doPhase(keys.generatePublic(ECPublicKeySpec(point, P256)), true)
            generateSecret()
        }
    }
}

/** The key of a message that was announced but has not arrived yet. */
data class Skipped(val pub: String, val n: Int, val key: String, val time: Long)

/** One state of the ratchet. Sealing and opening return the next state, which must be stored before anything is sent. */
data class Session(
    val id: String,
    val root: String,
    val own: KeyPair,
    val theirs: String?,
    val sendKey: String,
    val receiveKey: String?,
    val sent: Int = 0,
    val received: Int = 0,
    /** Messages sent with the previous key pair. */
    val before: Int = 0,
    val skipped: List<Skipped> = emptyList(),
) {
    fun seal(plain: ByteArray, role: String, mailId: String): Pair<Session, JSONObject> {
        val c = Sealed.lock(plain, messageKey(sendKey), aad(role, mailId, id, own.pub, before, sent))
        val packet = JSONObject().put("k", "msg").put("s", id).put("p", own.pub).put("pn", before).put("n", sent).put("c", c)
        return copy(sendKey = nextKey(sendKey), sent = sent + 1) to packet
    }

    /** Throws if the message cannot be opened. This state stays valid then. */
    fun open(packet: JSONObject, role: String, mailId: String, now: Long): Pair<Session, ByteArray> {
        val pub = packet.getString("p")
        val pn = packet.getInt("pn")
        val n = packet.getInt("n")
        fun unlock(key: ByteArray) = Sealed.unlock(packet.getString("c"), key, aad(role, mailId, id, pub, pn, n))

        skipped.find { it.pub == pub && it.n == n }?.let { return copy(skipped = skipped - it) to unlock(raw(it.key)) }
        var s = this
        if (pub != theirs) s = s.skipTo(pn, now).turn(pub)
        s = s.skipTo(n, now)
        val key = s.receiveKey!!
        val plain = unlock(messageKey(key))
        val kept = s.skipped.filter { now - it.time < SKIPPED_AGE }.takeLast(MAX_SKIPPED * 2)
        return s.copy(receiveKey = nextKey(key), received = n + 1, skipped = kept) to plain
    }

    private fun skipTo(n: Int, now: Long): Session {
        var key = receiveKey ?: return this
        require(n >= received && n - received <= MAX_SKIPPED) { "Unexpected message number" }
        val more = (received until n).map { i -> Skipped(theirs!!, i, b64(messageKey(key)), now).also { key = nextKey(key) } }
        return copy(receiveKey = key, received = n, skipped = skipped + more)
    }

    /** The other phone has a new key pair: both directions get new keys. */
    private fun turn(pub: String): Session {
        val (r1, receive) = step(root, Curve.agree(own, pub))
        val fresh = Curve.newPair()
        val (r2, send) = step(r1, Curve.agree(fresh, pub))
        return copy(
            root = r2, own = fresh, theirs = pub, sendKey = send, receiveKey = receive,
            before = sent, sent = 0, received = 0,
        )
    }

    fun json(): JSONObject = JSONObject().put("id", id).put("root", root).put("own", own.json()).put("theirs", theirs)
        .put("send", sendKey).put("receive", receiveKey).put("sent", sent).put("received", received).put("before", before)
        .put("skipped", JSONArray(skipped.map { JSONObject().put("pub", it.pub).put("n", it.n).put("key", it.key).put("time", it.time) }))

    companion object {
        private const val MAX_SKIPPED = 1000
        private const val SKIPPED_AGE = 30 * 24 * 3600L

        /** own and theirs are the key pairs of the handshake. role is this phone's. */
        fun begin(own: KeyPair, theirs: String, pairingKey: ByteArray, role: String): Session {
            val (a, b) = if (role == "a") own.pub to theirs else theirs to own.pub
            val shared = Sealed.hkdf(
                Curve.agree(own, theirs), Sealed.hkdf(pairingKey, ByteArray(32), "twopin2:auth", 32), "twopin2:session:$a:$b", 64,
            )
            val root = b64(shared.copyOfRange(0, 32))
            val first = b64(shared.copyOfRange(32, 64)) // b can write before it has heard from a
            val id = MessageDigest.getInstance("SHA-256").digest("twopin2:id:$a:$b".toByteArray())
                .take(8).joinToString("") { "%02x".format(it) }
            if (role == "b") return Session(id, root, own, null, first, null)
            val fresh = Curve.newPair()
            val (next, send) = step(root, Curve.agree(fresh, theirs))
            return Session(id, next, fresh, theirs, send, first)
        }

        fun from(j: JSONObject): Session {
            val list = j.getJSONArray("skipped")
            return Session(
                j.getString("id"), j.getString("root"), KeyPair.from(j.getJSONObject("own")),
                j.optString("theirs").ifEmpty { null }, j.getString("send"), j.optString("receive").ifEmpty { null },
                j.getInt("sent"), j.getInt("received"), j.getInt("before"),
                List(list.length()) { i ->
                    list.getJSONObject(i).let { Skipped(it.getString("pub"), it.getInt("n"), it.getString("key"), it.getLong("time")) }
                },
            )
        }

        private fun aad(role: String, mailId: String, id: String, pub: String, pn: Int, n: Int) =
            "twopin2:msg:$role:$mailId:$id:$pub:$pn:$n".toByteArray()

        private fun messageKey(chain: String) = Sealed.hmac(raw(chain), byteArrayOf(1))
        private fun nextKey(chain: String) = b64(Sealed.hmac(raw(chain), byteArrayOf(2)))

        private fun step(root: String, agreed: ByteArray): Pair<String, String> {
            val out = Sealed.hkdf(agreed, raw(root), "twopin2:root", 64)
            return b64(out.copyOfRange(0, 32)) to b64(out.copyOfRange(32, 64))
        }
    }
}

/** A handshake packet for the other phone. Uploaded again until it has done its job. */
data class Hello(val id: String, val packet: String, val epoch: String? = null, val uploaded: Long = 0)

/**
 * Agrees on a session. Only phone a starts one: a "start", b "reply". A phone b without a session sends "ask".
 * All packets are sealed with the pairing key, so nobody without the code can take part.
 */
data class Keys(
    val session: Session? = null,
    /** Still opens messages that were on their way when the session changed. */
    val old: Session? = null,
    /** Phone a: the key pair in the start that was not answered yet. */
    val pending: KeyPair? = null,
    val hello: Hello? = null,
    /** Phone b: its newest request. Phone a: the newest one it has answered. */
    val ask: String = "",
    /** Phone b: starts it has already answered. */
    val answered: List<String> = emptyList(),
) {
    fun prepared(role: String, newId: () -> String): Keys =
        if (session != null || hello != null) this else renew(role, newId, "")

    /** Requests a new session. broken is the session that no longer works, or empty if this phone has none. */
    fun renew(role: String, newId: () -> String, broken: String): Keys = when {
        role == "a" -> if (pending != null) this else {
            val pair = Curve.newPair()
            copy(pending = pair, hello = Hello(newId(), JSONObject().put("k", "start").put("pub", pair.pub).toString()))
        }
        hello != null -> this
        else -> newId().let { n ->
            copy(ask = n, hello = Hello(newId(), JSONObject().put("k", "ask").put("n", n).put("s", broken).toString()))
        }
    }

    /** Handles start, reply and ask. */
    fun take(packet: JSONObject, pairingKey: ByteArray, role: String, newId: () -> String): Keys {
        when (packet.getString("k")) {
            "start" -> {
                val pub = packet.getString("pub")
                if (role != "b" || pub in answered) return this
                val pair = Curve.newPair()
                val reply = JSONObject().put("k", "reply").put("pub", pair.pub).put("re", pub).put("n", ask)
                return copy(
                    session = Session.begin(pair, pub, pairingKey, role), old = session,
                    hello = Hello(newId(), reply.toString()), answered = (answered + pub).takeLast(50),
                )
            }
            "reply" -> {
                val pair = pending
                if (role != "a" || pair == null || packet.getString("re") != pair.pub) return this
                return copy(
                    session = Session.begin(pair, packet.getString("pub"), pairingKey, role), old = session,
                    pending = null, hello = null, ask = packet.getString("n"),
                )
            }
            "ask" -> {
                if (role != "a") return this
                // The start may have been lost together with the other phone's data.
                if (pending != null) return copy(hello = hello?.copy(epoch = null))
                val broken = packet.getString("s")
                val needed = session == null || if (broken.isEmpty()) packet.getString("n") != ask else broken == session.id
                return if (needed) renew(role, newId, "") else this
            }
            else -> return this
        }
    }

    /** role is the sender's. Null means that the message belongs to a session this phone does not have. */
    fun open(packet: JSONObject, role: String, mailId: String, now: Long): Pair<Keys, ByteArray>? {
        val id = packet.getString("s")
        if (id == session?.id) {
            val (next, plain) = session.open(packet, role, mailId, now)
            // Phone a uses the session, so phone b's reply has arrived.
            return copy(session = next, hello = if (role == "a") null else hello) to plain
        }
        if (id == old?.id) return old.open(packet, role, mailId, now).let { (next, plain) -> copy(old = next) to plain }
        return null
    }

    /** True for a message of a known session whose key was already used. */
    fun passed(packet: JSONObject): Boolean {
        val s = listOfNotNull(session, old).find { it.id == packet.optString("s") } ?: return false
        return packet.optString("p") == s.theirs && packet.optInt("n") < s.received
    }

    fun json(): JSONObject = JSONObject().put("session", session?.json()).put("old", old?.json()).put("pending", pending?.json())
        .put("ask", ask).put("answered", JSONArray(answered))
        .put("hello", hello?.let { JSONObject().put("id", it.id).put("packet", it.packet).put("epoch", it.epoch).put("uploaded", it.uploaded) })

    companion object {
        fun from(j: JSONObject): Keys {
            val done = j.getJSONArray("answered")
            return Keys(
                j.optJSONObject("session")?.let(Session::from), j.optJSONObject("old")?.let(Session::from),
                j.optJSONObject("pending")?.let(KeyPair::from),
                j.optJSONObject("hello")?.let {
                    Hello(it.getString("id"), it.getString("packet"), it.optString("epoch").ifEmpty { null }, it.getLong("uploaded"))
                },
                j.getString("ask"), List(done.length()) { done.getString(it) },
            )
        }
    }
}

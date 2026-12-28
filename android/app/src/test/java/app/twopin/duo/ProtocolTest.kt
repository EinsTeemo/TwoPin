package app.twopin.duo

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID
import kotlin.random.Random

class ProtocolTest {
    private val key = ByteArray(32) { it.toByte() }
    private val here = Position("Ünal", 12.345678, -98.765432, 12.5, 1_798_274_880, 5)

    @Test fun sealAndOpen() {
        assertEquals(here, Sealed.open(Sealed.seal(here, key, "a"), key, "a"))
    }

    @Test fun rejectsWrongSlotKeyAndTampering() {
        val blob = Sealed.seal(here, key, "a")
        assertThrows(Exception::class.java) { Sealed.open(blob, key, "b") }
        assertThrows(Exception::class.java) { Sealed.open(blob, ByteArray(32), "a") }
        assertThrows(Exception::class.java) { Sealed.open("AAAA" + blob.drop(4), key, "a") }
    }

    @Test fun wrapHidesLengthAndIsBound() {
        val id = newId()
        val blob = Sealed.wrap(JSONObject().put("k", "x"), key, "a", id)
        assertEquals(blob.length, Sealed.wrap(JSONObject().put("k", "x".repeat(400)), key, "a", id).length)
        assertEquals("x", Sealed.unwrap(blob, key, "a", id).getString("k"))
        assertThrows(Exception::class.java) { Sealed.unwrap(blob, key, "b", id) }
        assertThrows(Exception::class.java) { Sealed.unwrap(blob, key, "a", id.reversed()) }
        assertThrows(Exception::class.java) { Sealed.unwrap(blob, ByteArray(32), "a", id) }
        val phones = Phones()
        val longest = phones.send("a", "/".repeat(Sealed.MAX_MAIL - 60))
        assertTrue(JSONObject().put("d", longest.second).toString().length < 8192)
        assertEquals(1, phones.receive("b", longest))
    }

    private fun newId() = UUID.randomUUID().toString().replace("-", "")

    /** Two phones with nothing but their stored state, and a server that may lose, repeat or reorder. */
    private inner class Phones(agree: Boolean = true) {
        val keys = mutableMapOf("a" to Keys(), "b" to Keys())

        init {
            if (agree) handshake()
        }

        fun other(role: String) = if (role == "a") "b" else "a"

        fun put(role: String, k: Keys) {
            keys[role] = Keys.from(JSONObject(k.json().toString())).also { assertEquals(k, it) }
        }

        fun hello(role: String): JSONObject? {
            put(role, keys[role]!!.prepared(role, ::newId))
            return keys[role]!!.hello?.let { JSONObject(it.packet) }
        }

        fun take(role: String, packet: JSONObject?) {
            if (packet != null) put(role, keys[role]!!.take(packet, key, role, ::newId))
        }

        fun handshake() = repeat(4) {
            val a = hello("a")
            val b = hello("b")
            take("a", b)
            take("b", a)
        }

        fun send(role: String, text: String): Pair<String, String> {
            val id = newId()
            val (next, packet) = keys[role]!!.session!!.seal(Mail.Text("N", text, 1).bytes(), role, id)
            put(role, keys[role]!!.copy(session = next))
            return id to Sealed.wrap(packet, key, role, id)
        }

        /** 1: opened, 0: no such session. */
        fun receive(role: String, mail: Pair<String, String>, text: String? = null): Int {
            val packet = Sealed.unwrap(mail.second, key, other(role), mail.first)
            val (next, plain) = keys[role]!!.open(packet, other(role), mail.first, 1000) ?: return 0
            put(role, next)
            if (text != null) assertEquals(Mail.Text("N", text, 1), Mail.from(plain))
            return 1
        }

        fun talk() = repeat(3) { i ->
            assertEquals(1, receive("b", send("a", "a$i"), "a$i"))
            assertEquals(1, receive("a", send("b", "b$i"), "b$i"))
        }
    }

    @Test fun chatWithLossRepeatsAndReordering() {
        val p = Phones()
        val early = List(3) { p.send("b", "early$it") } // b writes first
        assertEquals(1, p.receive("a", early[2], "early2"))
        p.talk()
        assertEquals(1, p.receive("a", early[0], "early0"))
        assertThrows(Exception::class.java) { p.receive("a", early[0]) } // each key works once
        val random = Random(7)
        val sent = mutableListOf<Triple<String, Pair<String, String>, String>>()
        repeat(400) { i ->
            val role = if (random.nextBoolean()) "a" else "b"
            sent += Triple(p.other(role), p.send(role, "m$i"), "m$i")
            if (random.nextInt(3) == 0) {
                sent.shuffle(random)
                val (to, mail, text) = sent.removeAt(0)
                assertEquals(1, p.receive(to, mail, text))
            }
        }
        for ((to, mail, text) in sent) assertEquals(1, p.receive(to, mail, text))
        assertEquals(1, p.receive("a", early[1], "early1"))
        assertTrue(p.keys.values.all { it.session!!.skipped.isEmpty() })
    }

    @Test fun keysChangeAndOldStateIsUseless() {
        val p = Phones()
        val mail = p.send("a", "secret")
        p.receive("b", mail)
        p.talk()
        // Someone with the pairing code and everything both phones store now cannot open the old message.
        for (role in listOf("a", "b")) {
            assertThrows(Exception::class.java) {
                p.keys[role]!!.open(Sealed.unwrap(mail.second, key, "a", mail.first), "a", mail.first, 1000)!!
            }
        }
        val own = p.keys["a"]!!.session!!.own
        p.talk()
        assertNotEquals(own, p.keys["a"]!!.session!!.own)
    }

    @Test fun losingAllDataHealsItself() {
        for (lost in listOf("a", "b")) {
            val p = Phones()
            p.talk()
            val stale = p.send(p.other(lost), "x")
            p.keys[lost] = Keys()
            assertEquals(0, p.receive(lost, stale))
            p.handshake()
            p.talk()
            assertEquals(p.keys["a"]!!.session!!.id, p.keys["b"]!!.session!!.id)
            val settled = p.keys["a"]!!.session!!.id
            p.handshake()
            assertEquals(settled, p.keys["a"]!!.session!!.id) // no endless renewing
        }
    }

    @Test fun lostHandshakesAndMessagesOnTheirWay() {
        val p = Phones(agree = false)
        val start = p.hello("a")
        p.take("b", start)
        p.keys["b"] = Keys() // b loses its data before the reply was sent
        p.handshake()
        p.take("b", start) // an old copy turns up
        p.handshake()
        p.talk()
        // b gives up on the session; a message sent before still arrives through the old one.
        val late = p.send("b", "late")
        p.put("b", p.keys["b"]!!.renew("b", ::newId, p.keys["b"]!!.session!!.id))
        val before = p.keys["a"]!!.session!!.id
        p.handshake()
        assertNotEquals(before, p.keys["a"]!!.session!!.id)
        assertEquals(1, p.receive("a", late, "late"))
        p.talk()
    }

    private val photo = Media("0123456789abcdef".repeat(2), java.util.Base64.getEncoder().encodeToString(ByteArray(32) { 7 }), null, 800, 600)

    @Test fun files() {
        for (size in listOf(0, 1, 65532, 65533, 300_000, Sealed.MAX_FILE)) {
            val data = ByteArray(size) { it.toByte() }
            val sealed = Sealed.lockFile(data, photo)
            assertEquals(28, sealed.size % 65536)
            assertTrue(sealed.size <= 8 * 1024 * 1024)
            assertArrayEquals(data, Sealed.unlockFile(sealed, photo))
        }
        val sealed = Sealed.lockFile(ByteArray(10), photo)
        assertThrows(Exception::class.java) { Sealed.unlockFile(sealed, photo.copy(id = "f".repeat(32))) }
        assertThrows(Exception::class.java) { Sealed.unlockFile(sealed.also { it[40]++ }, photo) }
    }

    @Test fun mediaIsChecked() {
        assertEquals(photo, Media.from(photo.json()))
        val gif = Media(null, null, "https://static.klipy.com/x/a.webp", 10, 10, true)
        assertEquals(gif, Media.from(gif.json()))
        for (bad in listOf(
            photo.copy(id = "../chat.json"), photo.copy(key = "AAAA"), photo.copy(key = null), photo.copy(w = 0),
            gif.copy(url = "http://static.klipy.com/a"), gif.copy(url = "https://klipy.com.example.com/a"),
            gif.copy(url = "https://x@static.klipy.com/a"), gif.copy(url = "file:///a"), gif.copy(id = photo.id),
        )) assertNull(Media.from(bad.json()))
    }

    @Test fun mailKinds() {
        for (m in listOf(
            Mail.Text("Sam", "Look", 5, media = photo), Mail.Text("Sam", "", 5, kind = Mail.FACE),
            Mail.Text("Sam", "", 5, kind = Mail.PIN, ref = "abc", on = true), Mail.Text("Sam", "k", 5, kind = Mail.KEY),
        )) assertEquals(m, Mail.from(m.bytes()))
        assertNull(Mail.from("""{"kind":"later"}""".toByteArray()))
    }

    @Test fun klipyAnswer() {
        fun f(name: String, w: Int) = """{"webp":{"url":"https://static.klipy.com/$name.webp","width":$w,"height":90,"size":1}}"""
        val page = Klipy.parse(
            """{"result":true,"data":{"data":[{"title":"Hi","file":{"hd":${f("hd", 400)},"md":${f("md", 300)},"sm":${f("sm", 100)}}},""" +
                """{"type":"ad"},{"title":"x","file":{"sm":{"webp":{"url":"https://example.com/a","width":1,"height":1}}}}],"has_next":true}}""",
        )
        assertTrue(page.more)
        assertEquals("https://static.klipy.com/sm.webp", page.gifs.single().small.url)
        assertEquals("https://static.klipy.com/md.webp", page.gifs.single().large.url)
    }

    @Test fun topicIsStable() {
        assertTrue(Sealed.topic(key, "a").matches(Regex("twopin-[0-9a-f]{32}")))
        assertNotEquals(Sealed.topic(key, "a"), Sealed.topic(key, "b"))
    }

    @Test fun pairingCodeRoundTrip() {
        val a = Pairing.create("loc.example.com/", "t".repeat(43))
        val b = Pairing.join(" " + a.code() + "\n")
        assertEquals("https://loc.example.com", b.url)
        assertEquals(a.token, b.token)
        assertArrayEquals(a.key, b.key)
        assertEquals("b", b.role)
        assertEquals("a", b.partnerRole)
        assertThrows(IllegalArgumentException::class.java) { Pairing.join(a.code().dropLast(9)) }
        assertThrows(IllegalArgumentException::class.java) { Pairing.join("hello") }
    }

    @Test fun onlyHttpsServers() {
        assertThrows(IllegalArgumentException::class.java) { Pairing.cleanUrl("http://loc.example.com") }
        assertThrows(IllegalArgumentException::class.java) { Pairing.cleanUrl("") }
        assertEquals("http://127.0.0.1:8787", Pairing.cleanUrl("http://127.0.0.1:8787"))
    }
}

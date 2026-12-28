package app.twopin.duo

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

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

    @Test fun mail() {
        val id = "0123456789abcdef".repeat(2)
        val text = Mail.Text("Ünal", "Hi \"you\"\n/ 👋🏽", 1_798_274_880)
        val got = Mail.Got(listOf(id, id))
        val blob = Sealed.sealMail(text, key, "a", id)
        assertEquals(text, Sealed.openMail(blob, key, "a", id))
        assertEquals(got, Sealed.openMail(Sealed.sealMail(got, key, "b", id), key, "b", id))
        assertThrows(Exception::class.java) { Sealed.openMail(blob, key, "b", id) }
        assertThrows(Exception::class.java) { Sealed.openMail(blob, key, "a", id.reversed()) }
        assertThrows(Exception::class.java) { Sealed.open(blob, key, "a") }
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

package yabrp.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerAddressTest {
    @Test
    fun `plain http works for private addresses and localhost`() {
        for (host in listOf("localhost", "127.0.0.1", "10.1.2.3", "172.16.0.1", "172.31.255.1", "192.168.1.10", "[::1]", "[fd12::1]", "[fe80::1]")) {
            assertEquals("http://$host:8080", serverUrl("http://$host:8080"))
        }
    }

    @Test
    fun `plain http is refused for every other address`() {
        for (host in listOf("8.8.8.8", "172.15.0.1", "172.32.0.1", "192.169.1.1", "100.64.0.1", "example.com", "10.0.0.1.example.com",
            "localhost.example.com", "10.1", "0x7f.0.0.1", "010.0.0.1", "[2001:db8::1]")) {
            assertThrows(host, BadAddress::class.java) { serverUrl("http://$host") }
        }
    }

    @Test
    fun `the refusal says what to do`() {
        val message = assertThrows(BadAddress::class.java) { serverUrl("http://example.com") }.message!!
        assertTrue(message, "https://" in message)
    }

    @Test
    fun `an address without a scheme gets http at home and https elsewhere`() {
        assertEquals("http://192.168.1.10:8080", serverUrl(" 192.168.1.10:8080 "))
        assertEquals("http://localhost:8080", serverUrl("localhost:8080"))
        assertEquals("https://yabrp.example.net", serverUrl("yabrp.example.net/"))
    }

    @Test
    fun `https works everywhere and keeps a path`() {
        assertEquals("https://example.com/yabrp", serverUrl("HTTPS://example.com/yabrp/"))
    }

    @Test
    fun `rubbish and hidden logins are refused`() {
        for (text in listOf("", "https://", "ftp://10.0.0.1", "http://10.0.0.1@example.com", "https://a b", "https://example.com?x=1", "https://example.com#x", "10.0.0.1:99999")) {
            assertThrows(text, BadAddress::class.java) { serverUrl(text) }
        }
    }
}

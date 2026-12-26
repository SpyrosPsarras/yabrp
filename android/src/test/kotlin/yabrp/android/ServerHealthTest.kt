package yabrp.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerHealthTest {
    @Test
    fun `a server that says ok is healthy`() {
        assertTrue(isHealthy("""{"status":"ok"}"""))
    }

    @Test
    fun `extra fields from a newer server are ignored`() {
        assertTrue(isHealthy("""{"status":"ok","version":"2"}"""))
    }

    @Test
    fun `any other status is not healthy`() {
        assertFalse(isHealthy("""{"status":"down"}"""))
    }

    @Test
    fun `a reply that is not from yabrp is not healthy`() {
        assertFalse(isHealthy("<html>Router login</html>"))
        assertFalse(isHealthy(""))
    }
}

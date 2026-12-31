package yabrp.android.drive

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import yabrp.android.Calls
import yabrp.android.MainThread
import yabrp.android.YabrpClient
import yabrp.android.network
import yabrp.shared.api.LiveSample
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** A low battery makes the app ask for the chargers ahead. Its answer comes some time later, and the driver can tap Ignore before it or after it. */
class IgnoreHoldsTest {
    private val main = MainThread()
    private val gate = CountDownLatch(1)
    private var works = true
    /** Answers side by side. TinyServer has one after the other, and then their order is a matter of luck. */
    private val threads = Executors.newCachedThreadPool()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = threads
        createContext("/") { call ->
            call.requestBody.readBytes()
            val good = "chargers" in call.requestURI.path && gate.await(20, TimeUnit.SECONDS) && works
            val text = (if (good) "[]" else """{"code":"SOURCE_UNAVAILABLE","message":"x"}""").toByteArray()
            call.sendResponseHeaders(if (good) 200 else 503, text.size.toLong())
            call.responseBody.use { it.write(text) }
        }
        start()
        network = Calls
    }
    private val drive = LiveDrive(CoroutineScope(SupervisorJob() + main), { YabrpClient("http://127.0.0.1:${server.address.port}", "") }, { "e-golf" }, {}) { utc }
    private val state get() = drive.state.value
    private var utc = 1_000.0

    @After
    fun close() { gate.countDown(); server.stop(0); threads.shutdown() }

    private fun fix(km: Double) { utc += 5; drive.add(at(km).let { LiveSample(utc, speed = 90.0, lat = it.lat, lon = it.lon) }) }

    /** The battery is so low that the next stop is out of reach, and the question about the chargers is on its way. */
    private fun low() {
        drive.start(roadPlan(chargerKm = 100, endKm = 180))
        for (i in 0..40) { fix(i * 0.125); main.run() }
        drive.type(10)
        main.run()
        assertTrue("${state.copy(plan = null)}", state.asks)
        assertEquals("nobody knows the chargers yet", 0, state.urgency!!.level)
    }

    /** After that of the new plan, which fails at the same time. Its own refresh would hide that this one has none. */
    private fun answer() {
        main.until({ !state.seeking }) { state.copy(plan = null) }
        assertEquals("only the chargers are still on their way", 0, state.urgency!!.level)
        gate.countDown()
        main.idle()
    }

    private fun holds() {
        assertFalse("after the tap: ${state.copy(plan = null)}", state.asks)
        fix(5.125)
        main.idle()
        assertFalse("with the next position: ${state.copy(plan = null)}", state.asks)
        assertTrue("the battery is still low", state.low != null)
    }

    @Test
    fun `Ignore holds when the chargers came just before it`() { low(); answer(); drive.ignore(); holds() }

    @Test
    fun `Ignore holds when the question about the chargers failed just before it`() { works = false; low(); answer(); drive.ignore(); holds() }

    @Test
    fun `Ignore holds when the question about the chargers fails after it`() { works = false; low(); drive.ignore(); answer(); holds() }

    @Test
    fun `a server that knows no charger ahead is news also after Ignore, once`() {
        low()
        drive.ignore()
        answer()
        assertTrue("${state.copy(plan = null)}", state.asks)
        assertEquals(NO_CHARGER_AHEAD, state.urgency!!.level)
        drive.ignore()
        holds()
    }
}

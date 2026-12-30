package yabrp.android.obd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import yabrp.shared.api.LiveSample

class FileDongleTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun read(line: String, extent: Extent = Extent.ROUND, whileCharging: Boolean = false): Pair<DongleState?, LiveSample?> {
        val file = folder.newFile().apply { writeText("volts=12.3\n$line\n") }
        var state: DongleState? = null
        var sample: LiveSample? = null
        val holdOff = object : HoldOff {
            override var sinceUtcMs: Long? = null
        }
        DongleReader(FileDongle(file), FakeClock(), holdOff, onState = { state = it }, onSample = { sample = it }).apply { readWhileCharging = whileCharging }.retry(extent)
        return state to sample
    }

    @Test
    fun `the real reader reads the values of the last line`() {
        val (state, sample) = read("volts=13.5 mode=1 soc=62 voltage=360 current=40 tmax=21 tmin=19.5")
        assertEquals(DongleState.Stopped(StopReason.FINISHED, "13.5 V, state 1"), state)
        assertEquals(62.0, sample!!.soc!!, 0.6)
        assertEquals(360.0, sample.voltage!!, 0.0)
        assertEquals(40.0, sample.current!!, 0.0)
        assertEquals(14.4, sample.power!!, 0.01)
        assertEquals(20.25, sample.battTemp!!, 0.01)
        assertEquals(0, sample.isCharging)
    }

    @Test
    fun `a DC charge needs Read or the switch, as with a real car`() {
        assertEquals(DongleState.Stopped(StopReason.FAST_CHARGING, "13.5 V, state 6"), read("volts=13.5 mode=6 soc=40 voltage=360 current=-105").first)
        val (_, sample) = read("volts=13.5 mode=6 soc=40 voltage=360 current=-105", whileCharging = true)
        assertEquals(1, sample!!.isDcfc)
        assertEquals(-37.8, sample.power!!, 0.01)
    }

    @Test
    fun `a car that is off or silent gets no request`() {
        assertEquals(StopReason.CAR_OFF, (read("volts=12.3 mode=0").first as DongleState.Stopped).reason)
        val silent = read("volts=13.5").first as DongleState.Stopped
        assertTrue(silent.reason == StopReason.CAR_OFF_OR_CHARGING)
    }
}

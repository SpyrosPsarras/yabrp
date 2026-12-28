package yabrp.android.obd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EGolfTest {
    private fun decode(value: Value, vararg bytes: Int) = value.decode(bytes.toList())

    @Test
    fun `dashboard percent matches the car on 2026-11-15`() {
        assertEquals(72.0, decode(Value.BATTERY, 0xB4)!!, 0.0)
        assertEquals(73.4, dashboardPercent(72.0), 0.0)
    }

    @Test
    fun `a full battery is not above 100`() {
        assertEquals(100.0, dashboardPercent(decode(Value.BATTERY, 240)!!), 0.0)
    }

    @Test
    fun `placeholders of a car that is off are not a battery level`() {
        assertNull(decode(Value.BATTERY, 0x00)) // -6%
        assertNull(decode(Value.BATTERY, 0xFE)) // 106%
    }

    @Test
    fun `voltage and current of a published capture of a parked 2019 e-Golf`() {
        assertEquals(361.0, decode(Value.VOLTAGE, 0x05, 0xA4)!!, 0.0)
        assertEquals(0.0, decode(Value.CURRENT, 0x07, 0xFC)!!, 0.0)
    }

    @Test
    fun `full power of the motor is a possible current`() {
        assertEquals(320.0, decode(Value.CURRENT, 0x02, 0xFC)!!, 0.0)
    }

    @Test
    fun `impossible values are dropped`() {
        assertNull(decode(Value.VOLTAGE, 0x00, 0x00))
        assertNull(decode(Value.VOLTAGE, 0xFF, 0xFF))
        assertNull(decode(Value.CURRENT, 0xFF, 0xFF))
        assertNull(decode(Value.TEMPERATURE_MAX, 0x7F, 0xFF))
        assertNull(decode(Value.CAPACITY, 0x00, 0x00))
    }

    @Test
    fun `an answer that is too short is dropped`() {
        for (value in Value.entries) assertNull(value.name, value.decode(emptyList()))
        assertNull(decode(Value.VOLTAGE, 0x05))
        assertNull(decode(Value.ODOMETER, 0x00, 0x01, 0x86))
    }

    @Test
    fun `temperature can be below zero`() {
        assertEquals(-10.0, decode(Value.TEMPERATURE_MIN, 0xFD, 0x80)!!, 0.0)
        assertEquals(21.0, decode(Value.TEMPERATURE_MAX, 0x05, 0x40)!!, 0.0)
    }

    @Test
    fun `odometer and capacity`() {
        assertEquals(100_000.0, decode(Value.ODOMETER, 0x00, 0x01, 0x86, 0xA0)!!, 0.0)
        assertEquals(104.71, decode(Value.CAPACITY, 0x28, 0xE7, 0x00, 0x58)!!, 0.001)
    }

    private fun sample(mode: Int, current: List<Int>) = liveSample(
        utcMs = 1_800_000_000_500,
        mode = mode,
        values = mapOf(Value.BATTERY to 72.0, Value.VOLTAGE to 325.0, Value.CURRENT to Value.CURRENT.decode(current)!!),
    )

    @Test
    fun `driving gives positive power`() {
        val sample = sample(mode = 1, current = listOf(0x07, 0x34)) // 200 below zero
        assertEquals(50.0, sample.current!!, 0.0)
        assertEquals(16.25, sample.power!!, 0.0)
        assertEquals(0, sample.isCharging)
    }

    @Test
    fun `slowing down gives negative power and is not charging`() {
        val sample = sample(mode = 1, current = listOf(0x08, 0xC4))
        assertEquals(-50.0, sample.current!!, 0.0)
        assertEquals(-16.25, sample.power!!, 0.0)
        assertEquals(0, sample.isCharging)
    }

    @Test
    fun `charging gives negative power and says so`() {
        val ac = sample(mode = 4, current = listOf(0x08, 0x4C))
        assertEquals(-6.5, ac.power!!, 0.0)
        assertEquals(listOf(1, 0), listOf(ac.isCharging, ac.isDcfc))
        val dc = sample(mode = 6, current = listOf(0x09, 0xEC))
        assertEquals(-40.3, dc.power!!, 0.0)
        assertEquals(listOf(1, 1), listOf(dc.isCharging, dc.isDcfc))
    }

    @Test
    fun `a missing current gives no power`() {
        assertNull(liveSample(0, 1, mapOf(Value.VOLTAGE to 325.0)).power)
    }

    @Test
    fun `health and temperature come from the slow values`() {
        val sample = liveSample(0, 1, mapOf(Value.CAPACITY to 99.9, Value.TEMPERATURE_MAX to 21.0, Value.TEMPERATURE_MIN to 19.0, Value.ODOMETER to 100_000.0))
        assertEquals(90.0, sample.soh!!, 0.01)
        assertEquals(20.0, sample.battTemp!!, 0.0)
        assertEquals(100_000.0, sample.odometer!!, 0.0)
    }

    @Test
    fun `the time is in seconds and the source is the dongle`() {
        val sample = sample(1, listOf(0x07, 0xFC))
        assertEquals(1_800_000_000.5, sample.utc!!, 0.0)
        assertEquals("obd", sample.source)
        assertEquals(73.4, sample.soc!!, 0.0)
        assertEquals(72.0, sample.socRaw!!, 0.0)
    }
}

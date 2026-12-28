package yabrp.shared.plan

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ChargeNearTest {
    private val lenient = Json { ignoreUnknownKeys = true }

    @Test
    fun `requests and plans without the fields for charging near a stop still read`() {
        val stop = Json.decodeFromString<Stop>("""{"lat":60.0,"lon":10.0,"label":"Mall","stayMinutes":65}""")
        assertNull(stop.chargeNear)
        val old = Json.decodeFromString<PlanStop>("""{"kind":"stop","name":"Mall","lat":60.0,"lon":10.0,"distanceM":1000,"driveMinutes":1}""")
        assertNull(old.walkM)
        assertEquals(emptyList(), old.chargersNear)
    }

    @Test
    fun `the choice and the walk go there and back`() {
        val charger = PlanCharger("test:a", "A", null, VehiclePlug.CCS2, 135.0, "Test")
        val stop = Stop(60.0, 10.0, "Mall", stayMinutes = 65.0, chargeNear = ChargeNear("test:a", VehiclePlug.CCS2))
        assertEquals(stop, Json.decodeFromString(Json.encodeToString(stop)))
        assertEquals(ChargeNear(), Json.decodeFromString<Stop>("""{"lat":60.0,"lon":10.0,"chargeNear":{}}""").chargeNear)
        val planned = PlanStop(StopKind.STOP, "Mall", 60.0, 10.0, 1000.0, 1.0, charger = charger, walkM = 350, stayMinutes = 65.0, chargersNear = listOf(NearbyCharger(charger, 350)))
        assertEquals(planned, Json.decodeFromString(Json.encodeToString(planned)))
        // An app of today reads a plan of a newer server.
        assertEquals("Mall", lenient.decodeFromString<PlanStop>(Json.encodeToString(planned).replace("\"walkM\"", "\"futureField\":1,\"walkM\"")).name)
    }
}

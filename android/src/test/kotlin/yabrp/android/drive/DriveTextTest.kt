package yabrp.android.drive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import yabrp.shared.api.ArrivalChange
import yabrp.shared.api.LiveSample
import yabrp.shared.plan.PlanTotals

class DriveTextTest {
    private fun state(kind: DemoKind, km: Double): DriveState {
        val plan = roadPlan()
        val tracker = yabrp.shared.live.TripTracker(plan.plan)
        val demo = DemoDrive(plan.plan, kind, 1_000.0)
        while (tracker.distanceM < km * 1000) tracker.add(demo.next()!!)
        return DriveState(plan, status = tracker.status())
    }

    @Test
    fun `the reason names the biggest cause`() {
        val forecast = "more wind than forecast"
        assertNull("a small change is no news", reason(ArrivalChange(-0.5, -0.5, 0.0, 0.0), forecast))
        assertEquals(forecast, reason(ArrivalChange(-1.0, -4.0, 0.5, -1.0), forecast))
        assertEquals("you drive faster than planned", reason(ArrivalChange(0.0, 0.0, -4.0, 1.0), forecast))
        assertEquals("you drive slower than planned", reason(ArrivalChange(0.0, 0.0, 4.0, -1.0), forecast))
        assertEquals("the car needs more than planned", reason(ArrivalChange(-1.0, 0.0, 0.0, -5.0), forecast))
        assertEquals("the car needs less than planned", reason(ArrivalChange(1.0, 0.0, 0.0, 5.0), forecast))
        assertEquals("used more than planned so far", reason(ArrivalChange(-5.0, 0.0, 0.0, -1.0), forecast))
    }

    @Test
    fun `the forecast says what changed`() {
        val old = roadProfile(100)
        assertEquals("more wind than forecast", forecastChange(old, roadProfile(100, airWh = 50)))
        assertEquals("less wind than forecast", forecastChange(old, roadProfile(100, airWh = 30)))
        assertEquals("more heating or cooling than forecast", forecastChange(old, roadProfile(100, heatWh = 20)))
        assertEquals("the forecast changed", forecastChange(old, old))
    }

    @Test
    fun `the panel shows battery, next stop, distance and arrival against the plan`() {
        val facts = facts(state(DemoKind.NORMAL, 52.0))
        assertEquals("66%", facts.battery)
        assertEquals("live from the car", facts.source)
        assertEquals("Charger A", facts.next)
        assertEquals("48 km", facts.distance)
        assertEquals("Arrive 43%", facts.arrival)
        assertEquals("plan 43%", facts.planned)
        assertEquals("Then charge to 80%, 30 min", facts.then)
    }

    @Test
    fun `an estimate says so, with the age of the last value`() {
        assertTrue(facts(state(DemoKind.LOST_DONGLE, 70.0)).source, Regex("estimate, last value from the car \\d+ min ago").matches(facts(state(DemoKind.LOST_DONGLE, 70.0)).source))
        val tracker = yabrp.shared.live.TripTracker(roadPlan().plan)
        tracker.add(at(1.0).let { LiveSample(1_000.0, lat = it.lat, lon = it.lon) })
        assertEquals("estimate from the plan", facts(DriveState(roadPlan(), status = tracker.status())).source)
    }

    @Test
    fun `at the charger it says how far to charge`() {
        val facts = facts(state(DemoKind.NORMAL, 99.9))
        assertEquals("Charge to 80% here", facts.arrival)
        assertTrue(facts.atCharger)
    }

    private fun ferry(km: Double): DriveState {
        val plan = roadPlan(ferry = 40..60)
        val tracker = yabrp.shared.live.TripTracker(plan.plan)
        val demo = DemoDrive(plan.plan, DemoKind.NORMAL, 1_000.0)
        while (tracker.distanceM < km * 1000) tracker.add(demo.next()!!)
        return DriveState(plan, status = tracker.status())
    }

    @Test
    fun `before a ferry the next stop is still the charger, and the ferry comes first`() {
        val facts = facts(ferry(20.0))
        assertEquals("Charger A", facts.next)
        assertEquals("the sea is not a road", "60 km", facts.distance)
        assertEquals("First the ferry Here–There, in 20 km", facts.then)
        assertNull(ferry(20.0).aboard)
        assertEquals("Arrive 53%, plan 53%. First the ferry Here–There, in 20 km", carText(ferry(20.0)).text)
    }

    @Test
    fun `on board the battery stays, and the next stop comes after the port`() {
        for (km in listOf(40.5, 50.0, 59.0)) {
            val state = ferry(km)
            val facts = facts(state)
            assertEquals("$km", "Here–There", facts.next)
            assertEquals("71%", facts.battery)
            assertEquals("stays the same on board", facts.source)
            assertEquals("After the port: Charger A, 40 km, arrive 53%", facts.then)
            assertEquals("Ferry", driveTitle(state))
            assertEquals("On the ferry Here–There", carText(state).title)
            assertEquals("The battery stays at 71%. After the port: Charger A, 40 km, arrive 53%", carText(state).text)
        }
        assertEquals("Wait for the ferry Here–There. The battery stays the same on board", facts(ferry(39.8)).then)
        assertTrue(ferry(39.8).atPort)
        assertEquals("Wait for the ferry Here–There", carText(ferry(39.8)).title)
        assertEquals("Charger A", facts(ferry(62.0)).next)
        assertEquals("Then charge to 80%, 30 min", facts(ferry(62.0)).then)
    }

    @Test
    fun `before the first position it shows the plan`() {
        val facts = facts(DriveState(roadPlan()))
        assertEquals("Charger A", facts.next)
        assertEquals("Waiting for GPS", facts.source)
    }

    @Test
    fun `slower is enough when it is`() {
        val plan = roadPlan(chargerKm = 150, endKm = 200)
        val tracker = yabrp.shared.live.TripTracker(plan.plan)
        val demo = DemoDrive(plan.plan, DemoKind.MORE_USE, 1_000.0)
        while (tracker.distanceM < 60_000) tracker.add(demo.next()!!)
        val advice = offlineAdvice(plan.plan, tracker.status())
        assertTrue(advice, Regex(".*Stay under \\d+ km/h.*Charger A with \\d+%.*").matches(advice))
    }

    @Test
    fun `the advice says the same arrival as the panel`() {
        val plan = roadPlan()
        val tracker = yabrp.shared.live.TripTracker(plan.plan)
        // The car said 90% once. A minute later that value still shows, and the forecast is already further.
        tracker.add(at(0.0).let { LiveSample(1_000.0, 90.0, lat = it.lat, lon = it.lon) })
        for (i in 1..12) tracker.add(at(i * 0.5).let { LiveSample(1_000.0 + i * 5, lat = it.lat, lon = it.lon) })
        val panel = facts(DriveState(plan, status = tracker.status())).arrival.removePrefix("Arrive ")
        assertTrue(offlineAdvice(plan.plan, tracker.status()), "with $panel" in offlineAdvice(plan.plan, tracker.status()))
    }

    @Test
    fun `it knows how far the battery lasts, and what is left at the end`() {
        val plan = roadPlan()
        val tracker = yabrp.shared.live.TripTracker(plan.plan)
        tracker.add(at(0.0).let { LiveSample(1_000.0, 90.0, lat = it.lat, lon = it.lon) })
        val status = tracker.status()
        // 1 km takes 0.47%, so 80% are 170.7 km, and 180 km leave 5.6%.
        assertEquals(170_667.0, status.reachM!!, 100.0)
        assertEquals(5.6, status.endPercent!!, 0.1)
        assertNull("no need to drive slower", status.slower)
    }

    @Test
    fun `at the charger the map shows only the charger, and the car that drives is not charging`() {
        val state = state(DemoKind.NORMAL, 99.9).copy(speedKmh = 0.0)
        assertTrue(state.atCharger)
        val scene = driveScene(state)
        assertTrue("the next part comes when it drives on", scene.road.isEmpty() && scene.rest.isEmpty())
        assertTrue(scene.pins.single().charge)
        assertTrue(driveScene(state.copy(speedKmh = 80.0, passed = 1)).road.size > 1)
        assertFalse(state.copy(speedKmh = 80.0).atCharger)
        assertEquals("End", facts(state.copy(speedKmh = 80.0, passed = 1)).next)
    }

    @Test
    fun `the notification shows the part of the trip, and the battery at a charger`() {
        assertEquals(29, ongoingPart(state(DemoKind.NORMAL, 52.0))!!)
        val charging = state(DemoKind.NORMAL, 99.9).copy(speedKmh = 0.0)
        assertEquals(charging.status!!.batteryPercent, ongoingPart(charging)!!.toDouble(), 0.5)
        assertNull(ongoingPart(DriveState()))
    }

    @Test
    fun `another charger shows with its minutes, until the car is past it`() {
        val plan = roadPlan(others = listOf(80)).run { copy(plan = plan.copy(totals = PlanTotals(180_000.0, 120.0, 30.0, 155.0), alternatives = plan.alternatives.map { it.copy(totals = PlanTotals(180_000.0, 120.0, 34.0, 159.0)) })) }
        fun at(km: Double): DriveState {
            val tracker = yabrp.shared.live.TripTracker(plan.plan)
            val demo = DemoDrive(plan.plan, DemoKind.NORMAL, 1_000.0)
            while (tracker.distanceM < km * 1000) tracker.add(demo.next()!!)
            return DriveState(plan, status = tracker.status())
        }
        val way = at(20.0).others().single()
        assertEquals("Charger at 80", way.stop.name)
        assertEquals(4.0, way.minutes, 0.01)
        assertEquals(listOf("+4 min"), driveScene(at(20.0)).pins.filter { it.other != null }.map { it.text })
        assertTrue("the car screen takes no tap on a label", driveScene(at(20.0), numbers = true).pins.none { it.other != null })
        assertTrue("too close to turn off", at(77.0).others().isEmpty())
        assertTrue("not while there is a question", at(20.0).copy(seeking = true).others().isEmpty())
    }

    @Test
    fun `the title of a question tells the minutes, and never a minus`() {
        fun title(saved: Double) = questionTitle(state(DemoKind.NORMAL, 20.0).copy(offer = Offer(roadPlan(), emptyList(), emptyList(), saved, 1e6, 0.0, 0.0, null)))
        assertEquals("Another charger, same time", title(0.45))
        assertEquals("Another charger, same time", title(-0.45))
        assertEquals("Save 1 min", title(0.7))
        assertEquals("6 min longer", title(-5.8))
    }

    @Test
    fun `the minutes count to the next stop`() {
        val state = state(DemoKind.NORMAL, 52.0)
        // 100 km take 67 minutes.
        assertEquals(32.0, state.minutesToNext(), 1.0)
        assertEquals(32.0 + 30 + 53.3, minutesLeft(state.plan!!.plan, state.status!!), 1.5)
    }

    @Test
    fun `charging near a place takes no time beside the stay, and has the name of the place`() {
        fun left(plan: yabrp.shared.plan.Plan) = legs(plan, state(DemoKind.NORMAL, 52.0).status!!).sumOf { it.second }
        fun yabrp.shared.plan.Plan.with5Minutes() = copy(totals = yabrp.shared.plan.PlanTotals(180_000.0, stops.sumOf { it.driveMinutes }, stops.sumOf { it.chargeMinutes }, stops.sumOf { it.driveMinutes + it.chargeMinutes + it.waitMinutes } + 5))
        assertEquals("30 of charging and 5 to plug in", 35.0, left(roadPlan().plan.with5Minutes()), 0.01)
        assertEquals("30 of charging and 40 more of the stay", 70.0, left(nearPlan().plan.with5Minutes()), 0.01)
        assertEquals("Mall", chargerName(nearPlan().plan.stops[1]))
    }

    @Test
    fun `off the route it says how to get back`() {
        val plan = roadPlan()
        val tracker = yabrp.shared.live.TripTracker(plan.plan)
        repeat(3) { i -> tracker.add(at(20.0 + i, eastKm = 5.0).let { LiveSample(1_000.0 + i, 80.0, lat = it.lat, lon = it.lon) }) }
        assertTrue("planned road" in offlineAdvice(plan.plan, tracker.status()))
    }
}

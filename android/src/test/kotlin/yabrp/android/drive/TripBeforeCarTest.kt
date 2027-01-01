package yabrp.android.drive

import android.content.Intent
import androidx.car.app.HandshakeInfo
import androidx.car.app.ScreenManager
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Row
import androidx.car.app.navigation.model.MapWithContentTemplate
import androidx.car.app.testing.SessionController
import androidx.car.app.testing.TestCarContext
import androidx.car.app.versioning.CarAppApiLevels
import androidx.lifecycle.Lifecycle
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import yabrp.android.CarSession
import yabrp.android.HomeScreen
import yabrp.android.Place
import yabrp.android.SavedTrip

/** The first screen of the car has the trip before when the new one got no plan. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = DriveApp::class)
class TripBeforeCarTest {
    private val app = RuntimeEnvironment.getApplication() as DriveApp

    @Test
    fun `a tap on the trip before in the car opens its plan once`() {
        val mine = roadPlan()
        app.model.openTrip(SavedTrip("x", listOf(Place("Start", 60.0, 10.0), Place("End", 61.6, 10.0))))
        app.model.replace(mine)
        app.model.goTo(Place("Church", 63.43, 10.4))
        assertEquals(null to mine.id, app.model.state.value.run { plan?.id to before?.plan?.id })
        val car = TestCarContext.createCarContext(app)
        car.updateHandshakeInfo(HandshakeInfo("test", CarAppApiLevels.LEVEL_7))
        val controller = SessionController(CarSession(), car, Intent()).moveToState(Lifecycle.State.RESUMED)
        wait(1.0)
        val screens = car.getCarService(ScreenManager::class.java)
        val home = screens.top as HomeScreen
        val template = home.onGetTemplate()
        val list = (if (template is MapWithContentTemplate) template.contentTemplate else template) as ListTemplate
        val row = list.singleList!!.items.first() as Row
        row.onClickDelegate!!.sendClick(object : androidx.car.app.OnDoneCallback {})
        wait(1.0)
        val size = screens.stackSize
        controller.moveToState(Lifecycle.State.DESTROYED)
        assertEquals("home and one plan", 2, size)
        assertEquals(mine.id, app.model.state.value.plan?.id)
    }
}

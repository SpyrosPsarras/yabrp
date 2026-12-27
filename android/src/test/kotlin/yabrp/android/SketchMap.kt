package yabrp.android

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.rules.ExternalResource

/** Chooses the drawn map before the activity starts. */
class SketchMap : ExternalResource() {
    override fun before() = ApplicationProvider.getApplicationContext<Context>().model.setMap(MapKind.GOOGLE)
}

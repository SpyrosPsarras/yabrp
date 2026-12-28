package yabrp.android

import android.content.Intent
import android.content.pm.ApplicationInfo
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.util.Properties
import javax.xml.parsers.DocumentBuilderFactory

/** What Android reads from the merged manifest, with what the libraries add. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = TestApp::class)
class ManifestTest {
    private val app = RuntimeEnvironment.getApplication()

    @Test
    fun `yabrp is in the share list for text`() {
        val found = app.packageManager.queryIntentActivities(Intent(Intent.ACTION_SEND).setType("text/plain"), 0)
        assertEquals(listOf(MainActivity::class.java.name), found.map { it.activityInfo.name })
    }

    @Test
    fun `the car service is a navigation app`() {
        val car = Intent("androidx.car.app.CarAppService").addCategory("androidx.car.app.category.NAVIGATION")
        assertEquals(listOf(CarService::class.java.name), app.packageManager.queryIntentServices(car, 0).map { it.serviceInfo.name })
    }

    @Test
    fun `nothing of yabrp goes into a backup or to a new phone`() {
        assertEquals(0, app.applicationInfo.flags and ApplicationInfo.FLAG_ALLOW_BACKUP)
        // Robolectric does not read this attribute, so the test reads the manifest itself.
        val config = Properties().apply { ManifestTest::class.java.classLoader!!.getResourceAsStream("com/android/tools/test_config.properties").use(::load) }
        val manifest = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder()
            .parse(File(config.getProperty("android_merged_manifest"))).getElementsByTagName("application").item(0)
        assertEquals("@xml/data_extraction_rules", manifest.attributes.getNamedItemNS("http://schemas.android.com/apk/res/android", "dataExtractionRules")?.nodeValue)

        // Each part leaves out every place where the app keeps files.
        val left = mutableMapOf<String, MutableSet<String>>()
        app.resources.getXml(R.xml.data_extraction_rules).let { xml ->
            var part = ""
            while (xml.next() != XmlPullParser.END_DOCUMENT) {
                if (xml.eventType != XmlPullParser.START_TAG) continue
                if (xml.name == "exclude") left.getOrPut(part) { mutableSetOf() } += xml.getAttributeValue(null, "domain") + xml.getAttributeValue(null, "path")
                else part = xml.name
            }
        }
        val all = setOf("root.", "file.", "database.", "sharedpref.", "external.")
        assertEquals(mapOf("cloud-backup" to all, "device-transfer" to all), left)
    }
}

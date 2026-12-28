package yabrp.server

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/** What compose.yaml becomes with the settings in .env. */
class ComposeFileTest {
    private val setting = Regex("""\$\{(\w+):([-+])([^}]*)}""")

    /** The port and the proxy setting of yabrp, with Compose's rules for `${A:-b}` and `${A:+b}`. */
    private fun yabrp(vararg env: Pair<String, String>): Pair<String, String> {
        val text = File("../compose.yaml").readText().substringAfter("\n  yabrp:\n").substringBefore("\n  caddy:\n").replace(setting) {
            val (name, sign, other) = it.destructured
            val value = mapOf(*env)[name].orEmpty()
            if (sign == "-") value.ifEmpty { other } else if (value.isEmpty()) "" else other
        }
        fun find(line: String) = Regex(line, RegexOption.MULTILINE).findAll(text).single().groupValues[1]
        return find("""^ +- "(.*:8080)"$""") to find("""^ +YABRP_BEHIND_PROXY: "(.*)"$""")
    }

    @Test
    fun `the port is open at home, and only for this computer when a proxy tells who asks`() {
        assertEquals("8080:8080" to "", yabrp())
        assertEquals("8090:8080" to "", yabrp("YABRP_PORT" to "8090"))
        assertEquals("127.0.0.1:8080:8080" to "1", yabrp("YABRP_DOMAIN" to "yabrp.example.org"))
        assertEquals("127.0.0.1:8090:8080" to "1", yabrp("YABRP_DOMAIN" to "yabrp.example.org", "YABRP_PORT" to "8090"))
    }
}

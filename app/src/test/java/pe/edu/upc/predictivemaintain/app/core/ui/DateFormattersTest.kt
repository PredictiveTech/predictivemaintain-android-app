package pe.edu.upc.predictivemaintain.app.core.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.util.Locale

class DateFormattersTest {

    private val lima = ZoneId.of("America/Lima")
    private val peru = Locale.forLanguageTag("es-PE")

    @Test
    fun `an instant is shown in Lima local time and not as a raw ISO string`() {
        // 04:46 UTC is 11:46 p. m. of the previous day in Lima (UTC-5); es-PE uses a 12-hour clock.
        val text = Instant.parse("2026-12-01T04:46:29.873178Z").displayDateTime(lima, peru)

        assertTrue(text, text.contains("11:46"))
        assertTrue(text, text.contains("30"))
        assertTrue(text, text.contains("2026"))
        assertFalse(text, text.contains("T04:46"))
        assertFalse(text, text.contains("873178"))
    }
}

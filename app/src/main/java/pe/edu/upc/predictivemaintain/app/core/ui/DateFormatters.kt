package pe.edu.upc.predictivemaintain.app.core.ui

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/**
 * The one way the app shows a moment in time: medium date and short time in the device's local zone and
 * language (a Peruvian user sees America/Lima, e.g. "30 nov 2026, 23:46"). Zone and locale are parameters only
 * so that tests do not depend on the machine they run on.
 */
internal fun Instant.displayDateTime(
    zone: ZoneId = ZoneId.systemDefault(),
    locale: Locale = Locale.getDefault()
): String = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
    .withLocale(locale)
    .format(atZone(zone))

package com.example.sistema_tienda.erp

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

object DateTimeParser {
    private val shortOffset = Regex("""[+-]\d{2}$""")
    private val withOffset = Regex("""(?:Z|[+-]\d{2}:\d{2})$""")
    private val minutes = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm")
    private val seconds = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm:ss")

    fun parse(raw: String?): ZonedDateTime? {
        val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val zone = ZoneId.systemDefault()
        return runCatching {
            if (value.length == 10) return@runCatching LocalDate.parse(value).atStartOfDay(zone)
            val iso = value.replaceFirst(' ', 'T')
            val timestamp = if (shortOffset.containsMatchIn(iso)) "$iso:00" else iso
            if (withOffset.containsMatchIn(timestamp))
                OffsetDateTime.parse(timestamp, DateTimeFormatter.ISO_OFFSET_DATE_TIME).atZoneSameInstant(zone)
            else LocalDateTime.parse(timestamp, DateTimeFormatter.ISO_LOCAL_DATE_TIME).atZone(zone)
        }.getOrNull()
    }

    fun display(value: String?, includeSeconds: Boolean = false): String =
        parse(value)?.format(if (includeSeconds) seconds else minutes) ?: "Fecha no disponible"
}

internal fun localBusinessTime(value: String) = DateTimeParser.display(value)

package com.example.sistema_tienda

import com.example.sistema_tienda.erp.*
import com.google.gson.JsonParser
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class DateTimeParserTest {
    @Test fun postgresFractionsAndOffsetsRepresentTheSameInstantInTheDeviceZone() {
        val zone = ZoneId.systemDefault()
        for (digits in 0..9) {
            val fraction = "123456789".take(digits)
            val suffix = if (digits == 0) "" else ".$fraction"
            val instant = Instant.parse("2026-12-12T11:12:13Z").plusNanos(fraction.padEnd(9, '0').toLong())
            for (value in listOf("2026-12-12T11:12:13${suffix}Z", "2026-12-12 11:12:13$suffix+00:00",
                "2026-12-12 06:12:13$suffix-05", "2026-12-12T14:12:13$suffix+03")) {
                assertEquals(value, instant.atZone(zone), DateTimeParser.parse(value))
            }
        }
    }

    @Test fun localDateTimeDateOnlyAndInvalidInputHaveDefinedFallbacks() {
        val zone = ZoneId.systemDefault()
        assertEquals(LocalDateTime.of(2026, 12, 12, 11, 12, 13, 123456000).atZone(zone),
            DateTimeParser.parse("2026-12-12 11:12:13.123456"))
        assertEquals(LocalDate.of(2026, 12, 12).atStartOfDay(zone), DateTimeParser.parse("2026-12-12"))
        for (invalid in listOf(null, "", " ", "2026-02-30", "sin fecha", "2026-12-12T00:00:00.1234567890Z")) {
            assertNull(DateTimeParser.parse(invalid))
            assertEquals("Fecha no disponible", DateTimeParser.display(invalid))
        }
    }

    @Test fun receiptUsesBranchAndCashierDespiteNullContactDetailsAndAnUnreadableDate() {
        val sale = JsonParser.parseString("""{"id":"sale","store_id":"store","receipt_series":"B001",
            "receipt_number":42,"created_at":null,"channel":"POS","payment_method":"TARJETA",
            "total_cents":500,"store":{"id":"store","name":"Norte","phone":null},"cashier":{"full_name":"Ana"},
            "items":[{"quantity":2,"product_name_snapshot":"Café","unit_price_cents":250,"subtotal_cents":500}]}""").asJsonObject
        val receipt = SaleReceipt.fromSale(sale, ReceiptStore("store", "T1", "Tienda"))
        assertEquals("Norte", receipt.store.name)
        assertEquals("Ana", receipt.cashierName)
        val lines = TicketFormatter.lines(receipt, TicketPaper.MM80)
        assertTrue(lines.any { it.text.contains("Ana") })
        assertTrue(lines.any { it.text.contains("Fecha no disponible") })
    }
}

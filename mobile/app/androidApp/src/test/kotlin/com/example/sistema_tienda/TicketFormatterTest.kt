package com.example.sistema_tienda

import com.example.sistema_tienda.erp.*
import com.google.gson.JsonParser
import java.nio.file.Files
import java.nio.file.Path
import org.junit.Assert.*
import org.junit.Test

class TicketFormatterTest {
    private fun receipt() = SaleReceipt("sale", ReceiptStore("store", "T001", "Sucursal Centro", "Av. Perú 123", "999 123 456"), "B001", 1, "2026-12-03T04:59:59Z", "POS", "MIXTO", 1000, 3499,
        listOf(ReceiptItem("Café molido de la casa presentación familiar", 2, 1250, 2500), ReceiptItem("Piña en conserva", 1, 999, 999)))

    @Test fun thermalWidthsAlignAmountsAndKeepEveryCent() {
        TicketPaper.entries.forEach { paper ->
            val lines = TicketFormatter.lines(receipt(), paper)
            assertTrue(lines.all { it.text.length <= paper.columns })
            val total = lines.single { it.bold && it.text.startsWith("TOTAL") }
            assertEquals(paper.columns, total.text.length)
            assertTrue(total.text.endsWith("S/ 34.99"))
            assertTrue(lines.any { it.text.endsWith("S/ 24.99") })
            assertTrue(lines.any { it.text.endsWith("S/ 10.00") })
            assertTrue(lines.any { it.text == "B001-000001" })
            assertTrue(lines.any { it.text.contains(DateTimeParser.display(receipt().createdAt, includeSeconds = true)) })
            assertTrue(lines.any { it.text.contains("Piña") })
            assertTrue(lines.none { it.text.contains("MIXTO") })
        }
    }
    @Test fun extremeCentsRemainExactAndOverflowCannotProduceAReceipt() {
        val huge = receipt().copy(totalCents = Long.MAX_VALUE, cashCents = 0, items = listOf(ReceiptItem("Producto", 1, Long.MAX_VALUE, Long.MAX_VALUE)))
        val lines = TicketFormatter.lines(huge, TicketPaper.MM58)
        assertTrue(lines.any { it.text.endsWith("S/ 92233720368547758.07") })
        assertTrue(lines.all { it.text.length <= 32 })
        assertThrows(ArithmeticException::class.java) { huge.copy(items = listOf(ReceiptItem("Desborde", 2, Long.MAX_VALUE, Long.MAX_VALUE))).validated() }
        assertThrows(IllegalArgumentException::class.java) { receipt().copy(totalCents = 3500).validated() }
    }
    @Test fun escPosInitializesUsesSpanishCodepageAndFeedsCutsWithoutInjectedCommands() {
        val value = receipt().copy(items = receipt().items.map { it.copy(name = it.name + "\u001b@\n\u001dV") })
        TicketPaper.entries.forEach { paper ->
            val bytes = TicketFormatter.escPos(value, paper)
            assertArrayEquals(byteArrayOf(27, 64, 27, 116, 2, 27, 77, 0), bytes.take(8).toByteArray())
            assertArrayEquals(byteArrayOf(27, 100, 4, 29, 86, 1), bytes.takeLast(6).toByteArray())
            assertTrue(bytes.any { (it.toInt() and 255) == 164 }) // ñ in PC850
            assertTrue(TicketFormatter.lines(value, paper).none { line -> line.text.any { it.code < 32 } })
            assertEquals(1, bytes.toList().windowed(2).count { it == listOf(27.toByte(), 64.toByte()) })
        }
    }
    @Test fun archivedReceiptsSurviveRecreationAndRemainScopedToStoreAccountAndServer() {
        val local = MemoryLocal()
        val scope = DraftScope("http://server/", "user", "store")
        ReceiptArchive(local).save(scope, receipt())
        assertEquals(receipt(), ReceiptArchive(local).load(scope, "sale"))
        assertNull(ReceiptArchive(local).load(scope.copy(storeId = "other"), "sale"))
        assertNull(ReceiptArchive(local).load(scope.copy(userId = "other"), "sale"))
        assertNull(ReceiptArchive(local).load(scope.copy(serverUrl = "http://other/"), "sale"))
        assertNull(ReceiptArchive(local).load(scope, "unknown"))
    }
    @Test fun missingHistoricItemsAreExplicitlySummarizedAndNeverInvented() {
        val summary = SaleReceipt.fromSale(JsonParser.parseString("""{"id":"old","store_id":"store","receipt_series":"B001","receipt_number":9,"created_at":"2026-12-03T10:00:00Z","channel":"WEB","payment_method":"TARJETA","cash_amount_cents":0,"total_cents":1200,"status":"COMPLETADA"}""").asJsonObject, receipt().store)
        assertFalse(summary.itemsAvailable)
        assertTrue(summary.items.isEmpty())
        assertTrue(TicketFormatter.lines(summary, TicketPaper.MM58).any { it.text == "RESUMEN DE VENTA" })
        assertTrue(TicketFormatter.lines(summary, TicketPaper.MM58).any { it.text.endsWith("S/ 12.00") })
    }
    @Test fun pdfHasCorrectObjectOffsetsAndLongReceiptsRetainEveryLine() {
        val value = receipt().copy(totalCents = 0, cashCents = 0, items = (1..150).map { ReceiptItem("Producto número $it", 1, 0, 0) })
        val bytes = TicketPdf.bytes(value, TicketPaper.MM80)
        val text = bytes.toString(charset("windows-1252"))
        assertTrue(text.startsWith("%PDF-1.4"))
        assertTrue(text.contains("Producto número 150"))
        val pages = TicketPdf.pages(value, TicketPaper.MM80)
        assertTrue(pages.size > 1)
        assertEquals(TicketFormatter.lines(value, TicketPaper.MM80), pages.flatMapIndexed { index, page -> if (index == 0) page else page.drop(3) })
        val xref = text.substringAfter("xref\n").lineSequence().drop(2).takeWhile { it.matches(Regex("[0-9]{10} 00000 n ")) }.toList()
        xref.forEachIndexed { index, entry -> assertTrue(text.substring(entry.take(10).toInt()).startsWith("${index + 1} 0 obj")) }
        val dir = Path.of("build", "receipt-previews")
        Files.createDirectories(dir)
        Files.write(dir.resolve("ticket-58mm.pdf"), TicketPdf.bytes(receipt(), TicketPaper.MM58))
        Files.write(dir.resolve("ticket-80mm.pdf"), TicketPdf.bytes(receipt(), TicketPaper.MM80))
        Files.write(dir.resolve("ticket-multipagina.pdf"), bytes)
    }
}

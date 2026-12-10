package com.example.sistema_tienda

import com.example.sistema_tienda.erp.*
import org.junit.Assert.*
import org.junit.Test

class HidScannerTest {
    private fun scan(reader: HidScannerAccumulator, code: String, start: Long = 1000, gap: Long = 8, terminator: Int = 13): String? {
        code.codePoints().toArray().forEachIndexed { index, point -> assertNull(reader.input(point, start + index * gap)) }
        return reader.input(terminator, start + code.codePointCount(0, code.length) * gap)
    }
    private fun product(id: String = "p", stock: Int = 2, barcode: String? = "75010001", sku: String = "SKU-1") = Product(id, sku, "Agua", barcode = barcode, stock = stock, is_configured = true, sale_price_cents = 125)

    @Test fun shortSkusCanBeAcceptedWhenNoTextFieldIsBeingEdited() {
        val reader = HidScannerAccumulator()
        reader.input('A'.code, 1000)
        assertEquals("A", reader.finish(1008, requiredLength = 1))
        assertNull(reader.finish(1010, requiredLength = 1))
        assertNull(scan(reader, "12345", 2000, gap = 50))
    }
    @Test fun rapidFramesEndOnEnterAndCrLfDoesNotDuplicateAProduct() {
        val reader = HidScannerAccumulator()
        assertEquals("75010001", scan(reader, "75010001"))
        assertNull(reader.input(10, 1070))
        assertEquals("SKU-1", scan(reader, "SKU-1", 1200, terminator = 10))
        assertTrue(reader.isEmpty)
    }
    @Test fun slowTypingStalePrefixesAndControlKeysDoNotBecomeScans() {
        val reader = HidScannerAccumulator()
        assertNull(scan(reader, "teclado", gap = 120))
        reader.input('x'.code, 2000)
        assertEquals("COD-456", scan(reader, "COD-456", 3000))
        reader.input('A'.code, 4000); reader.input(27, 4005)
        assertNull(reader.input(13, 4010))
    }
    @Test fun overflowIsDiscardedAndTheNextFrameStillWorks() {
        val reader = HidScannerAccumulator(maxLength = 4)
        assertNull(scan(reader, "1234567"))
        assertEquals("ABCD", scan(reader, "ABCD", 3000))
        assertNull(scan(reader, "12", 4000))
    }
    @Test fun unicodeCharactersAndRepeatedKeyEventsAreHandledWithoutTruncation() {
        val reader = HidScannerAccumulator()
        reader.input('A'.code, 1000)
        reader.input('A'.code, 1001, repeated = true)
        reader.input('Ñ'.code, 1008)
        reader.input('1'.code, 1016)
        assertEquals("AÑ1", reader.input(13, 1024))
    }
    @Test fun matchingIsExactByBarcodeOrSkuAndRequiresStoreConfiguration() {
        val p = product()
        assertEquals(p, exactScannedProduct(listOf(p), "75010001"))
        assertEquals(p, exactScannedProduct(listOf(p), "SKU-1"))
        assertThrows(IllegalArgumentException::class.java) { exactScannedProduct(listOf(p), "7501") }
        assertThrows(IllegalArgumentException::class.java) { exactScannedProduct(listOf(p), "sku-1") }
        assertThrows(IllegalArgumentException::class.java) { exactScannedProduct(listOf(p.copy(is_configured = false)), "SKU-1") }
        assertThrows(IllegalArgumentException::class.java) { exactScannedProduct(listOf(p, product("other", sku = "75010001")), "75010001") }
    }
    @Test fun stockIncludesTheCartAndUsesTheLatestAvailability() {
        val p = product(stock = 2)
        val once = addScannedProduct(SaleDraft(), p)
        val twice = addScannedProduct(once, p)
        assertEquals(2, twice.cart.single().quantity)
        assertEquals(250L, twice.totalCents)
        assertEquals("Stock insuficiente para Agua", assertThrows(IllegalArgumentException::class.java) { addScannedProduct(twice, p) }.message)
        assertThrows(IllegalArgumentException::class.java) { addScannedProduct(SaleDraft(), p.copy(stock = 0)) }
        assertThrows(IllegalArgumentException::class.java) { addScannedProduct(once, p.copy(stock = 1)) }
        val more = addScannedProduct(twice, p.copy(stock = 3))
        assertEquals(3, more.cart.single().quantity)
        assertThrows(IllegalStateException::class.java) { addScannedProduct(twice.begin(PaymentMethod.TARJETA, null, null), p) }
    }
}

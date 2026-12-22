package com.example.sistema_tienda

import com.example.sistema_tienda.erp.*
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class ScannerApiTest {
    @Test fun exactMatchCanBeBeyondTheFirstPageAndWildcardCharactersAreLiteral() = runBlocking {
        MockWebServer().use { server ->
            val user = "11111111-1111-4111-8111-111111111111"
            val store = "22222222-2222-4222-8222-222222222222"
            server.enqueue(MockResponse().setBody("""{"token":"token","expires_in":604800,"user":{"id":"$user","username":"prueba","full_name":"Prueba","system_role":"NONE"},"accessible_stores":[{"id":"$store","code":"T001","name":"Centro","permissions":["pos.vender","productos.ver"]}]}"""))
            val api = ErpClient(MemoryLocal())
            api.saveHost(server.url("/").toString())
            api.login("prueba", "password")
            server.takeRequest()
            val decoys = (1..30).joinToString(",") { """{"id":"p$it","sku":"SKU_31-$it","name":"Producto $it","stock":2,"sale_price_cents":100,"is_active":true,"is_configured":true}""" }
            server.enqueue(MockResponse().setBody("""{"items":[$decoys],"total":31}"""))
            server.enqueue(MockResponse().setBody("""{"items":[{"id":"match","sku":"SKU_31","name":"Exacto","stock":2,"sale_price_cents":100,"is_active":true,"is_configured":true}],"total":31}"""))
            assertEquals("match", api.findScannedProduct("SKU_31").id)
            val first = server.takeRequest().requestUrl!!
            val second = server.takeRequest().requestUrl!!
            assertEquals("SKU\\_31", first.queryParameter("q"))
            assertEquals("0", first.queryParameter("offset"))
            assertEquals("30", second.queryParameter("offset"))
            assertTrue(first.encodedPath.contains(store))
            assertEquals("true", first.queryParameter("for_sale"))
            server.enqueue(MockResponse().setBody("""{"items":[{"id":"wrong","store_id":"another","sku":"SKU_31","name":"Otra sucursal","stock":20,"sale_price_cents":500,"is_active":true,"is_configured":true}],"total":1}"""))
            assertTrue(runCatching { api.findScannedProduct("SKU_31") }.exceptionOrNull() is IllegalStateException)
            server.enqueue(MockResponse().setBody("""{"items":[{"id":"sold","store_id":"$store","sku":"SKU_31","name":"Vendido","stock":0,"sale_price_cents":100,"is_active":true,"is_configured":true}],"total":1}"""))
            assertTrue(runCatching { api.findScannedProduct("SKU_31") }.isFailure)
        }
    }
    @Test fun receiptStorageFailureKeepsTheOriginalPendingSaleAndRetryIdentifier() {
        val values = mutableMapOf<String, String>()
        val local = object : LocalStore {
            override fun read(key: String) = values[key]
            override fun write(key: String, value: String?) {
                if (key.startsWith("receipt_")) throw IllegalStateException("Almacenamiento lleno")
                if (value == null) values.remove(key) else values[key] = value
            }
        }
        val scope = DraftScope("http://server/", "user", "store")
        val vm = SaleViewModel(DraftStore(local), scope)
        vm.update(SaleDraft().add(Product("33333333-3333-4333-8333-333333333333", "SKU", "Agua", is_configured = true, sale_price_cents = 100, stock = 2)))
        val pending = vm.begin(PaymentMethod.TARJETA, null, null)
        val receipt = SaleReceipt("sale", ReceiptStore("store", "T1", "Centro"), "B001", 1, "2026-12-03T10:00:00Z", "POS", "TARJETA", 0, 100, listOf(ReceiptItem("Agua", 1, 100, 100)))
        assertThrows(IllegalStateException::class.java) { vm.confirmWithReceipt(receipt, ReceiptArchive(local)) }
        assertEquals(pending, vm.draft.pending)
        assertEquals(pending, SaleViewModel(DraftStore(local), scope).draft.pending)
        vm.confirmWithReceipt(receipt, ReceiptArchive(MemoryLocal()))
        assertTrue(vm.draft.cart.isEmpty())
        assertNull(vm.draft.pending)
    }
}

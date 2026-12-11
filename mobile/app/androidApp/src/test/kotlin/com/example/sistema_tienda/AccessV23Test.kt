package com.example.sistema_tienda

import com.example.sistema_tienda.erp.*
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class AccessV23Test {
    private val userId = "11111111-1111-4111-8111-111111111111"
    private val storeId = "22222222-2222-4222-8222-222222222222"
    private val productId = "33333333-3333-4333-8333-333333333333"
    private fun login(role: String = "NONE") = """{"token":"persisted-token","expires_in":604800,"user":{"id":"$userId","username":"ana","full_name":"Ana Pérez","system_role":"$role","global_screens":["sucursales"]},"accessible_stores":[{"id":"$storeId","code":"T1","name":"Centro","permissions":["gastos.ver","gastos.registrar","productos.ver"]}]}"""
    private fun response(body: String, code: Int = 200) = MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)
    private val pdf = "%PDF-1.4\ncomprobante\n%%EOF\n".toByteArray()

    @Test fun restoredAdministratorsLockWithoutDiscardingTheirSessionAndPasswordUnlockKeepsItsDeadline() = runBlocking {
        MockWebServer().use { server ->
            val local = MemoryLocal(); val api = ErpClient(local)
            api.saveHost(server.url("/").toString()); server.enqueue(response(login("SUPER_ADMIN"))); api.login("ana", "12345678"); server.takeRequest()
            assertFalse(api.locked.value)
            val restored = ErpClient(local); assertTrue(restored.locked.value)
            val deadline = restored.session.value!!.expiresAtEpochSeconds
            assertEquals(api.session.value, restored.session.value)
            assertEquals(api.host, restored.host)
            server.enqueue(response("""{"error":{"code":"invalid_password","message":"Contraseña incorrecta"}}""", 403))
            assertTrue(runCatching { restored.unlockSavedSession("incorrecta") }.isFailure)
            assertTrue(restored.locked.value); assertNotNull(restored.session.value)
            server.takeRequest()
            server.enqueue(response("""{"elevation_token":"five-minute-proof","elevated_until":"${java.time.Instant.now().plusSeconds(300)}"}"""))
            val me = JsonParser.parseString(login("SUPER_ADMIN")).asJsonObject.apply { remove("token"); remove("expires_in") }
            server.enqueue(response(me.toString()))
            restored.unlockSavedSession("12345678")
            val proof = server.takeRequest(); assertEquals("/api/v2/auth/verify-elevation", proof.path)
            assertEquals("Bearer persisted-token", proof.getHeader("Authorization"))
            assertEquals("/api/v2/auth/me", server.takeRequest().path)
            assertFalse(restored.locked.value); assertEquals(deadline, restored.session.value!!.expiresAtEpochSeconds)
            assertTrue(restored.elevation.remainingSeconds() in 298..300)
            assertFalse(local.values.values.any { it.contains("five-minute-proof") || it.contains("12345678") })
            restored.lockForEntry(); assertTrue(restored.locked.value)
            restored.logout(); assertNull(ErpClient(local).session.value)
        }
    }

    @Test fun collaboratorsRestoreDirectlyAndExpiredSessionsNeverEnterTheWorkspace() = runBlocking {
        MockWebServer().use { server ->
            val local = MemoryLocal(); val api = ErpClient(local); api.saveHost(server.url("/").toString())
            server.enqueue(response(login())); api.login("ana", "12345678")
            val restored = ErpClient(local); restored.lockForEntry()
            assertFalse(restored.locked.value); assertEquals(storeId, restored.session.value!!.activeStoreId)
            local.write("session_v2", api.gson.toJson(restored.session.value!!.copy(expiresAtEpochSeconds = 1)))
            assertNull(ErpClient(local).session.value); assertFalse(ErpClient(local).locked.value)
        }
    }

    @Test fun attachmentsValidateContentMimeAndExactFiveMegabyteBoundary() {
        val boundary = pdf.copyOf(MAX_ATTACHMENT_BYTES)
        assertEquals(MAX_ATTACHMENT_BYTES, Attachment(boundary, "application/pdf").validated(true).bytes.size)
        assertThrows(IllegalArgumentException::class.java) { Attachment(boundary.copyOf(MAX_ATTACHMENT_BYTES + 1), "application/pdf").validated(true) }
        assertThrows(IllegalArgumentException::class.java) { Attachment(pdf, "application/pdf").validated() }
        assertThrows(IllegalArgumentException::class.java) { Attachment(pdf, "image/png").validated(true) }
        assertThrows(IllegalArgumentException::class.java) { Attachment(byteArrayOf(), "image/png").validated() }
        assertThrows(IllegalArgumentException::class.java) { Attachment("<svg/>".toByteArray(), "image/svg+xml").validated(true) }
    }

    @Test fun merchandiseAndOperationalPayloadsUseExactCentsAndRejectMissingFieldsOrOverflow() {
        val description = "Conservar Así\nTexto normal"
        val product = productPayload(" café ", " ABC123 ", "Marca", description, "", "1.01", "2.99", "3", "1", true, true)
        assertEquals("CAFÉ", product.string("name")); assertEquals("ABC123", product.string("barcode")); assertEquals(description, product.string("description"))
        assertEquals(101L, product.long("purchase_price_cents")); assertEquals(299L, product.long("sale_price_cents"))
        for (barcode in listOf("", "  ", "ab")) assertThrows(IllegalArgumentException::class.java) {
            productPayload("Producto", barcode, "", "", "", "1.00", "2.00", "0", "0", true, true)
        }
        val purchase = expensePayload("COMPRA_MERCADERIA", "", "", "", "CAJA_CHICA", listOf(ExpenseLineInput(productId, "3", "1.01")))
        assertEquals(303L, purchase.long("total_cents")); assertEquals(101L, purchase.getAsJsonArray("items")[0].asJsonObject.long("unit_cost_cents"))
        val operational = expensePayload("GASTO_OPERATIVO", "AGUA", "Recibo de agua", "25,50", "ADMINISTRACION", emptyList())
        assertEquals(2550L, operational.long("total_cents")); assertFalse(operational.has("items"))
        assertThrows(ArithmeticException::class.java) { expensePayload("COMPRA_MERCADERIA", "", "", "", "CAJA_CHICA", listOf(ExpenseLineInput(productId, "2", "92233720368547758.07"))) }
        assertThrows(IllegalArgumentException::class.java) { expensePayload("GASTO_OPERATIVO", "AGUA", "", "1.00", "CAJA_CHICA", emptyList()) }
    }

    @Test fun receiptBackedOperationSurvivesRecreationAndMultipartReplaysUseTheSameReferenceAndBytes() = runBlocking {
        MockWebServer().use { server ->
            val local = MemoryLocal(); val api = ErpClient(local); api.saveHost(server.url("/").toString())
            server.enqueue(response(login())); api.login("ana", "12345678"); server.takeRequest()
            val drafts = ExpenseDraftStore(local)
            val input = expensePayload("GASTO_OPERATIVO", "LIMPIEZA", "Útiles de limpieza", "12.50", "CAJA_CHICA", emptyList())
            val pending = drafts.save(api.scope(), input, Attachment(pdf, "application/pdf"))
            assertEquals(pending, drafts.save(api.scope(), JsonObject(), Attachment(pdf, "application/pdf")))
            assertNull(drafts.load(api.scope().copy(storeId = "otro")))
            val restored = ErpClient(local); val replay = ExpenseDraftStore(local).load(restored.scope())!!
            assertEquals(pending, replay); assertArrayEquals(pdf, replay.attachment().bytes)
            server.enqueue(response("""{"error":{"code":"internal_error","message":"Intenta nuevamente"}}""", 500))
            assertTrue(runCatching { restored.sendExpense(replay) }.isFailure)
            val first = server.takeRequest(); val firstBody = first.body.readUtf8()
            assertTrue(first.getHeader("Content-Type")!!.startsWith("multipart/form-data"))
            assertEquals("Bearer persisted-token", first.getHeader("Authorization")); assertEquals(storeId, first.getHeader("X-Store-Id"))
            assertTrue(firstBody.contains("name=\"receipt\"")); assertTrue(firstBody.contains("application/pdf")); assertTrue(firstBody.contains("%PDF-1.4"))
            server.enqueue(response("""{"id":"expense","total_cents":1250}"""))
            restored.sendExpense(ExpenseDraftStore(local).load(restored.scope())!!)
            val secondBody = server.takeRequest().body.readUtf8()
            val operation = JsonParser.parseString(pending.body).asJsonObject.string("operation_id")
            assertTrue(firstBody.contains(operation)); assertTrue(secondBody.contains(operation))
            assertTrue(secondBody.contains("1250")); assertEquals(pending, drafts.load(api.scope()))
            drafts.clear(api.scope()); assertNull(drafts.load(api.scope()))
        }
    }

    @Test fun receiptDownloadsStayAuthenticatedAndRejectExternalOrTraversingPaths() = runBlocking {
        MockWebServer().use { server ->
            val api = ErpClient(MemoryLocal()); api.saveHost(server.url("/").toString())
            server.enqueue(response(login())); api.login("ana", "12345678"); server.takeRequest()
            var opened = ""
            val platform = PlatformUi(image = {}, imagePicker = {}, scanner = { _, _ -> }, openDocument = { bytes, mime, filename ->
                assertArrayEquals(pdf, bytes); assertEquals("application/pdf", mime); opened = filename
            })
            val filename = "$productId.pdf"
            for (path in listOf("https://example.org/$filename", "/uploads/receipts/$filename", "/api/v2/receipts/../$filename"))
                assertTrue(runCatching { api.openExpenseReceipt(path, platform) }.isFailure)
            assertEquals(1, server.requestCount)
            server.enqueue(MockResponse().setHeader("Content-Type", "application/pdf").setBody(okio.Buffer().write(pdf)))
            api.openExpenseReceipt("/api/v2/receipts/$filename", platform)
            val request = server.takeRequest(); assertEquals("Bearer persisted-token", request.getHeader("Authorization")); assertEquals(storeId, request.getHeader("X-Store-Id"))
            assertEquals(filename, opened)
        }
    }

    @Test fun unifiedScreensUnderstandLegacyAliasesAndKeepExactServerScreenKeys() {
        val role = JsonParser.parseString("""{"screens":["inventario","catalogo_precios","compras"]}""").asJsonObject
        val permissions = effectiveRolePermissions(role)
        assertTrue(permissions.containsAll(listOf("gastos.ver", "gastos.registrar", "productos.crear", "inventario.ajustar")))
        assertEquals(listOf("inventory_catalog", "expenses", "kardex", "profile"), selectedStoreScreens(permissions))
        assertEquals(listOf("inventario_catalogo", "gastos"), roleApiScreens(listOf("inventory_catalog", "expenses")))
        assertFalse(STORE_SCREENS.any { it.id in listOf("inventory", "products", "purchases") })
    }

    @Test fun startingANewSaleClearsTheDraftButNeverDiscardsAnUnconfirmedChargeAndChangeIsExact() {
        val vm = SaleViewModel(DraftStore(MemoryLocal()), DraftScope("server", "user", "store"))
        vm.update(vm.draft.add(Product(productId, "SKU", "CAFÉ", is_configured = true, sale_price_cents = 199, stock = 3)))
        vm.newSale(); assertTrue(vm.draft.cart.isEmpty())
        vm.update(vm.draft.add(Product(productId, "SKU", "CAFÉ", is_configured = true, sale_price_cents = 199, stock = 3)))
        vm.begin(PaymentMethod.TARJETA, null, null)
        assertThrows(IllegalStateException::class.java) { vm.newSale() }
        assertNotNull(vm.draft.pending)
        assertEquals(301L, cashChange(500, 199)); assertEquals(-1L, cashChange(198, 199))
        assertEquals(50L, cashChange(150, 100)) // mixed: change uses the cash portion, not the digital amount.
    }
}

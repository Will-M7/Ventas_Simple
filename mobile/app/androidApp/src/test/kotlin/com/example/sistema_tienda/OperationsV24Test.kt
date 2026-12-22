package com.example.sistema_tienda

import com.example.sistema_tienda.erp.*
import com.google.gson.JsonParser
import com.google.zxing.common.BitArray
import com.google.zxing.oned.Code128Reader
import com.google.zxing.oned.EAN13Reader
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class OperationsV24Test {
    private val userId = "11111111-1111-4111-8111-111111111111"
    private val storeId = "22222222-2222-4222-8222-222222222222"
    private val coffee = Product(
        "33333333-3333-4333-8333-333333333333", "SKU-1", "Café",
        barcode = "5901234123457", internal_code = "CAFE-01",
        is_configured = true, sale_price_cents = 199, average_cost_cents = 101, stock = 8,
    )
    private val tea = coffee.copy(
        id = "44444444-4444-4444-8444-444444444444", sku = "SKU-2", name = "Té", average_cost_cents = 250,
    )
    private val operation = "55555555-5555-4555-8555-555555555555"

    private fun json(body: String) = JsonParser.parseString(body).asJsonObject

    private fun response(body: String, status: Int = 200) =
        MockResponse().setResponseCode(status).setHeader("Content-Type", "application/json").setBody(body)

    private suspend fun login(server: MockWebServer, local: MemoryLocal): ErpClient {
        val api = ErpClient(local)
        api.saveHost(server.url("/").toString())
        server.enqueue(response("""
            {"token":"local-test-token","expires_in":604800,
             "user":{"id":"$userId","username":"ana","full_name":"Ana Pérez","system_role":"NONE"},
             "accessible_stores":[{"id":"$storeId","code":"T1","name":"Centro",
              "permissions":["gastos.ver","gastos.registrar","productos.ver","productos.editar_global"]}]}
        """.trimIndent()))
        api.login("ana", "12345678")
        server.takeRequest()
        return api
    }

    @Test fun rotationKeepsTheCropOnTheSamePixelsAndLargePhotosFitTheUploadBounds() {
        val edit = PhotoCropRotate(crop = CropBox(.25f, .25f, .75f, .5f))
        assertEquals(PhotoPixels(100, 75, 200, 75), edit.pixels(400, 300))
        val rotated = edit.rotate()
        assertEquals(PhotoPixels(150, 100, 75, 200), rotated.pixels(400, 300))
        assertEquals(edit, rotated.rotate().rotate().rotate())
        assertEquals(1400 to 700, photoFit(6000, 3000).let { it.width to it.height })
        assertEquals(700 to 1400, photoFit(3000, 6000).let { it.width to it.height })
        assertEquals(400 to 300, photoFit(400, 300).let { it.width to it.height })
        assertEquals(4, photoSampleSize(8000, 6000))
        assertEquals(1, photoSampleSize(400, 300))
    }

    @Test fun quickAndIdentifiedSalesSendTheirCustomerFieldsAndReplayTheSameOperation() {
        val cart = SaleDraft().add(coffee).add(coffee)
        val quick = cart.begin(PaymentMethod.YAPE_PLIN, null, null, newId = { operation }).pending!!
        assertEquals("RAPIDA", SaleCustomer.fromBody(json(quick.payload)).type)
        assertFalse(json(quick.payload).has("customer_name"))

        val person = cart.begin(PaymentMethod.TARJETA, null, null,
            SaleCustomer("PERSONA", " Ana Pérez ", " 70123456 "), " 999123456 ", newId = { operation })
        val personBody = json(person.pending!!.payload)
        assertEquals("PERSONA", personBody.string("customer_type"))
        assertEquals("Ana Pérez", personBody.string("customer_name"))
        assertEquals("70123456", personBody.string("customer_doc"))
        assertFalse(personBody.has("customer_phone"))
        assertEquals("999123456", person.pending.customerPhone)
        assertFalse(person.remove(coffee.id).editable)
        assertEquals(person.cart, person.remove(coffee.id).cart)
        val local = MemoryLocal()
        val scope = DraftScope("http://localhost/", userId, storeId)
        DraftStore(local).save(scope, person)
        val restored = DraftStore(local).load(scope)
        assertEquals(person, restored)
        assertEquals(operation, restored.begin(PaymentMethod.TRANSFERENCIA, null, null).pending!!.operationId)

        val company = cart.begin(PaymentMethod.TRANSFERENCIA, null, null,
            SaleCustomer("EMPRESA", "Comercial SAC", "20123456789", " Av. Lima 123 "),
            newId = { operation }).validated()
        val companyBody = json(company.pending!!.payload)
        assertEquals("EMPRESA", companyBody.string("customer_type"))
        assertEquals("Comercial SAC", companyBody.string("customer_name"))
        assertEquals("20123456789", companyBody.string("customer_doc"))
        assertEquals("Av. Lima 123", companyBody.string("customer_address"))
        assertThrows(IllegalArgumentException::class.java) {
            cart.begin(PaymentMethod.TARJETA, null, null, SaleCustomer("PERSONA", " "))
        }
        assertThrows(IllegalArgumentException::class.java) {
            cart.begin(PaymentMethod.TARJETA, null, null, SaleCustomer("EMPRESA", "Comercial SAC", "20123456A89"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            cart.begin(PaymentMethod.TARJETA, null, null, SaleCustomer("EMPRESA", "", "20123456789"))
        }
        assertEquals(102L, cashBalance("5,00", cart.totalCents))
        assertEquals(-1L, cashBalance("3.97", cart.totalCents))
        assertNull(cashBalance("texto", cart.totalCents))
    }

    @Test fun productEntriesSumEditedCostsAndOperationalExpensesUseTheChosenPaymentSource() {
        val first = addExpenseProduct(emptyList(), coffee)
        val cart = addExpenseProduct(addExpenseProduct(first, coffee), tea)
        assertEquals(listOf("2", "1"), cart.map { it.quantity })
        assertEquals(listOf(202L, 250L), cart.map { it.subtotal() })
        val edited = listOf(cart[0].copy(quantity = "3", cost = "1.25"), cart[1].copy(cost = "1,99"))
        val purchase = expensePayload("COMPRA_MERCADERIA", "", "", "", "ADMINISTRACION", edited)
        assertEquals(574L, purchase.long("total_cents"))
        assertEquals("ADMINISTRACION", purchase.string("payment_source"))
        val items = purchase.getAsJsonArray("items").map { it.asJsonObject }
        assertEquals(listOf(coffee.id, tea.id), items.map { it.string("product_id") })
        assertEquals(listOf(3L, 1L), items.map { it.long("quantity") })
        assertEquals(listOf(125L, 199L), items.map { it.long("unit_cost_cents") })
        assertThrows(IllegalArgumentException::class.java) {
            expensePayload("COMPRA_MERCADERIA", "", "", "", "CAJA_CHICA", listOf(cart[0].copy(quantity = "0")))
        }

        for (category in listOf("PASAJES", "ENVIOS", "LIMPIEZA", "ALQUILER", "AGUA", "LUZ", "OTROS")) {
            val expense = expensePayload("GASTO_OPERATIVO", category, "Pago del día", "12,50", "CAJA_CHICA", emptyList())
            assertEquals(category, expense.string("category"))
            assertEquals("CAJA_CHICA", expense.string("payment_source"))
            assertEquals(1250L, expense.long("total_cents"))
            assertFalse(expense.has("items"))
        }
    }

    @Test fun merchandiseWithoutAReceiptSendsOneJsonOperationAndPreservesItsIdForRetry() = runBlocking {
        MockWebServer().use { server ->
            val local = MemoryLocal()
            val api = login(server, local)
            val cart = addExpenseProduct(addExpenseProduct(emptyList(), coffee), tea)
            val body = expensePayload("COMPRA_MERCADERIA", "", "", "", "ADMINISTRACION", cart)
            val pending = ExpenseDraftStore(local).save(api.scope(), body, null)
            assertNull(pending.optionalAttachment())
            val restored = ErpClient(local)
            val replay = ExpenseDraftStore(local).load(restored.scope())!!
            assertEquals(pending, replay)
            server.enqueue(response("""{"error":{"code":"busy","message":"Vuelve a intentar"}}""", 503))
            assertEquals(503, (runCatching { restored.sendExpense(replay) }.exceptionOrNull() as ApiError).status)
            server.enqueue(response("""{"id":"expense","total_cents":351}"""))
            assertEquals("expense", restored.sendExpense(replay).string("id"))
            for (attempt in 1..2) {
                val request = server.takeRequest()
                assertEquals("POST", request.method)
                assertEquals("/api/v2/stores/$storeId/expenses", request.path)
                assertTrue(request.getHeader("Content-Type")!!.startsWith("application/json"))
                val sent = json(request.body.readUtf8())
                assertEquals(json(pending.body), sent)
                assertEquals(2, sent.getAsJsonArray("items").size())
                UUID.fromString(sent.string("operation_id"))
            }
            assertEquals(3, server.requestCount)
        }
    }

    @Test fun theProductCodeIsIndependentAndPhotoUploadsKeepTheServerError() = runBlocking {
        val product = productPayload(" Café ", coffee.barcode!!, "", "", "", "1.01", "1.99",
            "8", "0", true, true, internalCode = " CAFE-01 ")
        assertEquals(coffee.barcode, product.string("barcode"))
        assertEquals(coffee.internal_code, product.string("internal_code"))
        MockWebServer().use { server ->
            val api = login(server, MemoryLocal())
            server.enqueue(response("""{"error":{"code":"image_invalid","message":"Foto rechazada por el servidor"}}""", 422))
            val photo = byteArrayOf(-1, -40, -1, -39)
            val error = runCatching { api.uploadImage(coffee.id, photo, "image/jpeg") }.exceptionOrNull() as ApiError
            assertEquals(422, error.status)
            assertEquals("Foto rechazada por el servidor", error.message)
            val request = server.takeRequest()
            assertEquals("/api/v2/products/${coffee.id}/image", request.path)
            assertTrue(request.getHeader("Content-Type")!!.startsWith("multipart/form-data"))
            assertTrue(request.body.readUtf8().contains("name=\"image\"; filename=\"producto.jpg\""))
        }
    }

    @Test fun barcodeReadersDecodeBothFormatsAndTheLabelSheetHasValidPageOffsets() {
        fun bits(label: BarcodeLabel) = BitArray(label.modules.size).apply {
            label.modules.forEachIndexed { index, black -> if (black) set(index) }
        }
        val ean = barcodeLabel("Café (250 g)", "590123412345", LabelFormat.EAN13)
        assertEquals("5901234123457", EAN13Reader().decodeRow(0, bits(ean), null).text)
        assertThrows(IllegalArgumentException::class.java) {
            barcodeLabel("Café", "5901234123458", LabelFormat.EAN13)
        }
        val autoEan = barcodeLabel("Café", generatedBarcode(LabelFormat.EAN13), LabelFormat.EAN13)
        assertEquals(autoEan.value, EAN13Reader().decodeRow(0, bits(autoEan), null).text)
        val auto128 = barcodeLabel("Té", generatedBarcode(LabelFormat.CODE128), LabelFormat.CODE128)
        assertEquals(auto128.value, Code128Reader().decodeRow(0, bits(auto128), null).text)
        val pdf = barcodeLabelPdf(List(17) { ean }).toString(charset("windows-1252"))
        assertTrue(pdf.startsWith("%PDF-1.4\n"))
        assertTrue(pdf.contains("/Type /Pages /Count 2 /Kids [4 0 R 6 0 R]"))
        assertTrue(pdf.contains("Café \\(250 g\\)"))
        val offset = pdf.substringAfter("startxref\n").substringBefore('\n').toInt()
        assertTrue(pdf.substring(offset).startsWith("xref\n0 8\n"))
    }

    @Test fun salesHistoryCanShowAReceiptSummaryWithNullCustomerAndMissingItems() {
        val page = json("""
            {"total":null,"items":[null,false,{"id":null},
              {"id":"sale-1","store_id":"$storeId","receipt_series":"B001","receipt_number":4,
               "created_at":"2026-12-11T14:00:00Z","channel":"POS","payment_method":"TARJETA","total_cents":199,
               "customer_name":null,"customer_doc":null,"items":null,"payment_breakdown":null}]}
        """.trimIndent())
        val (rows, total) = parseSalesPage(page)
        assertEquals(1L, total)
        val row = rows.single()
        assertEquals("", row.string("customer_name"))
        assertEquals("", row.string("customer_doc"))
        assertTrue(row.objectRows("payment_breakdown").isEmpty())
        val receipt = SaleReceipt.fromSale(row, ReceiptStore(storeId, "T1", "Centro"))
        assertEquals("B001-000004", receipt.reference)
        assertEquals(199L, receipt.totalCents)
        assertFalse(receipt.itemsAvailable)
        assertTrue(receipt.items.isEmpty())
        assertTrue(parseSalesPage(json("""{"items":null,"total":0}""")).first.isEmpty())
    }

    @Test fun aliasesAreNormalizedForNewPurchaseLines() {
        val aliases = listOf(" Café ", " ", "tinto", " TINTO ", "arábica")
        val normalized = normalizedAliases(aliases, "CAFÉ")
        assertEquals(listOf("TINTO", "ARÁBICA"), normalized)
        val line = ExpenseLineInput("new:123", "2", "2.10", "CAFÉ", "3.40", "123", aliases = aliases)
        assertEquals(normalized, line.item().getAsJsonObject("product").stringRows("search_aliases"))
    }

    @Test fun generatedProductHonorsSetupAndEanLengths() = runBlocking {
        assertFalse(canGenerate(false, false))
        assertFalse(canGenerate(false, null))
        assertTrue(canGenerate(true, false))
        assertTrue(canGenerate(false, true))
        MockWebServer().use { server ->
            val api = login(server, MemoryLocal())
            server.enqueue(response("""{"barcode":"5901234123457"}"""))
            val draft = ProductLookup(api.nextBarcode(false), null, true, generated = true)
            assertTrue(draft.generated && !draft.linked && validEan(draft.barcode))
            assertTrue(server.takeRequest().path!!.endsWith("/products/next-barcode"))
            server.enqueue(response("""{"barcode":"96385074"}"""))
            assertEquals("96385074", api.nextBarcode(true, 8))
            assertTrue(server.takeRequest().path!!.endsWith("/expenses/next-barcode?digits=8"))
            assertFalse(validEan("96385070"))
        }
    }

    @Test fun hidAcceptsFastBurstsWithTabAndEnterOnly() {
        val reader = HidScannerAccumulator()
        for (terminator in listOf(9, 13)) {
            "900123".forEachIndexed { i, digit -> reader.input(digit.code, 10L * i) }
            assertEquals("900123", reader.input(terminator, 65L))
            "900123".forEachIndexed { i, digit -> reader.input(digit.code, 95L * i) }
            assertNull(reader.input(terminator, 490L))
        }
    }

    @Test fun scannerModeIsLocalAndCameraCannotBeEnabledOnDesktop() {
        val local = MemoryLocal()
        val android = ScannerPreference(local, true)
        assertEquals(PosScanner.CAMERA, android.read())
        android.save(PosScanner.HID)
        assertEquals(PosScanner.HID, ScannerPreference(local, true).read())
        android.save(PosScanner.CAMERA)
        val desktop = ScannerPreference(local, false)
        assertEquals(PosScanner.HID, desktop.read())
        assertThrows(IllegalArgumentException::class.java) { desktop.save(PosScanner.CAMERA) }
    }

    @Test fun reportDownloadsAreAuthenticatedAndBoundToStore() = runBlocking {
        MockWebServer().use { server ->
            val api = login(server, MemoryLocal())
            for ((extension, magic) in mapOf("xlsx" to "PK", "pdf" to "%PDF-")) {
                server.enqueue(MockResponse().setBody(magic + "test"))
                assertArrayEquals((magic + "test").toByteArray(), api.downloadInventory(extension, "café"))
                val request = server.takeRequest()
                assertEquals("Bearer local-test-token", request.getHeader("Authorization"))
                assertEquals(storeId, request.getHeader("X-Store-Id"))
                assertEquals("/api/v2/branches/$storeId/products/export", request.requestUrl!!.encodedPath)
                assertEquals(extension, request.requestUrl!!.queryParameter("format"))
                assertEquals("café", request.requestUrl!!.queryParameter("q"))
            }
            server.enqueue(MockResponse().setBody("<html>"))
            assertTrue(runCatching { api.downloadInventory("pdf", "") }.isFailure)
        }
    }
}

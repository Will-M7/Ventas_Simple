package com.example.sistema_tienda

import com.example.sistema_tienda.erp.*
import com.google.gson.Gson
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class MemoryLocal : LocalStore {
    val values = mutableMapOf<String, String>()
    var failWrites = false
    @Synchronized override fun read(key: String) = values[key]
    @Synchronized override fun write(key: String, value: String?) {
        check(!failWrites) { "Disk full" }
        if (value == null) values.remove(key) else values[key] = value
    }
}

class SaleDraftTest {
    private val product = Product("11111111-1111-4111-8111-111111111111", "TEST", "Producto", is_configured = true, sale_price_cents = 20L, stock = 2)
    private val scope = DraftScope("http://localhost:3001/", UUID.randomUUID().toString(), UUID.randomUUID().toString())
    @Test fun quantityStockAndCentsStaySeparate() {
        val first = SaleDraft().add(product)
        val second = first.add(product)
        assertEquals(2, second.cart.single().quantity)
        assertEquals(2, second.cart.single().product.stock)
        assertEquals(second, second.add(product))
        assertEquals(1, second.decrease(product.id).cart.single().quantity)
        assertEquals(40L, second.totalCents)
    }
    @Test fun uncertainSaleLocksEverythingAndReusesEntirePayload() {
        val draft = SaleDraft().add(product).begin(PaymentMethod.MIXTO, "44444444-4444-4444-8444-444444444444", 10L)
        assertFalse(draft.editable)
        assertEquals(draft, draft.add(product))
        assertEquals(draft, draft.decrease(product.id))
        assertEquals(draft, draft.begin(PaymentMethod.TARJETA, null, null) { error("Must reuse UUID") })
        val restored = Gson().fromJson(Gson().toJson(draft), SaleDraft::class.java).validated()
        assertEquals(draft, restored)
    }
    @Test fun uuidAndImmutablePayloadPersistBeforeSendingAndSurviveRecreation() {
        val local = MemoryLocal()
        val vm = SaleViewModel(DraftStore(local), scope)
        vm.update(SaleDraft().add(product))
        val pending = vm.begin(PaymentMethod.TRANSFERENCIA, null, null)
        UUID.fromString(pending.operationId)
        val recovered = SaleViewModel(DraftStore(local), scope)
        assertEquals(pending, recovered.draft.pending)
        assertTrue(local.values.values.single().contains(pending.operationId))
        assertEquals(pending, recovered.begin(PaymentMethod.EFECTIVO, null, null))
    }
    @Test fun persistenceIsIsolatedByServerUserAndStore() {
        val local = MemoryLocal(); val store = DraftStore(local)
        val draft = SaleDraft().add(product).begin(PaymentMethod.TARJETA, null, null)
        store.save(scope, draft)
        assertEquals(draft, DraftStore(local).load(scope))
        for (other in listOf(scope.copy(serverUrl = "https://other/"), scope.copy(userId = UUID.randomUUID().toString()), scope.copy(storeId = UUID.randomUUID().toString()))) {
            assertEquals(SaleDraft(), store.load(other))
            store.save(other, SaleDraft())
        }
        assertEquals(draft, store.load(scope))
    }
    @Test fun persistenceFailureDoesNotExposeAnUnpersistedPendingSale() {
        val local = MemoryLocal(); val vm = SaleViewModel(DraftStore(local), scope)
        vm.update(SaleDraft().add(product)); local.failWrites = true
        assertThrows(IllegalStateException::class.java) { vm.begin(PaymentMethod.YAPE_PLIN, null, null) }
        assertNull(vm.draft.pending)
    }
    @Test fun mixedCashRequiresValidComponentAndCashSession() {
        val draft = SaleDraft().add(product)
        for (amount in listOf(null, -1L, 21L)) assertThrows(IllegalArgumentException::class.java) { draft.begin(PaymentMethod.MIXTO, "44444444-4444-4444-8444-444444444444", amount) }
        assertThrows(IllegalArgumentException::class.java) { draft.begin(PaymentMethod.EFECTIVO, null, null) }
        assertNotNull(draft.begin(PaymentMethod.MIXTO, "44444444-4444-4444-8444-444444444444", 0L).pending)
        assertNotNull(draft.begin(PaymentMethod.MIXTO, "44444444-4444-4444-8444-444444444444", 20L).pending)
    }
    @Test fun unconfiguredInactiveAndEmptyProductsCannotEnterCart() {
        for (p in listOf(product.copy(is_configured = false), product.copy(stock = 0), product.copy(is_active = false), product.copy(sale_price_cents = null))) assertTrue(SaleDraft().add(p).cart.isEmpty())
    }
    @Test fun overflowFailsWithoutUpdatingPersistedCart() {
        val p = product.copy(sale_price_cents = Long.MAX_VALUE)
        val first = SaleDraft().add(p)
        assertThrows(ArithmeticException::class.java) { first.add(p) }
        assertEquals(Long.MAX_VALUE, first.totalCents)
    }
    @Test fun corruptedDraftFailsClosed() {
        val local = MemoryLocal(); local.values[scope.key()] = "{broken"
        assertThrows(IllegalStateException::class.java) { DraftStore(local).load(scope) }
    }
    @Test fun operationPayloadHasOnlyServerSupportedSaleFields() {
        val draft = SaleDraft().add(product).begin(PaymentMethod.YAPE_PLIN, null, null)
        val body = com.google.gson.JsonParser.parseString(draft.pending!!.payload).asJsonObject
        assertEquals(setOf("operation_id", "payment_method", "items"), body.keySet())
        assertEquals(setOf("product_id", "quantity"), body.getAsJsonArray("items")[0].asJsonObject.keySet())
    }
}

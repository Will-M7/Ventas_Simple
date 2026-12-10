package com.example.sistema_tienda

import com.example.sistema_tienda.erp.*
import org.junit.Assert.*
import org.junit.Test

class OperationalUxTest {
    @Test
    fun irreversibleActionsRequireImpactConfirmation() {
        for (command in
            listOf(
                ActionSpec("Anular Venta", "stores/s/sales/v/void", kind = "void"),
                ActionSpec("Cerrar Caja", "stores/s/cash-sessions/c/close"),
                ActionSpec("Cerrar Período", "accounting/periods/close"),
                ActionSpec("Retirar Rol", "stores/s/roles/r", "DELETE"),
            )) assertNotNull(command.title, operationImpact(command, emptyMap()))
        assertNotNull(
            operationImpact(
                ActionSpec("Cambiar actividad", "users/u/status", "PATCH"),
                mapOf("is_active" to "false"),
            )
        )
        assertNotNull(
            operationImpact(
                ActionSpec("Cancelar pedido", "stores/s/web-orders/o/status"),
                mapOf("status" to "CANCELADO"),
            )
        )
        assertNull(
            operationImpact(
                ActionSpec("Guardar Sucursal", "stores/s", "PATCH"),
                mapOf("name" to "Centro", "is_active" to "true"),
            )
        )
        assertNull(
            operationImpact(
                ActionSpec("Listo", "stores/s/web-orders/o/status"),
                mapOf("status" to "LISTO_RECOJO"),
            )
        )
    }

    @Test
    fun webQueueAndNextStepFollowThePhysicalFulfillmentFlow() {
        assertEquals(
            listOf("PAGADO_RESERVADO", "LISTO_RECOJO", "PENDIENTE_PAGO", "ENTREGADO", "HISTORIAL"),
            operationalOrderStates,
        )
        assertEquals("Marcar Listo para Recojo", nextOrderAction("PAGADO_RESERVADO", false))
        assertEquals("Confirmar Entrega al Cliente", nextOrderAction("LISTO_RECOJO", false))
        assertNull(nextOrderAction("PENDIENTE_PAGO", false))
        assertEquals("Confirmar Pago Manual", nextOrderAction("PENDIENTE_PAGO", true))
        for (status in listOf("ENTREGADO", "CANCELADO", "EXPIRADO")) assertNull(
            nextOrderAction(status, true)
        )
    }

    @Test
    fun stockAlertsIncludeTheExactMinimumAndAmountsRemainInteger() {
        val product = Product("product", "SKU", "Producto", min_stock = 5, stock = 5)
        assertTrue(lowStock(product))
        assertTrue(lowStock(product.copy(stock = 0)))
        assertFalse(lowStock(product.copy(stock = 6)))
        assertFalse(lowStock(product.copy(min_stock = null)))
        assertEquals(0L, cashDifference(11340, 11340))
        assertEquals(-10L, cashDifference(11330, 11340))
        assertEquals(10L, cashDifference(11350, 11340))
        assertThrows(ArithmeticException::class.java) { cashDifference(Long.MAX_VALUE, -1) }
    }
}

package com.example.sistema_tienda

import com.example.sistema_tienda.erp.*
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class MoneyAndPermissionsTest {
    @Test
    fun everyLongIncludingExtremesRoundTripsExactly() {
        val random = Random(42)
        val values =
            listOf(Long.MIN_VALUE, Long.MAX_VALUE, 0L, 1L, -1L, 100L, 1550L, 9007199254740993L) +
                List(10000) { random.nextLong() }
        values.forEach { assertEquals(it, parseAmountToCents(formatCents(it))) }
        assertEquals("-92233720368547758.08", formatCents(Long.MIN_VALUE))
    }

    @Test
    fun parserRejectsFractionsBeyondCentsAndOverflow() {
        for (input in
            listOf(
                "",
                "1.001",
                "NaN",
                "Infinity",
                "1e3",
                "1 000.00",
                "1,000.00",
                ".5",
                "1.",
                "92233720368547758.08",
                "-92233720368547758.09",
            )) assertNull(input, parseAmountToCents(input))
        assertEquals(1550L, parseAmountToCents("15,50"))
        assertEquals(100L, parseAmountToCents("+1"))
        assertEquals(120L, parseAmountToCents(" 0001.2 "))
    }

    @Test
    fun unifiedAdministratorHasFinancialAccessButNeverReceivesPosOrCashWrites() {
        val p = PermissionChecker("SUPER_ADMIN", PermissionChecker.OPERATIONAL_PERMISSIONS.toList())
        assertTrue(p.isSuperAdmin())
        assertFalse(p.isEconomista())
        PermissionChecker.OPERATIONAL_PERMISSIONS.forEach {
            assertEquals(it, it in PermissionChecker.STRUCTURAL_PERMISSIONS || it in listOf("dashboard.finanzas_tienda", "dashboard.consolidado_global"), p.can(it))
        }
        assertTrue(p.can("stores.manage"))
        assertTrue(p.can("accounting.journal"))
        assertTrue(p.can("accounting.close"))
        assertTrue(p.can("accounting.adjustments"))
        assertFalse(p.can("typo"))
        assertEquals(24, PermissionChecker.OPERATIONAL_PERMISSIONS.size)
    }

    @Test
    fun economistIsReadOnlyForOperationsEvenIfPayloadClaimsWritePermissions() {
        val p = PermissionChecker("ECONOMISTA", PermissionChecker.OPERATIONAL_PERMISSIONS.toList())
        assertTrue(p.isEconomista())
        assertTrue(p.can("accounting.adjustments"))
        assertTrue(p.can("accounting.close"))
        assertTrue(p.can("accounting.journal"))
        assertTrue(p.can("productos.ver"))
        assertTrue(p.can("dashboard.consolidado_global"))
        assertTrue(p.can("personal.ver"))
        for (key in
            listOf(
                "pos.vender",
                "pos.anular_venta",
                "tienda.gestionar_roles",
                "stores.manage",
                "caja.abrir_cerrar",
                "personal.registrar_pago",
            )) assertFalse(key, p.can(key))
    }

    @Test
    fun dynamicRolesAreResolvedIndependentlyPerStoreWithoutRoleNameChecks() {
        val first = PermissionChecker("NONE", listOf("pos.vender", "productos.ver"))
        val second = PermissionChecker("NONE", listOf("dashboard.operativo_tienda", "personal.ver"))
        assertTrue(first.can("pos.vender"))
        assertFalse(second.can("pos.vender"))
        assertFalse(first.can("dashboard.finanzas_tienda"))
        assertTrue(second.can("dashboard.operativo_tienda"))
        assertFalse(
            PermissionChecker("NONE", listOf("accounting.close", "stores.manage"))
                .can("accounting.close")
        )
        assertFalse(PermissionChecker("NONE", emptyList()).can("productos.ver"))
    }

    @Test
    fun serverAddressDefaultsToV2And3001() {
        assertEquals("http://192.168.1.20:3001/", ServerAddress.normalize("192.168.1.20"))
        assertEquals(
            "https://example.org/prefix/api/v2/",
            ServerAddress.api("https://example.org/prefix/"),
        )
        for (input in
            listOf(
                "",
                "ftp://example.org",
                "http://u:p@example.org",
                "https://example.org/?token=x",
                "https://example.org/#fragment",
            )) assertThrows(IllegalArgumentException::class.java) { ServerAddress.normalize(input) }
    }
}

package com.example.sistema_tienda

import com.example.sistema_tienda.erp.*
import org.junit.Assert.*
import org.junit.Test

class WorkspaceNavigationTest {
    private fun session(role: String = "NONE", permissions: List<String> = emptyList(), screens: List<String>? = null, root: Boolean = false, assigned: Boolean = true): Session {
        val store = AccessibleStore("store", "T1", "Centro", permissions = permissions)
        return Session("http://localhost/", LoginResponse("token", 604800,
            ErpUser("user", "ana", "Ana", role, root, screens), if (assigned) listOf(store) else emptyList()),
            if (assigned && role == "NONE") store.id else null)
    }

    @Test fun rootHasFiveScreensAndOtherAdministratorsOnlyTheirOwnGlobalGrants() {
        val root = session("SUPER_ADMIN", screens = emptyList(), root = true)
        assertEquals(listOf("Sucursales", "Usuarios", "Finanzas Globales", "Auditoría", "Perfil"), workspaceTabs(root).map { it.title })
        assertFalse(requiresStoreSelection(root))
        assertEquals(listOf("finance", "profile"), workspaceTabs(session("SUPER_ADMIN", screens = listOf("finanzas_globales"))).map { it.id })
        assertEquals(listOf("profile"), workspaceTabs(session("SUPER_ADMIN", screens = emptyList())).map { it.id })
        assertEquals(listOf("finance", "profile"), workspaceTabs(session("ECONOMISTA")).map { it.id })
    }

    @Test fun unifiedStoreScreensAreReachableFromMore() {
        val full = session(permissions = PermissionChecker.OPERATIONAL_PERMISSIONS.toList())
        val screens = workspaceScreens(full)
        assertEquals(STORE_SCREENS.map { it.id }, screens.map { it.id })
        assertEquals(11, screens.size)
        assertTrue(screens.all { it.modules == listOf(it.id) })
        val tabs = workspaceTabs(full)
        assertEquals(listOf("pos", "sales", "web", "more", "profile"), tabs.map { it.id })
        assertEquals(screens.drop(3).dropLast(1).map { it.id }, tabs[3].modules)
        assertEquals(screens.map { it.id }.toSet(), (tabs.filter { it.id != "more" }.map { it.id } + tabs[3].modules).toSet())
    }

    @Test fun fourTotalScreensFitDirectlyAndFiveUseMoreWithoutDuplicatingProfile() {
        val four = session(permissions = listOf("pos.vender", "pos.anular_venta", "pos.ver_pedidos_web"))
        assertEquals(listOf("pos", "sales", "web", "profile"), workspaceTabs(four).map { it.id })
        val five = session(permissions = listOf("pos.vender", "pos.anular_venta", "pos.ver_pedidos_web", "caja.ver_historial"))
        assertEquals(listOf("pos", "sales", "web", "more", "profile"), workspaceTabs(five).map { it.id })
        assertEquals(listOf("cash"), workspaceTabs(five)[3].modules)
        assertEquals(1, workspaceTabs(five).count { it.id == "profile" })
    }

    @Test fun sharedCatalogReadsExposeLabelsAlongsideTheAssignedWorkspace() {
        for (screen in STORE_SCREENS.filter { it.id != "profile" }) {
            val own = session(permissions = screen.grants)
            val main = when (screen.id) {
                "inventory_catalog" -> listOf("inventory_catalog", "kardex")
                "barcodes" -> listOf("inventory_catalog")
                else -> listOf(screen.id)
            }
            val labels = listOf("barcodes").filter { "productos.ver" in screen.grants }
            assertEquals(screen.id, main + labels + "profile", workspaceScreens(own).map { it.id })
        }
        assertEquals(listOf("productos"), roleApiScreens(listOf("barcodes")))
        assertEquals(listOf("barcodes", "profile"), selectedStoreScreens(listOf("productos.ver"), listOf("productos")))
        assertTrue(roleScreenGrants(listOf("productos.ver"), listOf("profile"), listOf("barcodes"), listOf("productos")).isEmpty())
        val unassigned = session(assigned = false, permissions = PermissionChecker.OPERATIONAL_PERMISSIONS.toList())
        assertEquals(listOf("profile"), workspaceTabs(unassigned).map { it.id })
        assertFalse(requiresStoreSelection(unassigned))
    }
}

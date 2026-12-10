package com.example.sistema_tienda

import com.example.sistema_tienda.erp.*
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test

class AdministrationPresentationTest {
    private fun row(json: String) = JsonParser.parseString(json).asJsonObject

    @Test
    fun roleCountersShowScreensAndUsersWithoutRawPermissionsOrReferences() {
        val role = row("""{"id":"private-role-id","name":"Atención","permission_keys":["pos.vender","productos.ver","pos.anular_venta","pos.ver_pedidos_web","unknown.internal"]}""")
        val summary = roleSummary(role, 2)
        assertEquals("Atención", summary.name)
        assertEquals("4 pantallas · 2 usuarios", summary.counters)
        assertEquals(listOf("Ventas (POS)", "Historial de Ventas", "Pedidos Web", "Perfil"), summary.screens)
        assertFalse(summary.toString().contains("pos."))
        assertFalse(summary.toString().contains("unknown.internal"))
        assertFalse(summary.toString().contains("private-role-id"))
    }

    @Test
    fun roleCountersHandleSingularEmptyPartialAndMissingData() {
        assertEquals("2 pantallas · 1 usuario", roleSummary(row("""{"permission_keys":["pos.vender","productos.ver"]}"""), 1).counters)
        assertEquals("1 pantalla · 0 usuarios", roleSummary(JsonObject(), 0).counters)
        assertEquals(listOf("Caja y Gastos", "Perfil"), roleSummary(row("""{"permission_keys":["caja.ver_historial"]}"""), null).screens)
        assertTrue(roleSummary(JsonObject(), null).counters.contains("sin información"))
        for (json in listOf("null", "{}", "[null,{},12]"))
            assertTrue(roleSummary(row("""{"permission_keys":$json}"""), 0).screens == listOf("Perfil"))
    }

    @Test
    fun userSummaryContainsOnlyTheAllowedIdentityAndAssignmentFields() {
        val user = row("""{"id":"private-user-id","full_name":"Ana Pérez","username":"ana","system_role":"NONE","is_active":true,"permission_keys":["pos.vender"],"assignments":[null,{"is_active":true,"store_id":"private-store-id","store_name":"Sucursal Centro","role_name":"Atención"}],"created_at":"2026-12-04","notes":"Turno de tarde"}""")
        val summary = userSummary(user)
        assertEquals(UserSummary("Ana Pérez", "@ana", "Atención", "Sucursal Centro", "Activo"), summary)
        for (hidden in listOf("private-", "permission_keys", "pos.vender", "2026-12-04", "Turno de tarde"))
            assertFalse(hidden, summary.toString().contains(hidden))
        assertEquals(listOf("Fecha de registro" to "2026-12-04", "Observaciones" to "Turno de tarde"), secondaryUserDetails(user))
    }

    @Test
    fun nullEmptyAndMalformedAssignmentsNeverCrashOrInventAStore() {
        for (assignments in listOf("null", "[]", "{}", "[null,{},7,\"x\"]", "false")) {
            val user = row("""{"full_name":"Ana","username":"ana","assignments":$assignments}""")
            assertEquals("Sin sucursal", userSummary(user).store)
            assertEquals("Colaborador", userSummary(user).role)
            assertEquals(listOf(user), filterUsers(listOf(user), storeId = "unassigned"))
            assertTrue(filterUsers(listOf(user), storeId = "otra").isEmpty())
        }
        assertEquals("Sin sucursal", userSummary(JsonObject()).store)
        assertNull(activeUserAssignment(JsonObject()))
    }

    @Test
    fun emptyUserFiltersAcceptNullAndWhitespaceSearch() {
        for (query in listOf(null, "", "  ", "ana")) {
            assertTrue(filterUsers(emptyList(), query).isEmpty())
            assertTrue(filterUsers(emptyList(), query, "unassigned").isEmpty())
            assertTrue(filterUsers(emptyList(), query, "centro", true, "NONE").isEmpty())
        }
        val user = row("""{"username":"ana","full_name":null}""")
        assertEquals(listOf(user), filterUsers(listOf(user), null))
        assertEquals(listOf(user), filterUsers(listOf(user), "  @ANA  "))
        assertTrue(filterUsers(listOf(user), "no existe").isEmpty())
    }

    @Test
    fun userFiltersMatchNamesStoresActivityAndSystemRoleIndependently() {
        val assigned = row("""{"username":"ana","full_name":"Ana Pérez","system_role":"NONE","is_active":true,"assignments":[{"store_id":"centro","role_name":"Ventas","store_name":"Centro","is_active":true}]}""")
        val inactive = row("""{"username":"luis","full_name":"Luis","system_role":"NONE","is_active":false,"assignments":[{"store_id":"centro","is_active":false}]}""")
        val admin = row("""{"username":"admin","system_role":"SUPER_ADMIN","is_active":true}""")
        val users = listOf(assigned, inactive, admin)
        assertEquals(listOf(assigned), filterUsers(users, "PÉREZ", "centro", true, "NONE"))
        assertEquals(listOf(inactive), filterUsers(users, storeId = "unassigned", active = false))
        assertEquals(listOf(admin), filterUsers(users, systemRole = "SUPER_ADMIN"))
        assertTrue(filterUsers(users, storeId = "norte").isEmpty())
        assertEquals("Sin sucursal", userSummary(inactive).store)
    }

    @Test
    fun staffCardsUseTheStoreNameAndRespectBothActivityFlags() {
        val staff = row("""{"user_id":"u","store_id":"centro","full_name":"Ana","username":"ana","role_name":"Ventas","is_active":true,"user_is_active":false}""")
        assertEquals("Sucursal Centro", userSummary(staff, "centro", "Sucursal Centro").store)
        assertEquals("Ventas", userSummary(staff).role)
        assertEquals("Inactivo", userSummary(staff).status)
        assertTrue(filterUsers(listOf(staff), active = true).isEmpty())
        assertEquals(listOf(staff), filterUsers(listOf(staff), storeId = "centro"))
        assertEquals("Administrador General", userSummary(row("""{"system_role":"SUPER_ADMIN"}""")).role)
        assertEquals("Administrador General · Finanzas", userSummary(row("""{"system_role":"ECONOMISTA"}""")).role)
    }

    @Test
    fun safeKeysStayUniqueWithDuplicatedOrMissingIdsAndMultipleSections() {
        val ids = listOf("same", "same", "", "", "same:1", "0")
        val keys = listOf("users", "stores", "roles").flatMap { section ->
            ids.mapIndexed { index, id -> administrationItemKey(section, id, index) }
        }
        assertEquals(keys.size, keys.toSet().size)
    }

    @Test
    fun roleCountsIncludeAllAssignedUsersWithoutCountingDuplicatesTwice() {
        val rows = listOf(
            row("""{"id":"a","user_id":"u1","role_id":"r1","is_active":true}"""),
            row("""{"id":"a","user_id":"u1","role_id":"r1","is_active":true}"""),
            row("""{"id":"b","user_id":"u2","role_id":"r1","is_active":false}"""),
            row("""{"id":"c","user_id":"u3","role_id":"r2"}"""), JsonObject(),
        )
        assertEquals(mapOf("r1" to 2L, "r2" to 1L), roleUserCounts(rows))
        assertTrue(roleUserCounts(emptyList()).isEmpty())
    }

    @Test
    fun optionalDetailsUseAnAllowlistAndMalformedFieldsAreSafe() {
        val store = row("""{"id":"hidden","address":"Calle Lima","phone":"123","receipt_series":"B001","permission_keys":["raw"]}""")
        assertEquals(listOf("Dirección" to "Calle Lima", "Teléfono" to "123", "Serie de comprobantes" to "B001"), secondaryStoreDetails(store))
        val malformed = row("""{"full_name":{},"username":[],"is_active":null,"created_at":{},"notes":null,"assignments":[null,{},true]}""")
        assertEquals("Usuario sin nombre", userSummary(malformed).name)
        assertTrue(secondaryUserDetails(malformed).isEmpty())
        assertEquals(1, malformed.objectRows("assignments").size)
    }

    @Test
    fun titleIsShortForGlobalAndAnyFutureStoreRole() {
        val store = AccessibleStore("s", "T001", "Sucursal Centro", role_name = "Nuevo rol")
        fun session(role: String, assigned: Boolean = true) = Session("http://localhost/",
            LoginResponse("token", 604800, ErpUser("u", "ana", "Ana Pérez", role), listOf(store)),
            if (assigned) "s" else null)
        assertEquals("Administrador General", workspaceTitle(session("SUPER_ADMIN")))
        assertEquals("Administrador General", workspaceTitle(session("ECONOMISTA")))
        assertEquals("Sucursal Centro", workspaceTitle(session("NONE")))
        assertEquals("Sucursal Centro", workspaceTitle(session("FUTURE_ROLE")))
        assertEquals("Sin sucursal", workspaceTitle(session("NONE", false)))
    }

    @Test
    fun errorMessagesDoNotExposeTechnicalExceptions() {
        val fallback = "No se pudieron cargar los usuarios. Inténtalo de nuevo."
        assertEquals(fallback, administrationError(IllegalStateException("Infinity maximum height"), fallback))
        assertEquals("No tienes acceso para realizar esta acción.", administrationError(ApiError(403, "forbidden", "raw"), fallback))
    }
    @Test
    fun editingRoleScreensPreservesUnrelatedAndSharedGrants() {
        val sales = "Pantalla de Ventas (POS)"
        val catalog = "Catálogo y Precios de Tienda"
        val original = listOf("tienda.gestionar_roles", "caja.ver_historial", "custom.future")
        val enabled = updateRoleScreens(original, sales, true)
        assertTrue(enabled.containsAll(original))
        assertTrue(enabled.containsAll(screenPermissions.getValue(sales)))
        assertEquals(original, updateRoleScreens(enabled, sales, false))
        val both = updateRoleScreens(enabled, catalog, true)
        val withoutSales = updateRoleScreens(both, sales, false)
        assertFalse("pos.vender" in withoutSales)
        assertTrue(withoutSales.containsAll(screenPermissions.getValue(catalog)))
        assertTrue(withoutSales.containsAll(original))
        assertEquals(withoutSales, updateRoleScreens(withoutSales, "No existe", true))
    }

    @Test
    fun referenceLabelsUseNamesAndNeverFallBackToIds() {
        val user = row("""{"id":"private-user-id","full_name":"Ana Pérez","username":"ana","role_id":"private-role-id","role_name":"Atención"}""")
        assertEquals("Ana Pérez", referenceLabel(user, "user_id"))
        assertEquals("Atención", referenceLabel(user, "role_id"))
        assertEquals("", referenceLabel(JsonObject(), "role_id"))
        assertEquals("", referenceLabel(user, "store_id"))
    }

}

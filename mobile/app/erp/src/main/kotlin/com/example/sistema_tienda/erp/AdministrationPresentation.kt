package com.example.sistema_tienda.erp

import com.google.gson.JsonObject

/** Read optional presentation fields without assuming the server supplied a primitive or array. */
internal fun JsonObject.adminText(key: String): String =
    get(key)?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()

internal fun JsonObject.adminFlag(key: String, default: Boolean = false): Boolean =
    when (adminText(key).lowercase()) {
        "true" -> true
        "false" -> false
        else -> default
    }

internal fun JsonObject.objectRows(key: String): List<JsonObject> =
    get(key)?.takeIf { it.isJsonArray }?.asJsonArray
        ?.filter { it.isJsonObject }?.map { it.asJsonObject }.orEmpty()

internal fun JsonObject.stringRows(key: String): List<String> =
    get(key)?.takeIf { it.isJsonArray }?.asJsonArray
        ?.filter { it.isJsonPrimitive && it.asJsonPrimitive.isString }
        ?.map { it.asString }.orEmpty()

internal fun JsonObject.adminCount(key: String): Long? = adminText(key).toLongOrNull()?.coerceAtLeast(0)

// The index disambiguates repeated/missing IDs. Each list section supplies its own prefix.
internal fun administrationItemKey(section: String, id: String, index: Int) = "$section:$id:$index"

internal fun administrationError(error: Exception, fallback: String): String =
    when {
        error is ApiError && error.status == 401 -> "Tu sesión venció. Inicia sesión nuevamente."
        error is ApiError && error.status == 403 -> "No tienes acceso para realizar esta acción."
        error is java.io.IOException -> "No se pudo conectar. Revisa tu conexión e inténtalo de nuevo."
        else -> fallback
    }

internal fun screenTitle(label: String): String = when (label) {
    "Pantalla de Ventas (POS)" -> "Ventas"
    "Anulación de Ventas" -> "Anulación de ventas"
    "Pedidos Web de Clientes" -> "Pedidos web"
    "Control de Caja y Gastos" -> "Caja y gastos"
    "Inventario, Compras y Kardex" -> "Inventario y compras"
    "Catálogo y Precios de Tienda" -> "Catálogo y precios"
    "Pagos al Personal" -> "Pagos al personal"
    "Panel Operativo de Tienda" -> "Indicadores"
    else -> label
}

internal data class RoleSummary(val name: String, val screens: List<String>, val users: Long?) {
    val counters: String get() =
        "${countLabel(screens.size.toLong(), "pantalla", "pantallas")} · " +
            (users?.let { countLabel(it, "usuario", "usuarios") } ?: "Usuarios sin información")
}

internal fun countLabel(count: Long, singular: String, plural: String) =
    "$count ${if (count == 1L) singular else plural}"

internal fun roleSummary(role: JsonObject, users: Long?): RoleSummary {
    val permissions = effectiveRolePermissions(role)
    val screens = selectedStoreScreens(permissions, role.stringRows("screens")).map { id -> STORE_SCREENS.first { it.id == id }.title }
    return RoleSummary(role.adminText("name").ifBlank { "Rol sin nombre" }, screens, users)
}

internal fun activeUserAssignment(user: JsonObject, storeId: String = ""): JsonObject? =
    user.objectRows("assignments").firstOrNull {
        it.adminFlag("is_active") && (storeId.isBlank() || it.adminText("store_id") == storeId)
    }

internal data class UserSummary(
    val name: String,
    val username: String,
    val role: String,
    val store: String,
    val status: String,
    val google: String = "Google no vinculado",
)

internal fun userSummary(user: JsonObject, storeId: String = "", storeName: String = ""): UserSummary {
    val assignment = activeUserAssignment(user, storeId)
    val directStore = user.adminText("store_name").ifBlank {
        if (storeId.isNotBlank() && user.adminText("store_id") == storeId) storeName else ""
    }
    val role = when (user.adminText("system_role")) {
        "SUPER_ADMIN" -> if (user.adminFlag("is_root_admin")) "Administrador Principal" else user.adminText("global_role_name").ifBlank { "Administrador General" }
        "ECONOMISTA" -> "Administrador General · Finanzas"
        else -> assignment?.adminText("role_name").orEmpty()
            .ifBlank { user.adminText("role_name") }.ifBlank { "Colaborador" }
    }
    val active = user.adminFlag("is_active") && user.adminFlag("user_is_active", true)
    return UserSummary(
        user.adminText("full_name").ifBlank { "Usuario sin nombre" },
        user.adminText("username").removePrefix("@").let { if (it.isBlank()) "Sin nombre de usuario" else "@$it" },
        role,
        assignment?.adminText("store_name").orEmpty().ifBlank { directStore }.ifBlank { "Sin sucursal" },
        if (active) "Activo" else "Inactivo",
        if (user.adminFlag("has_google_linked")) "Google vinculado" else "Google no vinculado",
    )
}

internal fun filterUsers(
    users: List<JsonObject>,
    q: String? = null,
    storeId: String? = null,
    active: Boolean? = null,
    systemRole: String? = null,
): List<JsonObject> {
    val query = q.orEmpty().trim().removePrefix("@").lowercase()
    val store = storeId.orEmpty().trim()
    return users.filter { user ->
        val assignments = user.objectRows("assignments").filter { it.adminFlag("is_active") }
        val matchesStore = when (store) {
            "" -> true
            "unassigned" -> assignments.isEmpty() && user.adminText("store_id").isBlank()
            else -> assignments.any { it.adminText("store_id") == store } || user.adminText("store_id") == store
        }
        val isActive = user.adminFlag("is_active") && user.adminFlag("user_is_active", true)
        val matchesQuery = query.isBlank() || listOf(user.adminText("full_name"), user.adminText("username"))
            .any { it.lowercase().contains(query) }
        matchesQuery && matchesStore && (active == null || active == isActive) &&
            (systemRole.isNullOrBlank() || user.adminText("system_role").ifBlank { "NONE" } == systemRole)
    }
}

internal fun secondaryUserDetails(user: JsonObject): List<Pair<String, String>> =
    listOf("created_at" to "Fecha de registro", "notes" to "Observaciones")
        .mapNotNull { (key, label) -> user.adminText(key).takeIf { it.isNotBlank() }?.let { label to it } }

internal fun secondaryStoreDetails(store: JsonObject): List<Pair<String, String>> =
    listOf("address" to "Dirección", "phone" to "Teléfono", "receipt_series" to "Serie de comprobantes")
        .mapNotNull { (key, label) -> store.adminText(key).takeIf { it.isNotBlank() }?.let { label to it } }

internal fun roleUserCounts(staff: List<JsonObject>): Map<String, Long> =
    staff.filter { it.adminText("role_id").isNotBlank() }
        .groupBy { it.adminText("role_id") }
        .mapValues { (_, rows) -> rows.map { it.adminText("user_id").ifBlank { it.adminText("id") } }
            .filter { it.isNotBlank() }.distinct().size.toLong() }

internal suspend fun loadRoleUserCounts(api: ErpClient, storeId: String): Map<String, Long> {
    val staff = mutableListOf<JsonObject>()
    var offset = 0
    do {
        val response = api.request("stores/$storeId/staff" + queryString(mapOf("limit" to "100", "offset" to "$offset"))).asJsonObject
        val rows = response.objectRows("items")
        staff.addAll(rows)
        offset += rows.size
        val total = response.adminCount("total") ?: offset.toLong()
        check(rows.isNotEmpty() || offset >= total) { "No se pudo completar la lista de usuarios" }
    } while (offset < total)
    return roleUserCounts(staff)
}

internal fun administrationResultTitle(page: String): String = when (page) {
    "roles" -> "Rol guardado"
    "users", "staff" -> "Usuario guardado"
    "stores" -> "Sucursal guardada"
    else -> "Operación confirmada"
}

/** Keep unrelated grants when a screen is toggled, including grants used by older roles. */
internal fun updateRoleScreens(current: List<String>, label: String, checked: Boolean): List<String> {
    val keys = screenPermissions[label] ?: return current
    if (checked) return (current + keys).distinct()
    val shared = screenPermissions.filter { (other, group) ->
        other != label && group.all { it in current }
    }.values.flatten().toSet()
    return current.filterNot { it in keys && it !in shared }.distinct()
}

internal fun referenceLabel(row: JsonObject, fieldKey: String): String = when (fieldKey) {
    "user_id" -> row.adminText("full_name").ifBlank { row.adminText("username") }
    "role_id" -> row.adminText("role_name")
    "store_id" -> row.adminText("store_name")
    "product_id" -> row.adminText("product_name")
    "category_id" -> row.adminText("category_name")
    else -> ""
}

internal fun auditEventSummary(row: JsonObject): String {
    val title = when (row.adminText("event_type")) {
        "VENTA" -> "Venta"; "COMPRA" -> "Compra"; "AJUSTE_INVENTARIO" -> "Ajuste de inventario"
        "APERTURA_CAJA" -> "Apertura de caja"; "CIERRE_CAJA" -> "Cierre de caja"
        "GASTO" -> "Gasto registrado"; "GASTO_CAJA" -> "Gasto de caja"; "PAGO_PERSONAL" -> "Pago al personal"
        "PEDIDO_WEB" -> "Pedido web"; "ANULACION_VENTA" -> "Anulación de venta"
        else -> "Cambio administrativo"
    }
    val store = row.adminText("store_name").takeIf { it.isNotBlank() }?.let { " en $it" }.orEmpty()
    val detail = row.get("details")?.takeIf { it.isJsonObject }?.asJsonObject
    val amount = detail?.let { d -> listOf("total_cents", "amount_cents", "opening_amount_cents", "difference_cents", "unit_cost_cents").firstNotNullOfOrNull { d.adminText(it).toLongOrNull() } }
    val key = amount?.let { "S/ ${formatCents(it)}" } ?: detail?.adminText("quantity")?.takeIf { it.isNotBlank() }?.let { "$it unidades" }
    return title + store + key?.let { " · $it" }.orEmpty()
}

internal fun localBusinessTime(value: String): String = runCatching {
    java.time.OffsetDateTime.parse(value).atZoneSameInstant(java.time.ZoneId.of("America/Lima"))
        .format(java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm"))
}.getOrDefault("Fecha no disponible")

internal fun auditActionLabel(value: String): String = when (value) {
    "global_roles.create" -> "Creación de rol global"
    "global_roles.update" -> "Edición de rol global"
    "global_roles.delete" -> "Eliminación de rol global"
    "auth.google_link" -> "Vinculación de Google"
    "auth.google_unlink" -> "Desvinculación de Google"
    "auth.google_recover_password" -> "Recuperación de contraseña"
    "products.global_price" -> "Actualización de precio en todas las sucursales"
    else -> displayValue(value).takeUnless { it.contains('.') } ?: "Cambio registrado"
}

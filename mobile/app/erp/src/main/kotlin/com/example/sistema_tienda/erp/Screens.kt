package com.example.sistema_tienda.erp

val GLOBAL_SCREEN_TITLES = linkedMapOf(
    "sucursales" to "Sucursales", "usuarios" to "Usuarios",
    "finanzas_globales" to "Finanzas Globales", "auditoria" to "Auditoría",
)

fun validPassword(value: String) = value.codePointCount(0, value.length) >= 8 && value.toByteArray(Charsets.UTF_8).size <= 1024

data class StoreScreenDefinition(
    val id: String, val title: String, val grants: List<String>,
    val access: List<String>, val apiScreens: List<String> = emptyList(),
)

// Preserve the existing server contract: independent screens also use action permissions.
// Shared catalog reads never grant an unrelated workspace screen.
val STORE_SCREENS = listOf(
    StoreScreenDefinition("pos", "Ventas (POS)", listOf("pos.vender", "productos.ver"), listOf("pos.vender"), listOf("pos")),
    StoreScreenDefinition("sales", "Historial de Ventas", listOf("pos.anular_venta"), listOf("pos.anular_venta")),
    StoreScreenDefinition("web", "Pedidos Web", listOf("pos.ver_pedidos_web"), listOf("pos.ver_pedidos_web"), listOf("pedidos_web")),
    StoreScreenDefinition("cash", "Caja", listOf("caja.abrir_cerrar", "caja.registrar_gasto", "caja.ver_historial"), listOf("caja.abrir_cerrar", "caja.ver_historial"), listOf("caja")),
    StoreScreenDefinition("inventory_catalog", "Inventario y Catálogo", listOf("productos.ver", "productos.crear", "productos.editar_global", "inventario.ver", "inventario.ver_kardex", "inventario.ajustar", "tienda.gestionar_precios"), listOf("productos.crear", "productos.editar_global", "inventario.ver", "inventario.ajustar", "tienda.gestionar_precios"), listOf("inventario_catalogo")),
    StoreScreenDefinition("expenses", "Gastos", listOf("gastos.ver", "gastos.registrar", "inventario.ingresar_compra", "caja.registrar_gasto", "productos.ver"), listOf("gastos.ver", "gastos.registrar", "inventario.ingresar_compra"), listOf("gastos")),
    StoreScreenDefinition("kardex", "Kárdex", listOf("inventario.ver_kardex", "productos.ver"), listOf("inventario.ver_kardex")),
    StoreScreenDefinition("dashboard", "Finanzas de Tienda", listOf("dashboard.finanzas_tienda"), listOf("dashboard.finanzas_tienda"), listOf("finanzas_tienda")),
    StoreScreenDefinition("staff", "Personal y Pagos", listOf("personal.ver", "personal.registrar_pago"), listOf("personal.ver", "personal.registrar_pago"), listOf("personal")),
    // The server uses its existing productos screen to grant read access for labels.
    StoreScreenDefinition("barcodes", "Códigos de barras", listOf("productos.ver"), emptyList(), listOf("productos")),
    StoreScreenDefinition("profile", "Perfil", emptyList(), emptyList()),
)

fun selectedStoreScreens(permissions: Collection<String>, apiScreens: Collection<String> = emptyList()): List<String> = STORE_SCREENS.filter { screen ->
    screen.id == "profile" || (screen.id == "barcodes" && "productos" in apiScreens) || screen.access.any(permissions::contains) ||
        (screen.id == "inventory_catalog" && "productos.ver" in permissions && "productos" !in apiScreens &&
            STORE_SCREENS.none { it.id != "inventory_catalog" && it.access.any(permissions::contains) })
}.map { it.id }

internal fun roleScreenGrants(original: List<String>, selected: Collection<String>, changed: Collection<String> = emptyList(),
    originalApiScreens: Collection<String> = emptyList()): List<String> {
    val managed = STORE_SCREENS.flatMap { it.grants }.toSet()
    val previous = selectedStoreScreens(original, originalApiScreens)
    if (selected.toSet() == previous.toSet() && changed.isEmpty()) return original.distinct()
    return ((original - managed) + STORE_SCREENS.filter { it.id in selected }.flatMap { screen ->
        if (screen.id in previous && screen.id !in changed) screen.grants.filter(original::contains) else screen.grants
    }).distinct()
}

private val inventoryGrants = STORE_SCREENS.first { it.id == "inventory_catalog" }.grants
private val expenseGrants = listOf("gastos.ver", "gastos.registrar", "inventario.ingresar_compra", "caja.registrar_gasto")
internal val STORE_API_SCREEN_GRANTS = mapOf(
    "inventario_catalogo" to inventoryGrants, "catalogo_precios" to inventoryGrants,
    "gastos" to expenseGrants, "compras" to expenseGrants,
    "pos" to listOf("pos.vender"), "productos" to listOf("productos.ver"),
    "inventario" to inventoryGrants,
    "caja" to listOf("caja.ver_historial"), "personal" to listOf("personal.ver"),
    "usuarios" to listOf("tienda.gestionar_usuarios"), "roles" to listOf("tienda.gestionar_roles"),
    "precios" to listOf("tienda.gestionar_precios"), "dashboard" to listOf("dashboard.operativo_tienda"),
    "finanzas_tienda" to listOf("dashboard.finanzas_tienda"), "pedidos_web" to listOf("pos.ver_pedidos_web"),
)

internal fun roleApiScreens(selected: Collection<String>, permissions: Collection<String> = STORE_SCREENS.filter { it.id in selected }.flatMap { it.grants }) =
    STORE_SCREENS.filter { it.id in selected }.flatMap { it.apiScreens }.distinct().filter { id ->
        STORE_API_SCREEN_GRANTS[id].orEmpty().all(permissions::contains)
    }

internal fun effectiveRolePermissions(role: com.google.gson.JsonObject): List<String> =
    (role.stringRows("permission_keys") + role.stringRows("screens").flatMap { STORE_API_SCREEN_GRANTS[it].orEmpty() }).distinct()

internal fun initialGlobalScreens(kind: String, initial: com.google.gson.JsonObject): List<String> = when {
    kind == "global_role" -> initial.stringRows("screens")
    initial.has("global_screens") -> initial.stringRows("global_screens")
    else -> GLOBAL_SCREEN_TITLES.keys.toList()
}

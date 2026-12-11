package com.example.sistema_tienda.erp

data class WorkspaceTab(val id: String, val title: String, val modules: List<String> = emptyList())

fun requiresStoreSelection(session: Session) = false

fun workspaceScreens(session: Session): List<WorkspaceTab> {
    val p = session.checker
    if (p.isGlobal()) return buildList {
        if (p.hasGlobalScreen("sucursales")) add(WorkspaceTab("stores", "Sucursales"))
        if (p.hasGlobalScreen("usuarios")) add(WorkspaceTab("users", "Usuarios"))
        if (p.hasGlobalScreen("finanzas_globales")) add(WorkspaceTab("finance", "Finanzas Globales"))
        if (p.hasGlobalScreen("auditoria")) add(WorkspaceTab("audit", "Auditoría"))
        add(WorkspaceTab("profile", "Perfil"))
    }
    if (session.store == null) return listOf(WorkspaceTab("profile", "Perfil"))
    return STORE_SCREENS.filter { screen ->
        screen.id == "profile" || (screen.id == "barcodes" && p.can("productos.ver")) || screen.access.any(p::can) ||
            (screen.id == "inventory_catalog" && p.can("productos.ver") && STORE_SCREENS.none { it.id != "inventory_catalog" && it.access.any(p::can) })
    }.map { WorkspaceTab(it.id, it.title, listOf(it.id)) }
}

fun workspaceTabs(session: Session): List<WorkspaceTab> {
    val screens = workspaceScreens(session)
    if (session.checker.isGlobal() || screens.size <= 4) return screens
    return screens.take(3) + WorkspaceTab("more", "Más", screens.drop(3).filter { it.id != "profile" }.map { it.id }) + screens.last()
}

fun workspaceTitle(session: Session): String = when {
    session.checker.isGlobal() -> "Administrador General"
    else -> session.store?.name?.takeIf { it.isNotBlank() } ?: "Sin sucursal"
}

package com.example.sistema_tienda.erp

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.google.gson.JsonObject

/** Ordinary, non-scrolling content; the screen owns the only vertical list. */
@Composable
internal fun MoreDetails(details: List<Pair<String, String>>) {
    if (details.isEmpty()) return
    var expanded by remember(details) { mutableStateOf(false) }
    TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "Ver menos" else "Ver más") }
    if (expanded) details.forEach { (label, value) -> Text("$label: $value", style = MaterialTheme.typography.bodySmall) }
}

@Composable
internal fun UserCardContent(user: JsonObject, storeId: String = "", storeName: String = "") {
    val summary = userSummary(user, storeId, storeName)
    Text(summary.name, style = MaterialTheme.typography.titleMedium)
    Text(summary.username, style = MaterialTheme.typography.bodySmall)
    Text(summary.role)
    Text(summary.store)
    StateLabel(summary.status)
    Text(summary.google, style = MaterialTheme.typography.bodySmall)
    MoreDetails(secondaryUserDetails(user))
}

@Composable
internal fun RoleCardContent(row: JsonObject, users: Long?) {
    val summary = roleSummary(row, users)
    var expanded by remember(row) { mutableStateOf(false) }
    Text(summary.name, style = MaterialTheme.typography.titleMedium)
    Text(summary.counters, style = MaterialTheme.typography.bodySmall)
    TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "Ver menos" else "Ver más") }
    if (expanded) {
        if (summary.screens.isEmpty()) Text("Sin pantallas asignadas")
        summary.screens.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
}

@Composable
internal fun StoreCardContent(store: JsonObject, counters: String?) {
    Text(store.adminText("name").ifBlank { "Sucursal sin nombre" }, style = MaterialTheme.typography.titleMedium)
    store.adminText("code").takeIf { it.isNotBlank() }?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    StateLabel(if (store.adminFlag("is_active", true)) "Activa" else "Inactiva")
    Text(counters ?: "Cargando contadores…", style = MaterialTheme.typography.bodySmall)
}

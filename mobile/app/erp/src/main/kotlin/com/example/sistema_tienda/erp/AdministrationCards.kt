package com.example.sistema_tienda.erp

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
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
    Text(summary.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
    Text(summary.username, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
    Text(if (user.adminText("system_role") == "SUPER_ADMIN") summary.role else "${summary.role} · ${summary.store}", style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
    StateLabel(summary.status)
}

@Composable
internal fun RoleCardContent(row: JsonObject, users: Long?) {
    val summary = roleSummary(row, users)
    var expanded by remember(row) { mutableStateOf(false) }
    Text(summary.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
    if (counters == null) LoadingRows(compact = true) else Text(counters, style = MaterialTheme.typography.bodySmall)
}

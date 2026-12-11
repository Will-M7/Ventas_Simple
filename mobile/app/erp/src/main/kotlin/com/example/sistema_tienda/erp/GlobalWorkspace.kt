package com.example.sistema_tienda.erp

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException

@Composable
internal fun WorkspaceIcon(id: String) {
    val icon = when (id) {
        "more" -> Icons.Rounded.GridView
        "pos" -> Icons.Rounded.PointOfSale
        "sales" -> Icons.Rounded.ReceiptLong
        "web" -> Icons.Rounded.ShoppingBag
        "cash" -> Icons.Rounded.AccountBalanceWallet
        "catalog", "products", "inventory", "inventory_catalog" -> Icons.Rounded.Inventory2
        "expenses", "purchases" -> Icons.Rounded.ShoppingCartCheckout
        "kardex" -> Icons.Rounded.SwapVert
        "finance", "dashboard", "journal", "closing" -> Icons.Rounded.BarChart
        "staff" -> Icons.Rounded.Badge
        "barcodes" -> Icons.Rounded.QrCode2
        "profile" -> Icons.Rounded.Person
        "users" -> Icons.Rounded.Group
        "stores" -> Icons.Rounded.Store
        "audit" -> Icons.Rounded.FactCheck
        else -> Icons.Rounded.Settings
    }
    Icon(icon, contentDescription = null, modifier = Modifier.size(24.dp))
}

@Composable
internal fun ProfileScreen(api: ErpClient, session: Session, platform: PlatformUi, password: () -> Unit) {
    var error by remember { mutableStateOf("") }
    LaunchedEffect(session.login.user.id) {
        try { api.refreshMe() }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = administrationError(e, "No se pudo actualizar el perfil. Inténtalo nuevamente.") }
    }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        Text("Mi perfil", style = MaterialTheme.typography.headlineMedium)
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(22.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(session.login.user.full_name, style = MaterialTheme.typography.titleLarge)
                Text("@${session.login.user.username}")
                Text(
                    when (session.login.user.system_role) {
                        "SUPER_ADMIN" -> if (session.login.user.is_root_admin) "Administrador Principal" else "Administrador General"
                        "ECONOMISTA" -> "Administrador General · Finanzas"
                        else -> session.store?.role_name ?: "Colaborador"
                    },
                    color = MaterialTheme.colorScheme.primary,
                )
                HorizontalDivider()
                Text("Servidor conectado", style = MaterialTheme.typography.labelLarge)
                Text(session.origin, style = MaterialTheme.typography.bodyMedium)
            }
        }
        GoogleProfile(api, session, platform)
        if (session.login.user.system_role == "SUPER_ADMIN") platform.biometrics?.let { BiometricPreference(api, it) }
        OutlinedButton(onClick = password, modifier = Modifier.fillMaxWidth()) {
            Text("Cambiar mi contraseña")
        }
        Button(
            onClick = {
                try {
                    api.logout()
                } catch (e: Exception) {
                    error = e.message.orEmpty()
                }
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Cerrar sesión")
        }
        if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
    }
}

/** A store is an explicit detail context, never a gate before entering a global workspace. */
@Composable
internal fun ClosingScreen(api: ErpClient, platform: PlatformUi) {
    var section by remember { mutableStateOf("periods") }
    var store by remember { mutableStateOf("") }
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            FilterChip(
                section == "periods",
                { section = "periods" },
                label = { Text("Cierres mensuales") },
            )
            FilterChip(
                section == "cashHistory",
                { section = "cashHistory" },
                label = { Text("Arqueos de caja") },
            )
        }
        if (section == "periods")
            ResourceScreen(
                api,
                Page(
                    "periods",
                    "Cierres",
                    "accounting/periods",
                    filters = listOf(uuid("store_id", "Sucursal", true)),
                ),
                platform,
            )
        else {
            StoreChoice(api, store) { store = it }
            if (store.isBlank()) Text("Elige una sucursal para auditar sus cajas y diferencias.")
            else
                key(store) {
                    ResourceScreen(
                        api,
                        Page("cashHistory", "Arqueos", "stores/$store/cash-sessions", dates = true),
                        platform,
                    )
                }
        }
    }
}

@Composable
private fun StoreChoice(api: ErpClient, selected: String, changed: (String) -> Unit) {
    var stores by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var expanded by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        try {
            stores =
                api.request("stores").asJsonObject.getAsJsonArray("items").map { it.asJsonObject }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message.orEmpty()
        }
    }
    Box {
        OutlinedButton(onClick = { expanded = true }) {
            Text(
                stores.firstOrNull { it.string("id") == selected }?.string("name")
                    ?: "Elegir sucursal"
            )
        }
        DropdownMenu(expanded, { expanded = false }) {
            stores.forEach { store ->
                DropdownMenuItem(
                    text = { Text(store.string("name")) },
                    onClick = {
                        changed(store.string("id"))
                        expanded = false
                    },
                )
            }
        }
    }
    if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
}

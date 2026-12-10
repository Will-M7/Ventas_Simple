package com.example.sistema_tienda.erp

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException

@Composable
internal fun WorkspaceIcon(id: String) {
    val color = LocalContentColor.current
    Canvas(Modifier.size(24.dp)) {
        val u = size.width / 24f
        fun line(x: Float, y: Float, x2: Float, y2: Float) =
            drawLine(color, Offset(x * u, y * u), Offset(x2 * u, y2 * u), 1.7f * u, StrokeCap.Round)
        fun rect(x: Float, y: Float, w: Float, h: Float) =
            drawRoundRect(
                color,
                Offset(x * u, y * u),
                Size(w * u, h * u),
                CornerRadius(2 * u),
                style = Stroke(1.7f * u),
            )
        when (id) {
            "profile",
            "users" -> {
                drawCircle(color, 3.5f * u, Offset(12 * u, 7 * u), style = Stroke(1.7f * u))
                drawArc(
                    color,
                    180f,
                    180f,
                    false,
                    Offset(5 * u, 13 * u),
                    Size(14 * u, 12 * u),
                    style = Stroke(1.7f * u),
                )
                if (id == "users") {
                    line(20f, 5f, 20f, 11f)
                    line(17f, 8f, 23f, 8f)
                }
            }
            "stores",
            "catalog",
            "inventory" -> {
                rect(3f, 4f, 18f, 17f)
                line(3f, 10f, 21f, 10f)
                if (id == "stores") {
                    line(9f, 10f, 9f, 21f)
                    line(15f, 10f, 15f, 21f)
                } else {
                    line(7f, 14f, 17f, 14f)
                    line(7f, 17f, 14f, 17f)
                }
            }
            "finance" -> {
                line(3f, 21f, 21f, 21f)
                rect(5f, 12f, 3f, 9f)
                rect(11f, 8f, 3f, 13f)
                rect(17f, 3f, 3f, 18f)
            }
            "journal",
            "closing" -> {
                rect(4f, 3f, 16f, 18f)
                if (id == "journal") {
                    line(8f, 8f, 16f, 8f)
                    line(8f, 12f, 16f, 12f)
                    line(8f, 16f, 13f, 16f)
                } else {
                    line(7f, 12f, 11f, 16f)
                    line(11f, 16f, 17f, 8f)
                }
            }
            "pos",
            "web" -> {
                rect(4f, 7f, 16f, 14f)
                drawArc(
                    color,
                    180f,
                    180f,
                    false,
                    Offset(8 * u, 2 * u),
                    Size(8 * u, 10 * u),
                    style = Stroke(1.7f * u),
                )
                if (id == "web") line(9f, 13f, 15f, 13f)
            }
            "cash" -> {
                rect(3f, 5f, 18f, 15f)
                rect(13f, 10f, 8f, 6f)
                drawCircle(color, u, Offset(16 * u, 13 * u))
            }
            else ->
                for (x in listOf(5f, 12f, 19f)) drawCircle(color, 1.7f * u, Offset(x * u, 12 * u))
        }
    }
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
        if (session.login.user.system_role != "NONE") platform.biometrics?.let { BiometricPreference(api, it) }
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

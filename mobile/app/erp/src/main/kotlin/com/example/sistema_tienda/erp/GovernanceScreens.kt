package com.example.sistema_tienda.erp

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
internal fun UnassignedScreen(api: ErpClient, platform: PlatformUi? = null) {
    var profile by remember { mutableStateOf(false) }
    var password by remember { mutableStateOf(false) }
    val session = api.session.value
    if (profile && platform != null && session != null) {
        Column(Modifier.fillMaxSize().padding(20.dp)) {
            TextButton(onClick = { profile = false }) { Text("Volver") }
            ProfileScreen(api, session, platform) { password = true }
        }
        if (password) PasswordDialog(api) { password = false }
        return
    }
    Box(Modifier.fillMaxSize().padding(28.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(18.dp)) {
            Text("Usuario no asignado", style = MaterialTheme.typography.headlineMedium)
            Text("Tu cuenta aún no tiene una sucursal asignada. Solicita al administrador que te asigne a una tienda.")
            if (platform != null) OutlinedButton(onClick = { profile = true }) { Text("Mi perfil") }
            OutlinedButton(onClick = { api.logout() }) { Text("Cerrar sesión") }
        }
    }
}

@Composable
internal fun ElevationIndicator(api: ErpClient) {
    var remaining by remember { mutableLongStateOf(api.elevation.remainingSeconds()) }
    LaunchedEffect(Unit) { while (true) { remaining = api.elevation.remainingSeconds(); delay(1000) } }
    Text(if (remaining > 0) "Cambios habilitados · ${remaining / 60}:${(remaining % 60).toString().padStart(2,'0')}" else "Los cambios requieren confirmación", style = MaterialTheme.typography.labelSmall)
}

@Composable
internal fun ElevationDialog(api: ErpClient, platform: PlatformUi) {
    val requested by api.elevation.challenge.collectAsState()
    if (!requested) return
    var password by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) {
        if (platform.biometrics?.enabled() == true) {
            busy = true
            try {
                api.verifyElevation(platform.biometrics.unlock())
                api.elevation.finish(true)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = "No se pudo confirmar con huella. Escribe tu contraseña" }
            finally { busy = false }
        }
    }
    StoreDialog(
        onDismissRequest = { if (!busy) api.elevation.finish(false) },
        title = { Text("Confirma tu identidad") },
        text = { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Tu contraseña habilita los cambios durante cinco minutos.")
            OutlinedTextField(password, { password = it }, label = { Text("Contraseña") }, visualTransformation = PasswordVisualTransformation(), enabled = !busy, singleLine = true)
            if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
        } },
        confirmButton = { StoreButton(enabled = !busy && password.isNotBlank(), onClick = {
            scope.launch {
                busy = true
                try { api.verifyElevation(password); password = ""; api.elevation.finish(true) }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { error = e.message.orEmpty() }
                finally { busy = false }
            }
        }) { Text(if (busy) "Confirmando…" else "Confirmar") } },
        dismissButton = { TextButton(enabled = !busy, onClick = { api.elevation.finish(false) }) { Text("Cancelar") } },
    )
}

@Composable
internal fun BiometricPreference(api: ErpClient, vault: BiometricCredentials) {
    var enabled by remember { mutableStateOf(vault.enabled()) }
    var enroll by remember { mutableStateOf(false) }
    var password by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Confirmar acciones críticas con huella digital", Modifier.weight(1f))
        Switch(enabled, { if (it) enroll = true else { vault.clear(); enabled = false } }, enabled = vault.available())
    }
    Text("La confirmación habilita las acciones durante cinco minutos.", style = MaterialTheme.typography.bodySmall)
    if (!vault.available()) Text("Configura una huella digital en los ajustes del dispositivo")
    if (enroll) StoreDialog(
        onDismissRequest = { if (!busy) enroll = false },
        title = { Text("Activar confirmación con huella") },
        text = { Column { Text("Confirma tu contraseña y registra la protección con tu huella.")
            OutlinedTextField(password, { password = it }, label = { Text("Contraseña") }, visualTransformation = PasswordVisualTransformation(), enabled = !busy)
            Text(error, color = MaterialTheme.colorScheme.error)
        } },
        confirmButton = { StoreButton(enabled = !busy && password.isNotBlank(), onClick = { scope.launch {
            busy = true
            try { api.verifyElevation(password); vault.save(password); password = ""; enabled = true; enroll = false }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = e.message.orEmpty() }
            finally { busy = false }
        } }) { Text("Activar") } },
        dismissButton = { TextButton(enabled = !busy, onClick = { password = ""; enroll = false }) { Text("Cancelar") } },
    )
}

@Composable
internal fun AuditScreen(api: ErpClient, platform: PlatformUi) {
    ResourceScreen(api, Page("audit", "Auditoría", "admin/audit-feed", dates = true,
        filters = listOf(uuid("store_id", "Sucursal", true), choice("event_type", "Movimiento", listOf("VENTA", "COMPRA", "AJUSTE_INVENTARIO", "APERTURA_CAJA", "CIERRE_CAJA", "ADMINISTRACION", "GASTO_CAJA", "GASTO", "PAGO_PERSONAL", "PEDIDO_WEB", "ANULACION_VENTA"), true))), platform)
}

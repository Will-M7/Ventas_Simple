package com.example.sistema_tienda.erp

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun QuickUnlockScreen(api: ErpClient, session: Session, platform: PlatformUi) {
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    val vault = platform.biometrics
    val biometric = remember(vault) { runCatching { vault?.enabled() == true }.getOrDefault(false) }
    var usePassword by remember { mutableStateOf(!biometric) }
    val scope = rememberCoroutineScope()
    suspend fun unlock(withFingerprint: Boolean) {
        if (busy) return
        busy = true; message = ""
        try {
            api.unlockSavedSession(if (withFingerprint) requireNotNull(vault).unlock() else password)
            password = ""
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            usePassword = true
            message = if (e is ApiError && e.code == "invalid_password") "Contraseña incorrecta. Inténtalo nuevamente."
                else if (withFingerprint) "Usa tu contraseña para ingresar."
                else administrationError(e, "No se pudo desbloquear. Revisa tu conexión e inténtalo de nuevo.")
        } finally { busy = false }
    }
    LaunchedEffect(Unit) { if (biometric) unlock(true) }
    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Column(Modifier.widthIn(max = 440.dp).verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(18.dp)) {
            Text("Sistematienda", style = MaterialTheme.typography.titleMedium)
            Text("Hola, ${session.login.user.full_name}", style = MaterialTheme.typography.headlineMedium)
            Text("Desbloqueo rápido", style = MaterialTheme.typography.titleLarge)
            if (biometric) {
                Button(enabled = !busy, onClick = { scope.launch { unlock(true) } }, modifier = Modifier.fillMaxWidth()) { Text("Ingresar con huella") }
                TextButton(enabled = !busy, onClick = { usePassword = true }) { Text("Usar contraseña") }
            }
            if (usePassword) {
                OutlinedTextField(password, { password = it }, enabled = !busy, label = { Text("Contraseña") },
                    singleLine = true, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                Button(enabled = !busy && password.isNotBlank(), onClick = { scope.launch { unlock(false) } }, modifier = Modifier.fillMaxWidth()) {
                    Text(if (busy) "Verificando…" else "Ingresar")
                }
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (message.isNotBlank()) InlineMessage(message, true)
            TextButton(enabled = !busy, onClick = { api.logout() }) { Text("Cerrar sesión / Cambiar cuenta") }
        }
    }
}

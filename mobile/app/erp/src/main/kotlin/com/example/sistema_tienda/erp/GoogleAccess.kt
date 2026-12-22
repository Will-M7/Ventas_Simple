package com.example.sistema_tienda.erp

import androidx.compose.foundation.BorderStroke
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

fun interface GoogleSignIn {
    suspend fun idToken(serverClientId: String): String
}

internal const val MISSING_GOOGLE_CLIENT =
    "Falta configurar GOOGLE_CLIENT_ID en el servidor. El Administrador General también puede guardar el ID de cliente web en Perfil → Ajustes del sistema · Google."
internal const val GOOGLE_DISABLED = "El administrador desactivó Google. Puede reactivarlo en Perfil → Ajustes del sistema · Google."

internal fun googleConfigurationNotice(settings: com.google.gson.JsonObject): String? = when {
    settings.adminFlag("googleEnabled", settings.adminFlag("enabled")) && settings.string("client_id").isNotBlank() -> null
    settings.string("reason") == "disabled_by_admin" -> GOOGLE_DISABLED
    else -> MISSING_GOOGLE_CLIENT
}

@Composable
internal fun GoogleConfigurationNotice(api: ErpClient, refresh: Int = 0) {
    var notice by remember(api.host, refresh) { mutableStateOf<String?>(null) }
    LaunchedEffect(api.host, refresh) {
        try {
            notice = googleConfigurationNotice(api.request("auth/google/config").asJsonObject)
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { notice = "No se pudo consultar la configuración de Google del servidor." }
    }
    notice?.let { InlineMessage(it) }
}

internal fun googleAccessError(error: Exception): String = when {
    error is ApiError && error.code == "google_not_configured" -> MISSING_GOOGLE_CLIENT
    error is ApiError && error.code == "google_token_expired" -> "El acceso de Google venció. Selecciona tu cuenta nuevamente."
    error is ApiError && error.status == 409 -> "Esta cuenta de Google ya está vinculada a otro usuario."
    error is ApiError && error.status == 401 -> "No se pudo verificar una cuenta activa vinculada. Ingresa con tu usuario y contraseña o solicita ayuda al administrador."
    error is java.io.IOException -> "No se pudo conectar. Revisa tu conexión e inténtalo de nuevo."
    error is GoogleAccessException -> error.message.orEmpty()
    else -> "No se pudo continuar con Google. Inténtalo nuevamente."
}

class GoogleAccessException(message: String) : Exception(message)

internal suspend fun PlatformUi.googleToken(api: ErpClient): String {
    val settings = api.request("auth/google/config").asJsonObject
    val clientId = settings.string("client_id")
    googleConfigurationNotice(settings)?.let { throw GoogleAccessException(it) }
    return googleSignIn?.idToken(clientId)
        ?: throw GoogleAccessException("Google no está disponible en este equipo.")
}

@Composable
internal fun GoogleSettings(api: ErpClient, onSaved: () -> Unit) {
    var editing by remember { mutableStateOf(false) }
    var enabled by remember { mutableStateOf(true) }
    var client by remember { mutableStateOf("") }
    var androidClient by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    OutlinedButton(onClick = { editing = true }, modifier = Modifier.fillMaxWidth()) {
        Text("Ajustes del sistema · Google")
    }
    if (!editing) return
    LaunchedEffect(Unit) {
        busy = true
        error = ""
        try {
            val settings = api.request("settings/google").asJsonObject
            client = settings.string("client_id")
            androidClient = settings.string("android_client_id")
            enabled = settings.adminFlag("enabled") || client.isBlank()
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = administrationError(e, "No se pudieron consultar los ajustes.") }
        finally { busy = false }
    }
    StoreDialog(onDismissRequest = { if (!busy) editing = false }, title = { Text("Acceso con Google") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(enabled, { enabled = it }, enabled = !busy)
                Text("Habilitar Google", Modifier.padding(start = 8.dp))
            }
            OutlinedTextField(client, { client = it.trim() }, label = { Text("ID de cliente web de Google") }, enabled = !busy)
            OutlinedTextField(androidClient, { androidClient = it.trim() }, label = { Text("ID de cliente Android (opcional)") }, enabled = !busy)
            if (error.isNotBlank()) InlineMessage(error, true)
        }
    }, confirmButton = {
        StoreButton(enabled = !busy && client.isNotBlank(), onClick = { scope.launch {
            busy = true
            try {
                api.request("settings/google", "PUT", api.gson.toJsonTree(mapOf("enabled" to enabled,
                    "client_id" to client, "android_client_id" to androidClient.ifBlank { null })))
                editing = false
                onSaved()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = administrationError(e, "No se pudieron guardar los ajustes.") }
            finally { busy = false }
        } }) { Text("Guardar") }
    }, dismissButton = { TextButton(enabled = !busy, onClick = { editing = false }) { Text("Cancelar") } })
}

@Composable
internal fun LoginScreen(api: ErpClient, platform: PlatformUi) {
    var host by remember { mutableStateOf(api.host) }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var recovery by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    val notice by api.authNotice.collectAsState()
    val scope = rememberCoroutineScope()
    Box(Modifier.fillMaxSize().enter(screen = true), contentAlignment = Alignment.Center) {
        Box(Modifier.widthIn(max = 540.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp)) {
            OutlinedCard(
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface),
            ) {
                Column(Modifier.padding(22.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    BrandHeading("Mayis")
                    Text("Ingresa a tu cuenta", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    OutlinedTextField(host, { host = it }, label = { Text("Dirección del servidor") }, enabled = !busy, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(username, { username = it }, label = { Text("Usuario") }, enabled = !busy, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(password, { password = it }, label = { Text("Contraseña") }, supportingText = { Text("Mínimo 8 caracteres") }, visualTransformation = PasswordVisualTransformation(), enabled = !busy, singleLine = true, modifier = Modifier.fillMaxWidth())
                    StoreButton(busy = busy, enabled = !busy && username.isNotBlank() && validPassword(password), modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), onClick = {
                        scope.launch {
                            busy = true; message = ""
                            try { api.saveHost(host); api.login(username.trim(), password); password = "" }
                            catch (e: CancellationException) { throw e }
                            catch (e: Exception) { message = if (e is ApiError && e.status == 401) "Usuario o contraseña incorrectos." else administrationError(e, "No se pudo ingresar. Revisa tus datos y la conexión.") }
                            finally { busy = false }
                        }
                    }) { Text(if (busy) "Conectando…" else "Ingresar") }
                    OutlinedButton(enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), onClick = {
                        scope.launch {
                            busy = true; message = ""
                            try { api.saveHost(host); api.googleLogin(platform.googleToken(api)) }
                            catch (e: CancellationException) { throw e }
                            catch (e: Exception) { message = googleAccessError(e) }
                            finally { busy = false }
                        }
                    }) { Text("Continuar con Google") }
                    TextButton(enabled = !busy, onClick = { recovery = true }) { Text("¿Olvidaste tu contraseña? Recuperar con Google") }
                    TextButton(enabled = !busy, onClick = { scope.launch {
                        busy = true
                        try { api.testConnection(host); message = "Servidor disponible" }
                        catch (e: CancellationException) { throw e }
                        catch (e: Exception) { message = administrationError(e, "No se pudo conectar al servidor. Revisa la dirección.") }
                        finally { busy = false }
                    } }) { Text("Probar conexión") }
                    if (notice.isNotBlank()) InlineMessage(notice)
                    if (message.isNotBlank()) InlineMessage(message)
                }
            }
        }
    }
    if (recovery) GoogleRecoveryDialog(api, platform, host, { recovery = false }) { message = it }
}

@Composable
private fun GoogleRecoveryDialog(api: ErpClient, platform: PlatformUi, host: String, close: () -> Unit, result: (String) -> Unit) {
    var next by remember { mutableStateOf("") }
    var repeated by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    StoreDialog(onDismissRequest = { if (!busy) close() }, title = { Text("Recuperar contraseña") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Usa la cuenta de Google que vinculaste a tu usuario.")
            OutlinedTextField(next, { next = it }, label = { Text("Nueva contraseña · mínimo 8 caracteres") }, visualTransformation = PasswordVisualTransformation(), enabled = !busy, singleLine = true)
            OutlinedTextField(repeated, { repeated = it }, label = { Text("Repetir contraseña") }, visualTransformation = PasswordVisualTransformation(), enabled = !busy, singleLine = true)
            if (error.isNotBlank()) InlineMessage(error, true)
        }
    }, confirmButton = {
        StoreButton(enabled = !busy && validPassword(next) && next == repeated, onClick = { scope.launch {
            busy = true
            try { api.saveHost(host); api.recoverGooglePassword(platform.googleToken(api), next); next = ""; repeated = ""; result("Contraseña actualizada. Ya puedes ingresar con tu usuario y nueva contraseña."); close() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = googleAccessError(e) }
            finally { busy = false }
        } }) { Text(if (busy) "Verificando…" else "Recuperar con Google") }
    }, dismissButton = { TextButton(enabled = !busy, onClick = close) { Text("Cancelar") } })
}

@Composable
internal fun GoogleProfile(api: ErpClient, session: Session, platform: PlatformUi) {
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var confirmUnlink by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    Panel {
        Text("Cuenta de Google", style = MaterialTheme.typography.titleMedium)
        Text(if (session.login.user.has_google_linked) session.login.user.google_email ?: "Vinculada" else "No vinculada")
        Text("Después de cambiar la vinculación, vuelve a ingresar para mantener tu cuenta protegida.", style = MaterialTheme.typography.bodySmall)
        if (session.login.user.has_google_linked) OutlinedButton(enabled = !busy, onClick = { confirmUnlink = true }) { Text("Desvincular Google") }
        else OutlinedButton(enabled = !busy, onClick = { scope.launch {
            busy = true; error = ""
            try { api.linkGoogle(platform.googleToken(api)) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = googleAccessError(e) }
            finally { busy = false }
        } }) { Text(if (busy) "Vinculando…" else "Vincular cuenta de Google") }
        if (error.isNotBlank()) InlineMessage(error, true)
    }
    if (confirmUnlink) StoreDialog(onDismissRequest = { if (!busy) confirmUnlink = false }, title = { Text("Desvincular Google") }, text = { Text("Dejarás de ingresar y recuperar tu contraseña con esta cuenta de Google. Podrás continuar con tu usuario y contraseña.") }, confirmButton = {
        StoreButton(enabled = !busy, onClick = { scope.launch {
            busy = true
            try { api.unlinkGoogle() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = googleAccessError(e) }
            finally { busy = false; confirmUnlink = false }
        } }) { Text("Desvincular") }
    }, dismissButton = { TextButton(enabled = !busy, onClick = { confirmUnlink = false }) { Text("Cancelar") } })
}

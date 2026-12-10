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

fun interface GoogleSignIn { suspend fun idToken(): String }

internal fun googleAccessError(error: Exception): String = when {
    error is ApiError && error.code == "google_not_configured" -> "El servidor aún no tiene habilitado el acceso con Google. Solicita su activación al administrador."
    error is ApiError && error.code == "google_token_expired" -> "El acceso de Google venció. Selecciona tu cuenta nuevamente."
    error is ApiError && error.status == 409 -> "Esta cuenta de Google ya está vinculada a otro usuario."
    error is ApiError && error.status == 401 -> "No se pudo verificar una cuenta activa vinculada. Ingresa con tu usuario y contraseña o solicita ayuda al administrador."
    error is java.io.IOException -> "No se pudo conectar. Revisa tu conexión e inténtalo de nuevo."
    error is GoogleAccessException -> error.message.orEmpty()
    else -> "No se pudo continuar con Google. Inténtalo nuevamente."
}

class GoogleAccessException(message: String) : Exception(message)

internal suspend fun PlatformUi.googleToken(): String = googleSignIn?.idToken()
    ?: throw GoogleAccessException("El acceso con Google aún no está habilitado en esta aplicación. Solicita su activación al administrador.")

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
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 520.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text("Sistematienda", style = MaterialTheme.typography.headlineLarge)
            Text("Ingresa a tu cuenta", style = MaterialTheme.typography.titleMedium)
            OutlinedTextField(host, { host = it }, label = { Text("Dirección del servidor") }, enabled = !busy, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(username, { username = it }, label = { Text("Usuario") }, enabled = !busy, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(password, { password = it }, label = { Text("Contraseña") }, supportingText = { Text("Mínimo 8 caracteres") }, visualTransformation = PasswordVisualTransformation(), enabled = !busy, singleLine = true, modifier = Modifier.fillMaxWidth())
            Button(enabled = !busy && username.isNotBlank() && validPassword(password), modifier = Modifier.fillMaxWidth(), onClick = {
                scope.launch {
                    busy = true; message = ""
                    try { api.saveHost(host); api.login(username.trim(), password); password = "" }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) { message = if (e is ApiError && e.status == 401) "Usuario o contraseña incorrectos." else administrationError(e, "No se pudo ingresar. Revisa tus datos y la conexión.") }
                    finally { busy = false }
                }
            }) { Text(if (busy) "Conectando…" else "Ingresar") }
            OutlinedButton(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = {
                scope.launch {
                    busy = true; message = ""
                    try { api.saveHost(host); api.googleLogin(platform.googleToken()) }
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
    if (recovery) GoogleRecoveryDialog(api, platform, host, { recovery = false }) { message = it }
}

@Composable
private fun GoogleRecoveryDialog(api: ErpClient, platform: PlatformUi, host: String, close: () -> Unit, result: (String) -> Unit) {
    var next by remember { mutableStateOf("") }
    var repeated by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    AlertDialog(onDismissRequest = { if (!busy) close() }, title = { Text("Recuperar contraseña") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Usa la cuenta de Google que vinculaste a tu usuario.")
            OutlinedTextField(next, { next = it }, label = { Text("Nueva contraseña · mínimo 8 caracteres") }, visualTransformation = PasswordVisualTransformation(), enabled = !busy, singleLine = true)
            OutlinedTextField(repeated, { repeated = it }, label = { Text("Repetir contraseña") }, visualTransformation = PasswordVisualTransformation(), enabled = !busy, singleLine = true)
            if (error.isNotBlank()) InlineMessage(error, true)
        }
    }, confirmButton = {
        Button(enabled = !busy && validPassword(next) && next == repeated, onClick = { scope.launch {
            busy = true
            try { api.saveHost(host); api.recoverGooglePassword(platform.googleToken(), next); next = ""; repeated = ""; result("Contraseña actualizada. Ya puedes ingresar con tu usuario y nueva contraseña."); close() }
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
            try { api.linkGoogle(platform.googleToken()) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = googleAccessError(e) }
            finally { busy = false }
        } }) { Text(if (busy) "Vinculando…" else "Vincular cuenta de Google") }
        if (error.isNotBlank()) InlineMessage(error, true)
    }
    if (confirmUnlink) AlertDialog(onDismissRequest = { if (!busy) confirmUnlink = false }, title = { Text("Desvincular Google") }, text = { Text("Dejarás de ingresar y recuperar tu contraseña con esta cuenta de Google. Podrás continuar con tu usuario y contraseña.") }, confirmButton = {
        Button(enabled = !busy, onClick = { scope.launch {
            busy = true
            try { api.unlinkGoogle() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = googleAccessError(e) }
            finally { busy = false; confirmUnlink = false }
        } }) { Text("Desvincular") }
    }, dismissButton = { TextButton(enabled = !busy, onClick = { confirmUnlink = false }) { Text("Cancelar") } })
}

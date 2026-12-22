package com.example.sistema_tienda

import com.example.sistema_tienda.erp.GoogleAccessException
import com.example.sistema_tienda.erp.GoogleSignIn
import com.google.gson.Gson
import com.google.gson.JsonParser
import com.sun.net.httpserver.HttpServer
import java.awt.Desktop
import java.net.InetSocketAddress
import java.net.URI
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** The system browser uses the same web client as Android and the server; no client secret is shipped. */
class DesktopGoogleSignIn(
    private val clientId: String = System.getProperty("google.clientId") ?: System.getenv("GOOGLE_CLIENT_ID").orEmpty(),
    private val port: Int = 8765,
    private val browse: (URI) -> Unit = { uri ->
        if (!Desktop.isDesktopSupported() || !Desktop.getDesktop().isSupported(Desktop.Action.BROWSE))
            throw GoogleAccessException("No se pudo abrir el navegador. Configura un navegador predeterminado e inténtalo nuevamente.")
        Desktop.getDesktop().browse(uri)
    },
) : GoogleSignIn {
    suspend fun idToken() = idToken(clientId)

    override suspend fun idToken(serverClientId: String): String = withContext(Dispatchers.IO) {
        val clientId = serverClientId.ifBlank { this@DesktopGoogleSignIn.clientId }
        if (clientId.isBlank()) throw GoogleAccessException("El acceso con Google aún no está habilitado en esta aplicación. Solicita su activación al administrador.")
        if (!clientId.matches(Regex("[A-Za-z0-9._-]+"))) throw GoogleAccessException("La configuración del acceso con Google no es válida. Solicita su revisión al administrador.")
        require(port in 1..65535)
        val state = UUID.randomUUID().toString()
        val nonce = UUID.randomUUID().toString()
        val path = "/acceso/$state"
        val origin = "http://localhost:$port"
        val answer = CompletableDeferred<String>()
        val server = try { HttpServer.create(InetSocketAddress("127.0.0.1", port), 0) }
        catch (_: java.io.IOException) { throw GoogleAccessException("No se pudo preparar el acceso de Google. Cierra otra ventana de acceso e inténtalo nuevamente.") }
        server.createContext("/") { exchange ->
            exchange.use { request ->
                fun reply(status: Int, text: String, html: Boolean = false) {
                    request.responseHeaders.set("Content-Type", if (html) "text/html; charset=utf-8" else "text/plain; charset=utf-8")
                    request.responseHeaders.set("Cache-Control", "no-store")
                    request.responseHeaders.set("X-Content-Type-Options", "nosniff")
                    request.responseHeaders.set("Cross-Origin-Opener-Policy", "same-origin-allow-popups")
                    request.responseHeaders.set("Referrer-Policy", "no-referrer")
                    val bytes = text.toByteArray(Charsets.UTF_8)
                    request.sendResponseHeaders(status, bytes.size.toLong())
                    request.responseBody.use { it.write(bytes) }
                }
                if (request.requestHeaders.getFirst("Host") != "localhost:$port") { reply(403,"Acceso no permitido"); return@use }
                when {
                    request.requestMethod == "GET" && request.requestURI.path == path -> {
                        val id = Gson().toJson(clientId)
                        val challenge = Gson().toJson(nonce)
                        reply(200, """<!doctype html><html lang="es"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>Ingresar con Google</title></head>
                            <body style="font-family:system-ui;max-width:520px;margin:12vh auto;padding:24px"><h1>Continuar con Google</h1><p>Elige la cuenta vinculada a tu usuario de Sistematienda.</p><div id="google"></div><p id="estado" role="status"></p>
                            <script src="https://accounts.google.com/gsi/client" async onload="iniciar()"></script><script>
                            function iniciar(){google.accounts.id.initialize({client_id:$id,nonce:$challenge,callback:async function(r){
                              try {const response=await fetch('$path/token',{method:'POST',headers:{'Content-Type':'text/plain'},body:r.credential});
                                document.getElementById('estado').textContent=response.ok?'Cuenta seleccionada. Puedes volver a la aplicación.':'No se pudo verificar la cuenta. Inténtalo nuevamente.';
                              }catch(e){document.getElementById('estado').textContent='No se pudo volver a la aplicación. Inténtalo nuevamente.';}
                            }});google.accounts.id.renderButton(document.getElementById('google'),{theme:'outline',size:'large',text:'continue_with',locale:'es'});}
                            </script></body></html>""".trimIndent(), true)
                    }
                    request.requestMethod == "POST" && request.requestURI.path == "$path/token" -> {
                        if (request.requestHeaders.getFirst("Origin") != origin) { reply(403,"Acceso no permitido"); return@use }
                        val token = request.requestBody.readNBytes(16385).toString(Charsets.UTF_8)
                        val validNonce = runCatching {
                            val parts = token.split('.')
                            parts.size == 3 && JsonParser.parseString(Base64.getUrlDecoder().decode(parts[1]).toString(Charsets.UTF_8)).asJsonObject.get("nonce")?.asString == nonce
                        }.getOrDefault(false)
                        if (token.length > 16384 || !validNonce) reply(400,"No se pudo verificar la cuenta")
                        else { reply(200,"Cuenta seleccionada"); answer.complete(token) }
                    }
                    else -> reply(404,"Página no disponible")
                }
            }
        }
        try {
            server.start()
            browse(URI.create(origin + path))
            try { withTimeout(120000) { answer.await() } }
            catch (_: TimeoutCancellationException) { throw GoogleAccessException("El acceso con Google venció. Inténtalo nuevamente.") }
        } finally { server.stop(0) }
    }
}

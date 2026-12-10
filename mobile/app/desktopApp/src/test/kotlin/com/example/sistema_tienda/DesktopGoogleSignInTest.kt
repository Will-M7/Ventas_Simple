package com.example.sistema_tienda

import com.example.sistema_tienda.erp.GoogleAccessException
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URI
import java.util.Base64
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class DesktopGoogleSignInTest {
    private fun port() = ServerSocket(0).use { it.localPort }
    private fun request(uri: URI, body: String? = null, origin: String? = null): Pair<Int,String> {
        val connection = uri.toURL().openConnection() as HttpURLConnection
        connection.connectTimeout = 2000; connection.readTimeout = 2000
        try {
            if (body != null) {
                connection.requestMethod = "POST"; connection.doOutput = true
                connection.setRequestProperty("Content-Type","text/plain")
                // HttpURLConnection filters Origin by default; use its standard opt-in for this test.
                if (origin != null) connection.setRequestProperty("Origin",origin)
                connection.outputStream.use { it.write(body.toByteArray()) }
            }
            val status = connection.responseCode
            return status to (if (status >= 400) connection.errorStream else connection.inputStream).use { it?.readBytes()?.toString(Charsets.UTF_8).orEmpty() }
        } finally { connection.disconnect() }
    }

    @Test fun browserFlowUsesLoopbackAnUnpredictablePathAndRejectsWrongOriginsAndNonces() = runBlocking {
        System.setProperty("sun.net.http.allowRestrictedHeaders","true")
        val opened = CompletableDeferred<URI>()
        val p = port()
        val provider = DesktopGoogleSignIn("test.apps.googleusercontent.com",p) { opened.complete(it) }
        val result = async { provider.idToken() }
        val uri = withTimeout(3000) { opened.await() }
        try {
            assertEquals("localhost",uri.host)
            assertTrue(uri.path.matches(Regex("/acceso/[a-f0-9-]{36}")))
            val page = withContext(Dispatchers.IO) { request(uri) }
            assertEquals(200,page.first)
            assertTrue(page.second.contains("https://accounts.google.com/gsi/client"))
            assertTrue(page.second.contains("Continuar con Google"))
            val nonce = Regex("nonce:\"([^\"]+)\"").find(page.second)!!.groupValues[1]
            val tokenUri = URI.create(uri.toString()+"/token")
            val rejected = withContext(Dispatchers.IO) { request(tokenUri,"invalid","http://untrusted.example") }
            assertEquals(403,rejected.first)
            val origin = "http://localhost:$p"
            assertEquals(400,withContext(Dispatchers.IO) { request(tokenUri,"invalid",origin) }.first)
            assertFalse(result.isCompleted)
            val claims = Base64.getUrlEncoder().withoutPadding().encodeToString("{\"nonce\":\"$nonce\"}".toByteArray())
            val token = "header.$claims.signature"
            assertEquals(200,withContext(Dispatchers.IO) { request(tokenUri,token,origin) }.first)
            assertEquals(token,withTimeout(3000) { result.await() })
        } finally { result.cancelAndJoin() }
    }

    @Test fun cancellingClosesTheLocalListenerAndMissingConfigurationNeverOpensTheBrowser() = runBlocking {
        val opened = CompletableDeferred<URI>()
        val p = port()
        val job = async { DesktopGoogleSignIn("test.apps.googleusercontent.com",p) { opened.complete(it) }.idToken() }
        withTimeout(3000) { opened.await() }
        job.cancelAndJoin()
        withContext(Dispatchers.IO) { ServerSocket(p).close() }
        var browsed = false
        val missing = runCatching { DesktopGoogleSignIn("",p) { browsed = true }.idToken() }.exceptionOrNull()
        assertTrue(missing is GoogleAccessException)
        assertFalse(browsed)
    }
}

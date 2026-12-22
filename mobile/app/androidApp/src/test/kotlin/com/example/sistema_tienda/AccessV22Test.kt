package com.example.sistema_tienda

import com.example.sistema_tienda.erp.*
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

class AccessV22Test {
    private val uid = "11111111-1111-4111-8111-111111111111"
    private val sid = "22222222-2222-4222-8222-222222222222"
    private fun session(role: String = "SUPER_ADMIN", root: Boolean = true) = """{"token":"session-token","expires_in":604800,"user":{"id":"$uid","username":"ana","full_name":"Ana","system_role":"$role","is_root_admin":$root,"global_screens":["sucursales","usuarios","finanzas_globales","auditoria"],"has_google_linked":true,"google_email":"ana@gmail.com"},"accessible_stores":[{"id":"$sid","code":"T1","name":"Centro","permissions":[]}]}"""
    private fun response(body: String, status: Int = 200) = MockResponse().setResponseCode(status).setHeader("Content-Type","application/json").setBody(body)

    @Test fun googleUsesTheServersPublicClientIdBeforeLogin() = runBlocking {
        MockWebServer().use { server ->
            val api = ErpClient(MemoryLocal())
            api.saveHost(server.url("/").toString())
            val web = "web.apps.googleusercontent.com"
            val platform = PlatformUi(image = {}, imagePicker = {}, scanner = { _, _ -> },
                googleSignIn = GoogleSignIn { clientId ->
                    assertEquals(web, clientId)
                    "signed-test-id"
                })
            server.enqueue(response("""{"enabled":true,"client_id":"$web"}"""))
            assertEquals("signed-test-id", platform.googleToken(api))
            val request = server.takeRequest()
            assertEquals("/api/v2/auth/google/config", request.path)
            assertNull(request.getHeader("Authorization"))
            server.enqueue(response("""{"googleEnabled":false,"reason":"missing_client_id","client_id":null}"""))
            assertEquals(MISSING_GOOGLE_CLIENT, runCatching { platform.googleToken(api) }.exceptionOrNull()?.message)
            server.enqueue(response("""{"googleEnabled":false,"reason":"disabled_by_admin","client_id":null}"""))
            assertEquals(GOOGLE_DISABLED, runCatching { platform.googleToken(api) }.exceptionOrNull()?.message)
            server.enqueue(response("""{"googleEnabled":true,"client_id":"$web"}"""))
            assertEquals("signed-test-id", platform.googleToken(api))
        }
    }

    @Test fun assignmentManagementUsesTheCorrectBranchAndProtectsTheCurrentAdmin() = runBlocking {
        MockWebServer().use { server ->
            val api = ErpClient(MemoryLocal())
            api.saveHost(server.url("/").toString())
            server.enqueue(response(session(root = false)))
            api.login("ana", "12345678")
            val admin = JsonParser.parseString(session(root = false)).asJsonObject.getAsJsonObject("user")
            assertFalse(recordActions(api, "users", admin).any {
                it.method == "DELETE" && it.path == "users/$uid" || it.kind == "admin_access" || it.path.endsWith("/status")
            })
            val employee = java.util.UUID.randomUUID().toString()
            val assignment = java.util.UUID.randomUUID().toString()
            val user = JsonParser.parseString("""{"id":"$employee","is_active":true,"system_role":"NONE",
                "assignments":[{"store_id":"$sid","assignment_id":"$assignment","is_active":true}]}""").asJsonObject
            val actions = recordActions(api, "users", user)
            val remove = "stores/$sid/assignments/$assignment"
            assertTrue(actions.any { it.method == "DELETE" && it.path == remove && it.title == "Quitar de sucursal" })
            assertTrue(actions.any { it.path == "users/$employee" && it.method == "DELETE" && !it.warning.isNullOrBlank() })
            api.selectStore(sid)
            assertFalse(pageActions(api, "staff").any { it.path.endsWith("assignments") })
            val staff = JsonParser.parseString("""{"id":"$assignment","user_id":"$employee","is_active":true}""").asJsonObject
            assertTrue(recordActions(api, "staff", staff).any {
                it.method == "DELETE" && it.path == remove && it.title == "Quitar de esta sucursal"
            })
        }
    }

    @Test fun googleLoginUsesTheSamePersistentSessionAndNeverStoresTheIdentityToken() = runBlocking {
        MockWebServer().use { server ->
            val local = MemoryLocal(); val api = ErpClient(local)
            api.saveHost(server.url("/").toString())
            server.enqueue(response(session()))
            api.googleLogin("google-identity-token")
            val request = server.takeRequest()
            assertEquals("/api/v2/auth/google/login", request.path)
            assertNull(request.getHeader("Authorization")); assertNull(request.getHeader("X-Store-Id"))
            assertEquals("google-identity-token", JsonParser.parseString(request.body.readUtf8()).asJsonObject.string("id_token"))
            val logged = api.session.value!!
            assertTrue(logged.login.user.is_root_admin)
            assertTrue(logged.login.user.has_google_linked)
            assertEquals("ana@gmail.com",logged.login.user.google_email)
            assertTrue(logged.expiresAtEpochSeconds > System.currentTimeMillis()/1000 + 604790)
            assertEquals(logged,ErpClient(local).session.value)
            assertFalse(local.values.values.any { it.contains("google-identity-token") })
        }
    }

    @Test fun publicGoogleFailuresDoNotSendOrInvalidateAnExistingSession() = runBlocking {
        MockWebServer().use { server ->
            val api = ErpClient(MemoryLocal()); api.saveHost(server.url("/").toString())
            server.enqueue(response(session())); api.login("ana","12345678"); server.takeRequest()
            server.enqueue(response("""{"error":{"code":"invalid_google_token","message":"Token inválido"}}""",401))
            assertTrue(runCatching { api.googleLogin("bad") }.isFailure)
            val req = server.takeRequest()
            assertNull(req.getHeader("Authorization")); assertNull(req.getHeader("X-Store-Id")); assertNotNull(api.session.value)
            server.enqueue(response("{}")); api.recoverGooglePassword("recovery-token","abcdefgh")
            val recovery = server.takeRequest()
            assertEquals("/api/v2/auth/google/recover-password",recovery.path)
            assertNull(recovery.getHeader("Authorization"))
            assertEquals("abcdefgh",JsonParser.parseString(recovery.body.readUtf8()).asJsonObject.string("new_password"))
        }
    }

    @Test fun linkAndUnlinkCloseTheRevokedSessionWithoutRequestingElevation() = runBlocking {
        MockWebServer().use { server ->
            val local = MemoryLocal(); val api = ErpClient(local); api.saveHost(server.url("/").toString())
            server.enqueue(response(session())); api.login("ana","12345678"); server.takeRequest()
            server.enqueue(response("{}")); api.linkGoogle("google-link-token")
            assertEquals("/api/v2/auth/google/link",server.takeRequest().path)
            assertNull(api.session.value); assertFalse(api.elevation.challenge.value)
            assertTrue(api.authNotice.value.contains("vinculada"))
            assertFalse(local.values.values.any { it.contains("google-link-token") })
            server.enqueue(response(session())); api.login("ana","12345678"); server.takeRequest()
            server.enqueue(response("{}")); api.unlinkGoogle()
            assertEquals("DELETE",server.takeRequest().method)
            assertNull(api.session.value); assertTrue(api.authNotice.value.contains("desvinculada"))
        }
    }

    @Test fun globalRoleReadsRequireFiveMinuteElevationAndProfileRefreshDoesNotExtendTheSession() = runBlocking {
        MockWebServer().use { server ->
            val api = ErpClient(MemoryLocal()); api.saveHost(server.url("/").toString())
            server.enqueue(response(session())); api.login("ana","12345678"); server.takeRequest()
            val deadline = api.session.value!!.expiresAtEpochSeconds
            val roles = async { api.request("global-roles") }
            withTimeout(2000) { while (!api.elevation.challenge.value) delay(10) }
            assertNull(server.takeRequest(100,TimeUnit.MILLISECONDS))
            api.elevation.accept("proof",System.currentTimeMillis()/1000+300)
            server.enqueue(response("""{"items":[]}""")); api.elevation.finish(true); roles.await()
            assertEquals("proof",server.takeRequest().getHeader("X-Elevation-Token"))
            val me = JsonParser.parseString(session()).asJsonObject.apply { remove("token"); remove("expires_in") }
            server.enqueue(response(me.toString())); api.refreshMe()
            assertEquals(deadline,api.session.value!!.expiresAtEpochSeconds)
            assertEquals("session-token",api.session.value!!.login.token)
        }
    }

    @Test fun rootManagementActionsNeverDisableOrReducePrivilegesAndOtherAdminsHaveAllControls() = runBlocking {
        MockWebServer().use { server ->
            val api = ErpClient(MemoryLocal()); api.saveHost(server.url("/").toString())
            server.enqueue(response(session())); api.login("ana","12345678")
            val root = JsonParser.parseString(session()).asJsonObject.getAsJsonObject("user").apply { addProperty("is_active",true) }
            val protectedActions = recordActions(api,"users",root)
            assertFalse(protectedActions.any { it.path.endsWith("/status") || it.kind == "admin_access" || it.path == "users/$uid" && it.method == "DELETE" })
            assertTrue(protectedActions.any { it.path.endsWith("reset-password") })
            val peer = root.deepCopy().apply { addProperty("id", "33333333-3333-4333-8333-333333333333"); addProperty("is_root_admin",false) }
            val actions = recordActions(api,"users",peer)
            assertTrue(actions.any { it.kind == "admin_access" })
            assertTrue(actions.any { it.path.endsWith("google-link") && it.method == "DELETE" })
            assertFalse(actions.first { it.path.endsWith("/status") }.initial.adminFlag("is_active"))
        }
    }

    @Test fun passwordAndScreenGrantsAreExactWithoutInventingServerScreenKeys() {
        assertFalse(validPassword("1234567")); assertTrue(validPassword("12345678"))
        assertFalse(validPassword("😀😀😀😀")); assertTrue(validPassword("😀".repeat(8)))
        assertFalse(validPassword("x".repeat(1025)))
        val field = Field("new_password","Nueva contraseña",InputType.PASSWORD)
        assertEquals("12345678",readFields(listOf(field),mapOf("new_password" to "12345678")).string("new_password"))
        assertTrue(runCatching { readFields(listOf(field),mapOf("new_password" to "1234567")) }.isFailure)
        val original = listOf("tienda.gestionar_roles","custom.future","productos.ver","pos.vender")
        val selected = listOf("expenses","kardex","profile")
        val grants = roleScreenGrants(original,selected)
        assertFalse(grants.contains("pos.vender")); assertTrue(grants.contains("custom.future"))
        assertEquals(selected,selectedStoreScreens(grants))
        assertEquals(listOf("gastos"), roleApiScreens(selected))
        val limited = listOf("personal.ver", "productos.ver")
        val unchanged = roleScreenGrants(limited, selectedStoreScreens(limited))
        assertEquals(limited.toSet(), unchanged.toSet())
        assertFalse(unchanged.contains("personal.registrar_pago"))
        val paymentsOnly = listOf("personal.registrar_pago")
        assertTrue(roleApiScreens(listOf("staff", "profile"), paymentsOnly).isEmpty())
        val role = JsonParser.parseString("""{"screens":["finanzas_globales"]}""").asJsonObject
        assertEquals(listOf("finanzas_globales"), initialGlobalScreens("global_role", role))
        assertTrue(initialGlobalScreens("global_role", JsonObject()).isEmpty())
        assertEquals(GLOBAL_SCREEN_TITLES.keys.toList(), initialGlobalScreens("admin_user", JsonObject()))
        val finance = PermissionChecker("SUPER_ADMIN",PermissionChecker.OPERATIONAL_PERMISSIONS, listOf("finanzas_globales"))
        assertTrue(finance.can("accounting.journal")); assertTrue(finance.can("dashboard.finanzas_tienda"))
        assertFalse(finance.can("stores.manage")); assertFalse(finance.can("tienda.gestionar_usuarios"))
    }

    @Test fun missingGoogleConfigurationAndAuditSummariesUsePlainSpanishAndExactCents() {
        val error = googleAccessError(ApiError(503,"google_not_configured","falta GOOGLE_CLIENT_ID"))
        assertTrue(error.contains("servidor")); assertTrue(error.contains("GOOGLE_CLIENT_ID"))
        val event = JsonParser.parseString("""{"event_type":"VENTA","store_name":"Sucursal Centro","details":{"total_cents":4500}}""").asJsonObject
        assertEquals("Venta en Sucursal Centro · S/ 45.00",auditEventSummary(event))
        assertEquals("09/12/2026 22:00",localBusinessTime("2026-12-10T03:00:00Z"))
        assertEquals("Vinculación de Google",auditActionLabel("auth.google_link"))
    }
}

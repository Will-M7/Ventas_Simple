package com.example.sistema_tienda

import com.example.sistema_tienda.erp.*
import com.google.gson.JsonObject
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test

class ApiV2Test {
    private val userId = "11111111-1111-4111-8111-111111111111"
    private val storeId = "22222222-2222-4222-8222-222222222222"
    private val otherStore = "33333333-3333-4333-8333-333333333333"

    private fun login(token: String = "token", role: String = "NONE", count: Int = 1): String {
        val stores =
            listOf(storeId, otherStore).take(count).joinToString(",") {
                """{"id":"$it","code":"T1","name":"Centro","permissions":["pos.vender","productos.ver"],"role_id":null,"role_name":"Dinámico"}"""
            }
        return """{"token":"$token","expires_in":3600,"user":{"id":"$userId","username":"test","full_name":"Prueba","system_role":"$role"},"accessible_stores":[$stores]}"""
    }

    private fun response(body: String, code: Int = 200) =
        MockResponse()
            .setResponseCode(code)
            .setHeader("Content-Type", "application/json")
            .setBody(body)

    @Test
    fun sessionSurvivesRecreationUntilItsPersistedDeadlineOrExplicitLogout() = runBlocking {
        MockWebServer().use { server ->
            val local = MemoryLocal()
            val api = ErpClient(local)
            api.saveHost(server.url("/").toString())
            server.enqueue(response(login().replace("3600", "604800")))
            api.login("test", "password")
            val deadline = api.session.value!!.expiresAtEpochSeconds
            assertTrue(deadline > System.currentTimeMillis() / 1000 + 604790)
            val restored = ErpClient(local)
            assertEquals(api.session.value, restored.session.value)
            assertEquals(storeId, restored.session.value!!.activeStoreId)
            assertEquals(deadline, restored.session.value!!.expiresAtEpochSeconds)
            local.write("session_v2", api.gson.toJson(api.session.value!!.copy(expiresAtEpochSeconds = 1)))
            assertNull(ErpClient(local).session.value)
            restored.logout()
            assertNull(local.read("session_v2"))
            assertNull(ErpClient(local).session.value)
        }
    }

    @Test
    fun supremeMutationWaitsForElevationAndDoesNotPersistTheProof() = runBlocking {
        MockWebServer().use { server ->
            val local = MemoryLocal()
            val api = ErpClient(local)
            api.saveHost(server.url("/").toString())
            server.enqueue(response(login(role = "SUPER_ADMIN")))
            api.login("test", "password")
            server.takeRequest()
            val mutation = async { api.request("stores", "POST", JsonObject().apply { addProperty("name", "Nueva") }) }
            withTimeout(2000) { while (!api.elevation.challenge.value) delay(10) }
            assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
            val until = java.time.Instant.now().plusSeconds(300).toString()
            server.enqueue(response("""{"elevation_token":"proof","elevated_until":"$until"}"""))
            api.verifyElevation("correct-password")
            assertEquals("/api/v2/auth/verify-elevation", server.takeRequest().path)
            server.enqueue(response("{}", 201))
            api.elevation.finish(true)
            mutation.await()
            assertEquals("proof", server.takeRequest().getHeader("X-Elevation-Token"))
            assertTrue(api.elevation.remainingSeconds() in 299..300)
            assertNull(ErpClient(local).elevation.token())
            api.elevation.accept("expired", 1)
            assertNull(api.elevation.token())
            val cancelled = async { runCatching { api.request("stores", "POST", JsonObject()) } }
            withTimeout(2000) { while (!api.elevation.challenge.value) delay(10) }
            api.elevation.finish(false)
            assertTrue(cancelled.await().isFailure)
            assertNotNull(api.session.value)
            assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
        }
    }

    @Test
    fun passwordsNeverEnterPendingCommandStorage() = runBlocking {
        MockWebServer().use { server ->
            val local = MemoryLocal()
            val api = ErpClient(local)
            api.saveHost(server.url("/").toString())
            server.enqueue(response(login()))
            api.login("test", "password")
            api.prepareCommand("users", "POST", JsonObject().apply { addProperty("password", "secret-password") }, false)
            assertNull(api.pendingCommand("users"))
        }
    }

    @Test
    fun exactLoginContractAndHeadersAreUsedIncludingPrivateImages() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(response(login()))
            server.enqueue(response("{\"items\":[],\"total\":0}"))
            server.enqueue(response("image"))
            val api = ErpClient(MemoryLocal())
            api.saveHost(server.url("/").toString())
            api.login("test", "password")
            val req = server.takeRequest()
            assertEquals("/api/v2/auth/login", req.path)
            assertNull(req.getHeader("Authorization"))
            assertNull(req.getHeader("X-Store-Id"))
            assertEquals(storeId, api.session.value!!.activeStoreId)
            api.products("azúcar + café", 0)
            val products = server.takeRequest()
            assertEquals("Bearer token", products.getHeader("Authorization"))
            assertEquals(storeId, products.getHeader("X-Store-Id"))
            assertTrue(products.path!!.startsWith("/api/v2/stores/$storeId/products?"))
            api.imageBytes(userId)
            val image = server.takeRequest()
            assertEquals("/api/v2/products/$userId/image", image.path)
            assertEquals("Bearer token", image.getHeader("Authorization"))
            assertEquals(storeId, image.getHeader("X-Store-Id"))
        }
    }

    @Test
    fun globalRolesHaveNoStoreContextAndCollaboratorsNeverRequireSelection() =
        runBlocking {
            MockWebServer().use { server ->
                val api = ErpClient(MemoryLocal())
                api.saveHost(server.url("/").toString())
                for ((role, count) in
                    listOf("NONE" to 0, "NONE" to 2, "SUPER_ADMIN" to 1, "ECONOMISTA" to 1)) {
                    server.enqueue(response(login(role = role, count = count)))
                    api.login("test", "password")
                    assertNull(api.session.value!!.activeStoreId)
                    assertEquals(
                        false,
                        requiresStoreSelection(api.session.value!!),
                    )
                }
            }
        }

    @Test
    fun delayed401CannotInvalidateNewLoginEvenWhenTokenStringIsIdentical() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(response(login()))
            server.enqueue(
                response("{\"error\":{\"code\":\"unauthorized\",\"message\":\"revocado\"}}", 401)
                    .setHeadersDelay(600, TimeUnit.MILLISECONDS)
            )
            server.enqueue(response(login()))
            val api = ErpClient(MemoryLocal())
            api.saveHost(server.url("/").toString())
            api.login("test", "password")
            server.takeRequest()
            val old = async(Dispatchers.IO) { runCatching { api.request("permissions") } }
            assertNotNull(server.takeRequest(3, TimeUnit.SECONDS))
            api.login("test", "password")
            assertTrue(old.await().exceptionOrNull() is ApiError)
            assertNotNull(api.session.value)
        }
    }

    @Test
    fun current401ClearsSessionButDoesNotRemovePersistedDrafts() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(response(login()))
            server.enqueue(
                response("{\"error\":{\"code\":\"unauthorized\",\"message\":\"revocado\"}}", 401)
            )
            val local = MemoryLocal()
            val api = ErpClient(local)
            api.saveHost(server.url("/").toString())
            api.login("test", "password")
            val scope = api.scope()
            api.drafts.save(scope, SaleDraft())
            val error = runCatching { api.request("permissions") }.exceptionOrNull() as ApiError
            assertEquals(401, error.status)
            assertEquals("revocado", error.message)
            assertNull(api.session.value)
            assertNotNull(local.read(scope.key()))
        }
    }

    @Test
    fun changedStoreRejectsLateDataAndUpdatesHeaders() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(response(login(count = 2)))
            server.enqueue(response("{\"items\":[]}").setHeadersDelay(300, TimeUnit.MILLISECONDS))
            server.enqueue(response("{\"items\":[]}"))
            val api = ErpClient(MemoryLocal())
            api.saveHost(server.url("/").toString())
            api.login("test", "password")
            server.takeRequest()
            api.selectStore(storeId)
            val old = async(Dispatchers.IO) { runCatching { api.request("categories") } }
            server.takeRequest()
            api.selectStore(otherStore)
            assertTrue(old.await().isFailure)
            api.request("categories")
            assertEquals(otherStore, server.takeRequest().getHeader("X-Store-Id"))
        }
    }

    @Test
    fun pendingCommandsKeepUuidAndBodyAcrossRecreation() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(response(login()))
            val local = MemoryLocal()
            val api = ErpClient(local)
            api.saveHost(server.url("/").toString())
            api.login("test", "password")
            val path = api.storePath("inventory/adjustments")
            val original =
                api.prepareCommand(
                    path,
                    "POST",
                    JsonObject().apply { addProperty("quantity_delta", 2) },
                    true,
                )
            val restored = ErpClient(local)
            assertEquals(original, restored.pendingCommand(path))
            assertEquals(
                original,
                restored.prepareCommand(
                    path,
                    "POST",
                    JsonObject().apply { addProperty("quantity_delta", 99) },
                    true,
                ),
            )
            assertNotNull(
                com.google.gson.JsonParser.parseString(original.body).asJsonObject["operation_id"]
            )
        }
    }

    @Test
    fun actualAndAlternativeAccessibleStoreNamesDeserialize() {
        val gson = com.google.gson.Gson()
        val actual = gson.fromJson(login(), LoginResponse::class.java).accessible_stores.single()
        val alternative =
            gson
                .fromJson(
                    login()
                        .replace("\"id\":\"$storeId\"", "\"store_id\":\"$storeId\"")
                        .replace("\"code\"", "\"store_code\"")
                        .replace("\"name\"", "\"store_name\""),
                    LoginResponse::class.java,
                )
                .accessible_stores
                .single()
        assertEquals(actual, alternative)
    }

    @Test
    fun sharedPoolRecoversClosedConnectionsAndConsumesErrorBodies() = runBlocking {
        assertTrue(HttpPool.client.retryOnConnectionFailure)
        MockWebServer().use { server ->
            server.enqueue(response(login()))
            val api = ErpClient(MemoryLocal())
            assertSame(HttpPool.client.connectionPool, api.http.connectionPool)
            api.saveHost(server.url("/").toString())
            api.login("test", "password")
            server.takeRequest()
            server.enqueue(
                response("{\"error\":{\"code\":\"bad\",\"message\":\"Revisar\"}}", 400)
                    .setSocketPolicy(SocketPolicy.DISCONNECT_AT_END)
            )
            assertEquals(
                400,
                (runCatching { api.request("categories") }.exceptionOrNull() as ApiError).status,
            )
            server.takeRequest()
            server.enqueue(response("{\"items\":[]}"))
            assertEquals(0, api.request("categories").asJsonObject.getAsJsonArray("items").size())
            assertEquals("Bearer token", server.takeRequest().getHeader("Authorization"))
        }
    }

    @Test
    fun lostHeadersOnReusedConnectionAreRetriedForReadRequests() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(response(login()))
            val api = ErpClient(MemoryLocal())
            api.saveHost(server.url("/").toString())
            api.login("test", "password")
            server.takeRequest()
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
            server.enqueue(response("{\"items\":[]}"))
            assertEquals(0, api.request("categories").asJsonObject.getAsJsonArray("items").size())
            assertEquals("/api/v2/categories", server.takeRequest().path)
            assertEquals("/api/v2/categories", server.takeRequest().path)
            assertEquals(3, server.requestCount)
        }
    }

    @Test
    fun nonIdempotentMutationsAreNotRepeatedAfterAnUncertainResponse() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(response(login()))
            val api = ErpClient(MemoryLocal())
            api.saveHost(server.url("/").toString())
            api.login("test", "password")
            server.takeRequest()
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
            val result = runCatching {
                api.request(
                    "stores/$storeId/roles",
                    "POST",
                    JsonObject().apply { addProperty("name", "Cajero") },
                )
            }
            assertTrue(result.exceptionOrNull() is java.io.IOException)
            assertEquals(2, server.requestCount)
            assertEquals("POST", server.takeRequest().method)
            server.enqueue(response("{\"items\":[]}"))
            api.request("categories")
            assertEquals(3, server.requestCount)
        }
    }
}

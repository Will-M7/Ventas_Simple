package com.example.sistema_tienda.erp

import com.google.gson.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.UUID
import java.util.concurrent.TimeUnit

class ApiError(val status: Int, val code: String, message: String) : Exception(message)
data class AuthSnapshot(val origin: String, val token: String?, val storeId: String?, val generation: Long)
data class PendingCommand(val method: String, val path: String, val body: String)

object ServerAddress {
    fun normalize(value: String): String {
        val raw = value.trim()
        require(raw.isNotBlank()) { "Configura el servidor" }
        val candidate = if (raw.contains("://")) raw else "http://$raw${if (raw.contains(':')) "" else ":3001"}/"
        val url = candidate.toHttpUrl()
        require(url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null) { "URL sin credenciales, parámetros ni fragmentos" }
        return url.newBuilder().encodedPath(url.encodedPath.trimEnd('/') + "/").build().toString()
    }
    fun api(base: String) = normalize(base) + "api/v2/"
}

/** One pool per process, shared by API requests and private image downloads. */
object HttpPool {
    val client = OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS).callTimeout(60, TimeUnit.SECONDS)
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build()
}

open class ErpClient(val local: LocalStore) {
    val gson = Gson()
    private var generation = 0L
    private val state = MutableStateFlow(runCatching {
        local.read("session_v2")?.let { gson.fromJson(it, Session::class.java) }?.takeIf {
            it.origin == local.read("server_v2") && it.login.token.isNotBlank()
        }?.let { restored ->
            restored.copy(activeStoreId = restored.login.accessible_stores.singleOrNull()?.id?.takeIf { restored.login.user.system_role == "NONE" })
        }
    }.getOrNull())
    val session = state.asStateFlow()
    @Volatile var host: String = local.read("server_v2").orEmpty(); private set
    val drafts = DraftStore(local)
    @Synchronized fun snapshot() = AuthSnapshot(host, state.value?.login?.token, state.value?.activeStoreId, generation)
    @Synchronized fun current(value: AuthSnapshot) = value.generation == generation && value.origin == host && value.token == state.value?.login?.token && value.storeId == state.value?.activeStoreId
    @Synchronized fun saveHost(value: String) {
        val normalized = ServerAddress.normalize(value)
        if (host != normalized) { logout(); local.write("server_v2", normalized); host = normalized }
    }
    @Synchronized fun logout() { local.write("session_v2", null); generation++; state.value = null }
    @Synchronized fun clearIfCurrent(value: AuthSnapshot) {
        // Changing store must not hide a revoked session, but a new login always increments generation.
        if (value.generation == generation && value.origin == host && value.token == state.value?.login?.token) logout()
    }
    @Synchronized fun selectStore(id: String?) {
        val old = requireNotNull(state.value)
        require(id == null || old.login.accessible_stores.any { it.id == id })
        val next = old.copy(activeStoreId = id)
        local.write("session_v2", gson.toJson(next))
        state.value = next
    }
    @Synchronized private fun accept(login: LoginResponse, expected: AuthSnapshot) {
        check(current(expected)) { "La sesión cambió; vuelve a ingresar" }
        UUID.fromString(login.user.id)
        login.accessible_stores.forEach { UUID.fromString(it.id) }
        val active = login.accessible_stores.singleOrNull()?.id?.takeIf { login.user.system_role == "NONE" }
        val next = Session(host, login, active)
        local.write("session_v2", gson.toJson(next)); generation++; state.value = next
    }
    val http: OkHttpClient = HttpPool.client.newBuilder().addInterceptor { chain ->
        val original = chain.request()
        val auth = original.tag(AuthSnapshot::class.java) ?: snapshot()
        val privateUrl = original.url.toString().startsWith(ServerAddress.api(auth.origin))
        val login = original.url.encodedPath.endsWith("/auth/login")
        val request = original.newBuilder().apply {
            // Do not transmit session headers to an arbitrary image host.
            removeHeader("Authorization"); removeHeader("X-Store-Id")
            if (privateUrl && !login) {
                auth.token?.let { header("Authorization", "Bearer $it") }
                auth.storeId?.let { header("X-Store-Id", it) }
            }
        }.build()
        chain.proceed(request).also { if (it.code == 401 && privateUrl && !login && auth.token != null) clearIfCurrent(auth) }
    }.build()

    suspend fun testConnection(value: String) {
        val url = ServerAddress.normalize(value) + "health"
        withContext(Dispatchers.IO) {
            HttpPool.client.newCall(Request.Builder().url(url).build()).execute().use { response ->
                val health = runCatching { JsonParser.parseString(response.body?.string()).asJsonObject }.getOrNull()
                check(response.isSuccessful && health?.get("status")?.asString == "ok") { "Servidor no disponible" }
            }
        }
    }
    suspend fun login(username: String, password: String) {
        val before = snapshot()
        val result = request("auth/login", "POST", gson.toJsonTree(mapOf("username" to username, "password" to password)), before)
        accept(gson.fromJson(result, LoginResponse::class.java), before)
    }
    suspend fun changePassword(current: String, next: String) {
        val before = snapshot()
        val result = request("auth/change-password", "POST", gson.toJsonTree(mapOf("current_password" to current, "new_password" to next)), before)
        accept(gson.fromJson(result, LoginResponse::class.java), before)
    }
    suspend fun refreshSystemStores() {
        val before = snapshot()
        val s = session.value ?: return
        if (!s.checker.isSuperAdmin() && !s.checker.isEconomista()) return
        val rows = request("stores", auth = before).asJsonObject.getAsJsonArray("items")
        synchronized(this) {
            check(current(before)) { "La sesión cambió" }
            val stores = rows.map { it.asJsonObject }.filter { it["is_active"]?.asBoolean != false }.map { row ->
                AccessibleStore(row.string("id"), row.string("code"), row.string("name"))
            }
            val next = s.copy(login = s.login.copy(accessible_stores = stores), activeStoreId = s.activeStoreId?.takeIf { id -> stores.any { it.id == id } })
            local.write("session_v2", gson.toJson(next)); state.value = next
        }
    }
    fun scope(): DraftScope {
        val s = requireNotNull(session.value)
        return DraftScope(host, s.login.user.id, requireNotNull(s.activeStoreId))
    }
    private fun commandScope(): DraftScope {
        val s = requireNotNull(session.value)
        return DraftScope(host, s.login.user.id, s.activeStoreId ?: "GLOBAL")
    }
    fun storePath(suffix: String) = "stores/${requireNotNull(session.value?.activeStoreId)}/$suffix"
    fun imageUrl(id: String) = ServerAddress.api(host) + "products/$id/image"
    suspend fun imageBytes(id: String): ByteArray = execute("products/$id/image", "GET", null, snapshot())
    suspend fun uploadImage(id: String, bytes: ByteArray, mime: String): JsonElement {
        require(bytes.size <= 5 * 1024 * 1024 && mime in listOf("image/jpeg", "image/png", "image/webp")) { "Imagen JPEG, PNG o WebP de hasta 5 MiB" }
        return JsonParser.parseString(execute("products/$id/image", "POST", bytes.toRequestBody(mime.toMediaType()), snapshot()).toString(Charsets.UTF_8))
    }
    suspend fun request(path: String, method: String = "GET", body: JsonElement? = null, auth: AuthSnapshot = snapshot()): JsonElement {
        val bytes = execute(path, method, body?.toString()?.toRequestBody("application/json".toMediaType()), auth)
        return if (bytes.isEmpty()) JsonNull.INSTANCE else JsonParser.parseString(bytes.toString(Charsets.UTF_8))
    }
    private suspend fun execute(path: String, method: String, body: RequestBody?, auth: AuthSnapshot): ByteArray = withContext(Dispatchers.IO) {
        require(!path.startsWith('/') && !path.contains("://") && !path.split('/').contains(".."))
        val payload = body ?: if (method in listOf("POST", "PUT", "PATCH")) "{}".toRequestBody("application/json".toMediaType()) else null
        val req = Request.Builder().url(ServerAddress.api(auth.origin) + path).tag(AuthSnapshot::class.java, auth).method(method, payload).build()
        http.newCall(req).execute().use { response ->
            val bytes = response.body?.bytes() ?: byteArrayOf()
            if (!response.isSuccessful) {
                val error = runCatching { JsonParser.parseString(bytes.toString(Charsets.UTF_8)).asJsonObject.getAsJsonObject("error") }.getOrNull()
                throw ApiError(response.code, error?.get("code")?.asString.orEmpty(), error?.get("message")?.asString ?: "Error HTTP ${response.code}")
            }
            check(current(auth)) { "La tienda o sesión cambió; actualiza la vista" }
            bytes
        }
    }
    suspend fun products(query: String, offset: Int): Pair<List<Product>, Long> {
        val path = storePath("products") + queryString(mapOf("q" to query, "limit" to "30", "offset" to offset.toString()))
        val result = request(path).asJsonObject
        return result.getAsJsonArray("items").map { gson.fromJson(it, Product::class.java) } to result["total"].asLong
    }
    /** Persist the complete immutable request before attempting the network. */
    fun prepareCommand(path: String, method: String, body: JsonObject, idempotent: Boolean): PendingCommand {
        val key = commandScope().key("command_") + "_" + hash(path)
        local.read(key)?.let { return gson.fromJson(it, PendingCommand::class.java) }
        val payload = body.deepCopy()
        if (idempotent) payload.addProperty("operation_id", UUID.randomUUID().toString())
        return PendingCommand(method, path, payload.toString()).also { local.write(key, gson.toJson(it)) }
    }
    fun pendingCommand(path: String): PendingCommand? = local.read(commandScope().key("command_") + "_" + hash(path))?.let { gson.fromJson(it, PendingCommand::class.java) }
    fun clearCommand(path: String) = local.write(commandScope().key("command_") + "_" + hash(path), null)
    private fun hash(path: String) = java.security.MessageDigest.getInstance("SHA-256").digest(path.toByteArray()).joinToString("") { "%02x".format(it) }
    suspend fun send(command: PendingCommand) = request(command.path, command.method, JsonParser.parseString(command.body))
}

fun queryString(values: Map<String, String>): String = values.filterValues { it.isNotBlank() }.entries.joinToString("&", prefix = "?") {
    java.net.URLEncoder.encode(it.key, "UTF-8") + "=" + java.net.URLEncoder.encode(it.value, "UTF-8")
}
fun JsonObject.string(key: String): String = get(key)?.takeUnless { it.isJsonNull }?.asString.orEmpty()
fun JsonObject.long(key: String): Long? = get(key)?.takeUnless { it.isJsonNull }?.asLong

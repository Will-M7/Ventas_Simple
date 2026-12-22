package com.example.sistema_tienda.erp

import com.google.gson.*
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

class ApiError(val status: Int, val code: String, message: String) : Exception(message)

data class AuthSnapshot(
    val origin: String,
    val token: String?,
    val storeId: String?,
    val generation: Long,
)

data class PendingCommand(val method: String, val path: String, val body: String)

object ServerAddress {
    fun normalize(value: String): String {
        val raw = value.trim()
        require(raw.isNotBlank()) { "Configura el servidor" }
        val candidate =
            if (raw.contains("://")) raw
            else "http://$raw${if (raw.contains(':')) "" else ":3001"}/"
        val url = candidate.toHttpUrl()
        require(
            url.username.isEmpty() &&
                url.password.isEmpty() &&
                url.query == null &&
                url.fragment == null
        ) {
            "URL sin credenciales, parámetros ni fragmentos"
        }
        return url.newBuilder().encodedPath(url.encodedPath.trimEnd('/') + "/").build().toString()
    }

    fun api(base: String) = normalize(base) + "api/v2/"
}

/** One pool per process, shared by API requests and private image downloads. */
object HttpPool {
    val client =
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .callTimeout(60, TimeUnit.SECONDS)
            .connectionPool(ConnectionPool(5, 30, TimeUnit.SECONDS))
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(true)
            .build()
}

open class ErpClient(val local: LocalStore, private val uploadTimeoutSeconds: Long = 60) {
    val gson = Gson()
    val elevation = ElevationManager()
    var onCredentialsCleared: () -> Unit = {}
    private var generation = 0L
    private val state =
        MutableStateFlow(
            runCatching {
                local
                    .read("session_v2")
                    ?.let { gson.fromJson(it, Session::class.java) }
                    ?.takeIf {
                        it.origin == local.read("server_v2") && it.login.token.isNotBlank() &&
                            it.expiresAtEpochSeconds > System.currentTimeMillis() / 1000
                    }
                    ?.let { restored ->
                        restored.copy(
                            activeStoreId =
                                restored.login.accessible_stores.singleOrNull()?.id?.takeIf {
                                    restored.login.user.system_role == "NONE"
                                }
                        )
                    }
            }
                .getOrNull()
        )
    val session = state.asStateFlow()
    private val startupLock = MutableStateFlow(state.value?.login?.user?.system_role == "SUPER_ADMIN")
    val locked = startupLock.asStateFlow()
    val authNotice = MutableStateFlow("")
    @Volatile
    var host: String = local.read("server_v2").orEmpty()
        private set

    val drafts = DraftStore(local)
    val receipts = ReceiptArchive(local)

    @Synchronized
    fun snapshot() =
        AuthSnapshot(host, state.value?.login?.token, state.value?.activeStoreId, generation)

    @Synchronized
    fun current(value: AuthSnapshot) =
        value.generation == generation &&
            value.origin == host &&
            value.token == state.value?.login?.token &&
            value.storeId == state.value?.activeStoreId

    @Synchronized
    fun saveHost(value: String) {
        val normalized = ServerAddress.normalize(value)
        if (host != normalized) {
            logout()
            local.write("server_v2", normalized)
            host = normalized
        }
    }

    private fun clearPos(session: Session?) {
        val storeId = session?.activeStoreId ?: return
        local.write(DraftScope(session.origin, session.login.user.id, storeId).key(), null)
    }

    private fun updateSession(next: Session, newLogin: Boolean = false) {
        val old = state.value
        if (newLogin || old?.activeStoreId != next.activeStoreId || old?.login?.user?.id != next.login.user.id) {
            clearPos(old)
            clearPos(next)
        }
        local.write("session_v2", gson.toJson(next))
        state.value = next
    }

    @Synchronized
    fun logout() {
        clearPos(state.value)
        elevation.clear()
        onCredentialsCleared()
        local.write("session_v2", null)
        generation++
        state.value = null
        startupLock.value = false
    }

    @Synchronized
    fun clearIfCurrent(value: AuthSnapshot) {
        // Changing store must not hide a revoked session, but a new login always increments
        // generation.
        if (
            value.generation == generation &&
                value.origin == host &&
                value.token == state.value?.login?.token
        )
            logout()
    }

    @Synchronized
    fun selectStore(id: String?) {
        val old = requireNotNull(state.value)
        require(id == null || old.login.accessible_stores.any { it.id == id })
        val next = old.copy(activeStoreId = id)
        updateSession(next)
    }

    @Synchronized
    fun openStoreContext(store: AccessibleStore) {
        val old = requireNotNull(state.value)
        require(old.checker.isSuperAdmin() || old.checker.isEconomista())
        UUID.fromString(store.id)
        val next =
            old.copy(
                login =
                    old.login.copy(
                        accessible_stores =
                            old.login.accessible_stores.filterNot { it.id == store.id } + store
                    ),
                activeStoreId = store.id,
            )
        updateSession(next)
    }

    @Synchronized
    private fun accept(login: LoginResponse, expected: AuthSnapshot) {
        check(current(expected)) { "La sesión cambió; vuelve a ingresar" }
        UUID.fromString(login.user.id)
        login.accessible_stores.forEach { UUID.fromString(it.id) }
        val active =
            login.accessible_stores.singleOrNull()?.id?.takeIf { login.user.system_role == "NONE" }
        val next = Session(host, login, active, System.currentTimeMillis() / 1000 + login.expires_in)
        elevation.clear()
        updateSession(next, newLogin = true)
        generation++
        startupLock.value = false
    }

    fun lockForEntry() { startupLock.value = state.value?.login?.user?.system_role == "SUPER_ADMIN" }

    suspend fun unlockSavedSession(password: String) {
        val before = snapshot()
        check(state.value?.login?.user?.system_role == "SUPER_ADMIN")
        verifyElevation(password)
        refreshMe()
        check(current(before)) { "La sesión cambió; vuelve a ingresar" }
        startupLock.value = false
    }

    val http: OkHttpClient =
        HttpPool.client
            .newBuilder()
            .addInterceptor { chain ->
                val original = chain.request()
                val auth = original.tag(AuthSnapshot::class.java) ?: snapshot()
                val privateUrl = original.url.toString().startsWith(ServerAddress.api(auth.origin))
                val login = listOf("/auth/login", "/auth/google/login", "/auth/google/recover-password").any { original.url.encodedPath.endsWith(it) }
                val request =
                    original
                        .newBuilder()
                        .apply {
                            // Do not transmit session headers to an arbitrary image host.
                            removeHeader("Authorization")
                            removeHeader("X-Store-Id")
                            removeHeader("X-Elevation-Token")
                            if (privateUrl && !login) {
                                auth.token?.let { header("Authorization", "Bearer $it") }
                                if (current(auth)) elevation.token()?.let { header("X-Elevation-Token", it) }
                                auth.storeId?.let { header("X-Store-Id", it) }
                            }
                        }
                        .build()
                val response = chain.proceed(request)
                try {
                    if (response.code == 401 && privateUrl && !login && auth.token != null)
                        clearIfCurrent(auth)
                    response
                } catch (error: Exception) {
                    response.close()
                    throw error
                }
            }
            .build()

    suspend fun testConnection(value: String) {
        val url = ServerAddress.normalize(value) + "health"
        withContext(Dispatchers.IO) {
            HttpPool.client.newCall(Request.Builder().url(url).build()).execute().use { response ->
                val health = runCatching {
                    JsonParser.parseString(response.body?.string()).asJsonObject
                }.getOrNull()
                check(response.isSuccessful && health?.get("status")?.asString == "ok") {
                    "Servidor no disponible"
                }
            }
        }
    }

    suspend fun login(username: String, password: String) {
        val before = snapshot()
        val result =
            request(
                "auth/login",
                "POST",
                gson.toJsonTree(mapOf("username" to username, "password" to password)),
                before,
            )
        onCredentialsCleared()
        authNotice.value = ""
        accept(gson.fromJson(result, LoginResponse::class.java), before)
    }

    suspend fun refreshMe() {
        val before = snapshot()
        val data = request("auth/me", auth = before).asJsonObject
        synchronized(this) {
            check(current(before)) { "La sesión cambió; vuelve a ingresar" }
            val previous = state.value ?: return
            val user = gson.fromJson(data.get("user"), ErpUser::class.java)
            val stores = data.getAsJsonArray("accessible_stores").map { gson.fromJson(it, AccessibleStore::class.java) }
            val next = previous.copy(login = previous.login.copy(user = user, accessible_stores = stores),
                activeStoreId = if (user.system_role == "NONE") stores.singleOrNull()?.id else previous.activeStoreId?.takeIf { id -> stores.any { it.id == id } })
            updateSession(next)
        }
    }

    suspend fun googleLogin(idToken: String) {
        val before = snapshot()
        val result = request("auth/google/login", "POST", gson.toJsonTree(mapOf("id_token" to idToken)), before)
        onCredentialsCleared()
        authNotice.value = ""
        accept(gson.fromJson(result, LoginResponse::class.java), before)
    }

    suspend fun recoverGooglePassword(idToken: String, next: String) {
        require(validPassword(next)) { "La contraseña requiere al menos 8 caracteres" }
        request("auth/google/recover-password", "POST", gson.toJsonTree(mapOf("id_token" to idToken, "new_password" to next)))
    }

    suspend fun linkGoogle(idToken: String) {
        val before = snapshot()
        request("auth/google/link", "POST", gson.toJsonTree(mapOf("id_token" to idToken)), before)
        if (current(before)) {
            logout()
            authNotice.value = "Cuenta de Google vinculada. Inicia sesión nuevamente para continuar."
        }
    }

    suspend fun unlinkGoogle() {
        val before = snapshot()
        request("auth/google/link", "DELETE", auth = before)
        if (current(before)) {
            logout()
            authNotice.value = "Cuenta de Google desvinculada. Inicia sesión con tu usuario y contraseña."
        }
    }

    suspend fun changePassword(current: String, next: String) {
        val before = snapshot()
        val result =
            request(
                "auth/change-password",
                "POST",
                gson.toJsonTree(mapOf("current_password" to current, "new_password" to next)),
                before,
            )
        onCredentialsCleared()
        authNotice.value = ""
        accept(gson.fromJson(result, LoginResponse::class.java), before)
    }

    suspend fun verifyElevation(password: String) {
        val before = snapshot()
        val result = request("auth/verify-elevation", "POST", gson.toJsonTree(mapOf("password" to password)), before).asJsonObject
        check(current(before)) { "La sesión cambió" }
        elevation.accept(result.string("elevation_token"), requireNotNull(DateTimeParser.parse(result.string("elevated_until"))) { "Fecha de autorización inválida" }.toEpochSecond())
    }

    suspend fun refreshSystemStores() {
        val before = snapshot()
        val s = session.value ?: return
        if (!s.checker.isSuperAdmin() && !s.checker.isEconomista()) return
        val rows = request("stores", auth = before).asJsonObject.getAsJsonArray("items")
        synchronized(this) {
            check(current(before)) { "La sesión cambió" }
            val stores =
                rows
                    .map { it.asJsonObject }
                    .filter { it["is_active"]?.asBoolean != false }
                    .map { row ->
                        AccessibleStore(row.string("id"), row.string("code"), row.string("name"))
                    }
            val next =
                s.copy(
                    login = s.login.copy(accessible_stores = stores),
                    activeStoreId = s.activeStoreId?.takeIf { id -> stores.any { it.id == id } },
                )
            updateSession(next)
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

    suspend fun imageBytes(id: String): ByteArray =
        execute("products/$id/image", "GET", null, snapshot())

    suspend fun logoBytes(path: String): ByteArray = withContext(Dispatchers.IO) {
        require(Regex("/uploads/products/[a-fA-F0-9-]{36}[.]png").matches(path))
        val url = ServerAddress.normalize(host) + path.removePrefix("/")
        HttpPool.client.newCall(Request.Builder().url(url).build()).execute().use {
            check(it.isSuccessful)
            requireNotNull(it.body).bytes()
        }
    }

    suspend fun downloadInventory(format: String, query: String, status: String = "ALL"): ByteArray {
        require(format == "xlsx" || format == "pdf")
        val auth = snapshot()
        val branch = requireNotNull(auth.storeId)
        val params = queryString(mapOf("format" to format, "q" to query, "status" to status))
        val data = execute("branches/$branch/products/export$params", "GET", null, auth)
        val signature = if (format == "xlsx") "PK" else "%PDF-"
        require(data.take(signature.length).toByteArray().decodeToString() == signature) { "Archivo de inventario inválido." }
        return data
    }

    suspend fun uploadImage(id: String, bytes: ByteArray, mime: String, brand: Boolean = false): JsonElement {
        require(
            bytes.size <= 5 * 1024 * 1024 && mime in listOf("image/jpeg", "image/png", "image/webp")
        ) {
            "Imagen JPEG, PNG o WebP de hasta 5 MiB"
        }
        val form = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("image", "producto.${Attachment(bytes, mime).extension}", bytes.toRequestBody(mime.toMediaType()))
            .build()
        return JsonParser.parseString(
            execute(
                    if (brand) "brands/$id/logo" else "products/$id/image",
                    "POST",
                    form,
                    snapshot(),
                )
                .toString(Charsets.UTF_8)
        )
    }

    private val uploadHttp by lazy {
        http.newBuilder()
            .writeTimeout(uploadTimeoutSeconds, TimeUnit.SECONDS)
            .readTimeout(uploadTimeoutSeconds, TimeUnit.SECONDS)
            .callTimeout(uploadTimeoutSeconds * 2, TimeUnit.SECONDS)
            .build()
    }

    suspend fun request(
        path: String,
        method: String = "GET",
        body: JsonElement? = null,
        auth: AuthSnapshot = snapshot(),
    ): JsonElement {
        val bytes =
            execute(
                path,
                method,
                body?.toString()?.toRequestBody("application/json".toMediaType()),
                auth,
            )
        return if (bytes.isEmpty()) JsonNull.INSTANCE
        else JsonParser.parseString(bytes.toString(Charsets.UTF_8))
    }

    internal suspend fun execute(
        path: String,
        method: String,
        body: RequestBody?,
        auth: AuthSnapshot,
    ): ByteArray {
        val s = session.value
        if (s != null && s.expiresAtEpochSeconds <= System.currentTimeMillis() / 1000) {
            clearIfCurrent(auth)
            throw ApiError(401, "unauthorized", "Tu sesión venció. Inicia sesión nuevamente")
        }
        if ((method !in listOf("GET", "HEAD", "OPTIONS") && !path.startsWith("auth/") || path.substringBefore('?').startsWith("global-roles")) &&
            s != null && s.login.user.system_role != "NONE") elevation.requireActive()
        check(current(auth)) { "La sesión o sucursal cambió. Actualiza la vista" }
        return withContext(Dispatchers.IO) {
            require(
                !path.startsWith('/') && !path.contains("://") && !path.split('/').contains("..")
            )
            val originalBody =
                body
                    ?: if (method in listOf("POST", "PUT", "PATCH"))
                        "{}".toRequestBody("application/json".toMediaType())
                    else null
            val textBody =
                originalBody
                    ?.takeIf { it.contentType()?.subtype == "json" }
                    ?.let { candidate ->
                        val buffer = okio.Buffer()
                        candidate.writeTo(buffer)
                        buffer.readUtf8()
                    }
            val idempotent =
                textBody?.let {
                    runCatching {
                            JsonParser.parseString(it)
                                .asJsonObject
                                .string("operation_id")
                                .isNotBlank()
                        }
                        .getOrDefault(false)
                } == true
            val payload =
                if (originalBody != null && !idempotent && path != "auth/login")
                    object : RequestBody() {
                        override fun contentType() = originalBody.contentType()

                        override fun contentLength() = originalBody.contentLength()

                        override fun isOneShot() = true

                        override fun writeTo(sink: okio.BufferedSink) = originalBody.writeTo(sink)
                    }
                else originalBody
            val req =
                Request.Builder()
                    .url(ServerAddress.api(auth.origin) + path)
                    .tag(AuthSnapshot::class.java, auth)
                    .method(method, payload)
                    .build()
            val client = if (originalBody is MultipartBody) uploadHttp else http
            client.newCall(req).execute().use { response ->
                val bytes = response.body?.bytes() ?: byteArrayOf()
                if (!response.isSuccessful) {
                    val error = runCatching {
                        JsonParser.parseString(bytes.toString(Charsets.UTF_8))
                            .asJsonObject
                            .get("error")?.takeIf { it.isJsonObject }?.asJsonObject
                    }.getOrNull()
                    if (error?.string("code") == "elevation_required") elevation.invalidate()
                    throw ApiError(
                        response.code,
                        error?.string("code").orEmpty(),
                        error?.string("message")?.takeIf(String::isNotBlank) ?: "El servidor respondió con un error HTTP ${response.code}",
                    )
                }
                check(current(auth)) { "La tienda o sesión cambió; actualiza la vista" }
                bytes
            }
        }

    }

    suspend fun products(query: String, offset: Int, forSale: Boolean = false, exactCode: String? = null): Pair<List<Product>, Long> {
        val origin = snapshot()
        val branch = requireNotNull(origin.storeId)
        val filters = mutableMapOf("q" to query, "limit" to "30", "offset" to offset.toString())
        if (exactCode != null) filters["exact_code"] = exactCode
        if (forSale) filters["for_sale"] = "true"
        val result = request("stores/$branch/products" + queryString(filters), auth = origin).asJsonObject
        val products = result.getAsJsonArray("items").map {
            val storeId = it.asJsonObject.string("store_id")
            check(storeId.isEmpty() || storeId == branch) { "El catálogo recibido pertenece a otra sucursal." }
            gson.fromJson(it, Product::class.java)
        }
        return products to result["total"].asLong
    }

    /** Persist the complete immutable request before attempting the network. */
    fun prepareCommand(
        path: String,
        method: String,
        body: JsonObject,
        idempotent: Boolean,
    ): PendingCommand {
        val key = commandScope().key("command_") + "_" + hash(path)
        local.read(key)?.let {
            return gson.fromJson(it, PendingCommand::class.java)
        }
        val payload = body.deepCopy()
        if (idempotent) payload.addProperty("operation_id", UUID.randomUUID().toString())
        return PendingCommand(method, path, payload.toString()).also {
            if (!payload.has("password") && !payload.has("new_password")) local.write(key, gson.toJson(it))
        }
    }

    fun pendingCommand(path: String): PendingCommand? =
        local.read(commandScope().key("command_") + "_" + hash(path))?.let {
            gson.fromJson(it, PendingCommand::class.java)
        }

    fun clearCommand(path: String) =
        local.write(commandScope().key("command_") + "_" + hash(path), null)

    private fun hash(path: String) =
        java.security.MessageDigest.getInstance("SHA-256").digest(path.toByteArray()).joinToString(
            ""
        ) {
            "%02x".format(it)
        }

    suspend fun send(command: PendingCommand) =
        request(command.path, command.method, JsonParser.parseString(command.body))
}

fun queryString(values: Map<String, String>): String =
    values
        .filterValues { it.isNotBlank() }
        .entries
        .joinToString("&", prefix = "?") {
            java.net.URLEncoder.encode(it.key, "UTF-8") +
                "=" +
                java.net.URLEncoder.encode(it.value, "UTF-8")
        }

fun JsonObject.string(key: String): String =
    get(key)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()

fun JsonObject.long(key: String): Long? = string(key).toLongOrNull()

internal fun parseSalesPage(data: JsonElement): Pair<List<JsonObject>, Long> {
    require(data.isJsonObject) { "La respuesta del historial no es válida" }
    val page = data.asJsonObject
    val sales = page.objectRows("items").filter { it.string("id").isNotBlank() }
    return sales to (page.long("total")?.takeIf { it >= 0 } ?: sales.size.toLong())
}

package com.example.sistema_tienda.erp

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal const val SETUP_ENDED = "Período inicial de 7 días finalizado. Todo ingreso de productos nuevos o stock debe registrarse desde Compras / Gastos."

internal data class ProductLookup(val barcode: String, val master: JsonObject?, val withinSetup: Boolean, val generated: Boolean = false) {
    val linked get() = master?.adminFlag("is_configured") == true
    val readOnlyBarcode get() = master != null
}

internal suspend fun ErpClient.lookupBarcode(value: String): ProductLookup {
    val barcode = value.trim()
    require(barcode.length in 3..64) { "Ingresa un código de 3 a 64 caracteres." }
    val result = request(storePath("products/lookup") + queryString(mapOf("barcode" to barcode))).asJsonObject
    val product = result.get("product")?.takeUnless { it.isJsonNull }?.asJsonObject
    require(product == null || product.string("barcode") == barcode) { "El producto recibido tiene otro código." }
    return ProductLookup(barcode, product, result.adminFlag("within_initial_setup"))
}

internal fun validEan(code: String): Boolean = code.length in listOf(8, 13) && code.all { it in '0'..'9' } &&
    code.reversed().mapIndexed { i, ch -> (ch - '0') * if (i % 2 == 0) 1 else 3 }.sum() % 10 == 0

internal fun canGenerate(purchase: Boolean, setup: Boolean?) = purchase || setup == true

internal suspend fun ErpClient.nextBarcode(purchase: Boolean, digits: Int = 13): String {
    require(digits == 8 || digits == 13)
    val route = if (purchase) "expenses" else "products"
    val barcode = request(storePath("$route/next-barcode") + if (digits == 13) "" else "?digits=$digits").asJsonObject.string("barcode")
    require(barcode.length == digits && validEan(barcode)) { "Código generado inválido." }
    return barcode
}

@Composable
internal fun initialSetupOpen(api: ErpClient): Boolean? {
    var allowed by remember { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(api.session.value?.activeStoreId) {
        try {
            val result = api.request(api.storePath("products/setup")).asJsonObject
            allowed = result.adminFlag("within_initial_setup")
            if (allowed == true) {
                val created = DateTimeParser.parse(result.string("created_at"))?.toInstant() ?: return@LaunchedEffect
                val server = DateTimeParser.parse(result.string("server_time"))?.toInstant() ?: return@LaunchedEffect
                val remaining = java.time.Duration.between(server, created.plusSeconds(604800)).toMillis()
                delay(remaining.coerceAtLeast(0L) + 1)
                allowed = false
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { allowed = null }
    }
    return allowed
}

@Composable
internal fun ProductIntakeScanner(api: ErpClient, platform: PlatformUi, allowed: Boolean, close: () -> Unit,
    found: (ProductLookup) -> Unit) {
    var manual by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun lookup(code: String?) {
        if (busy) return
        busy = true
        error = ""
        scope.launch {
            try {
                val product = api.lookupBarcode(code ?: api.nextBarcode(purchase = false))
                if (!product.withinSetup && !product.linked) error = SETUP_ENDED
                else found(product.copy(generated = code == null))
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = e.message ?: "No se pudo buscar el producto." }
            finally { busy = false }
        }
    }
    val generate: (() -> Unit)? = if (allowed) ({ lookup(null) }) else null
    if (busy || error.isNotEmpty()) {
        StoreDialog(onDismissRequest = close, title = { Text("Nuevo producto") }, text = {
            if (busy) LoadingRows(compact = true) else InlineMessage(error, true)
        }, confirmButton = {
            if (!busy) TextButton(onClick = { error = "" }) { Text("Reintentar") }
        }, dismissButton = { TextButton(onClick = close) { Text("Cancelar") } })
    } else if (platform.productScanner != null) {
        platform.productScanner.invoke({ lookup(it) }, close, generate)
    } else {
        StoreDialog(onDismissRequest = close, title = { Text("Escanear o ingresar código") }, text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(manual, { manual = it }, label = { Text("Código de barras") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth())
                if (generate != null) TextButton(onClick = generate) { Text("Generar código automático") }
            }
        }, confirmButton = { StoreButton(onClick = { lookup(manual) }, enabled = manual.isNotBlank()) { Text("Continuar") } },
            dismissButton = { TextButton(onClick = close) { Text("Cancelar") } })
    }
}

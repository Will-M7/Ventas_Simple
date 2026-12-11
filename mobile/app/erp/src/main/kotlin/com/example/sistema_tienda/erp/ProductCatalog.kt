package com.example.sistema_tienda.erp

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.*
import androidx.compose.ui.unit.dp
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
internal fun ProductCatalogScreen(api: ErpClient, platform: PlatformUi, changed: () -> Unit = {}) {
    var rows by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var query by remember { mutableStateOf("") }
    var search by remember { mutableStateOf("") }
    var offset by remember { mutableIntStateOf(0) }
    var total by remember { mutableLongStateOf(0) }
    var refresh by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf<JsonObject?>(null) }
    var editing by remember { mutableStateOf<JsonObject?>(null) }
    var labels by remember { mutableStateOf(false) }
    var creating by remember { mutableStateOf(false) }
    var action by remember { mutableStateOf<ActionSpec?>(null) }
    val permissions = api.session.value!!.checker
    LaunchedEffect(query) { delay(250); search = query.trim(); offset = 0 }
    LaunchedEffect(search, offset, refresh) {
        busy = true; error = ""
        try {
            val data = api.request(api.storePath("products") + queryString(mapOf("q" to search, "limit" to "30", "offset" to "$offset"))).asJsonObject
            rows = data.objectRows("items"); total = data.long("total") ?: rows.size.toLong()
            selected = selected?.let { prior -> rows.firstOrNull { it.string("id") == prior.string("id") } }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = administrationError(e, "No se pudo cargar el inventario. Inténtalo de nuevo.") }
        finally { busy = false }
    }
    if (labels) {
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = { labels = false }) { Text("Volver al catálogo") }
            Box(Modifier.weight(1f)) { BarcodeLabelsScreen(api, platform) }
        }
        return
    }
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (permissions.can("productos.crear")) Button(onClick = { creating = true }, modifier = Modifier.fillMaxWidth()) { Text("+ Nuevo producto") }
        if (permissions.can("productos.ver")) OutlinedButton(onClick = { labels = true }, modifier = Modifier.fillMaxWidth()) {
            WorkspaceIcon("barcodes")
            Spacer(Modifier.width(8.dp))
            Text("Generar códigos")
        }
        OutlinedTextField(query, { query = it }, label = { Text("Buscar nombre, marca o código") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        TextButton(enabled = !busy, onClick = { refresh++ }) { Text("Actualizar") }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (error.isNotBlank()) InlineMessage(error, true)
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (!busy && rows.isEmpty()) item { Text("No hay productos para esta búsqueda.") }
            itemsIndexed(rows, key = { index, row -> administrationItemKey("products", row.string("id"), index) }) { _, row ->
                OutlinedCard(Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(10.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(row.string("name").uppercase(), style = MaterialTheme.typography.titleSmall)
                            row.string("brand").takeIf { it.isNotBlank() }?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                            Text("${row.long("sale_price_cents")?.let { "S/ ${formatCents(it)}" } ?: "Precio sin configurar"} · Stock: ${row.long("stock") ?: 0}", style = MaterialTheme.typography.bodySmall)
                        }
                        TextButton(onClick = { selected = row }) { Text("Ver más") }
                    }
                }
            }
            item { Pager(offset, total, rows.size, busy, { offset = (offset - 30).coerceAtLeast(0) }, { offset += 30 }) }
        }
    }
    selected?.let { row -> AlertDialog(onDismissRequest = { selected = null }, title = { Text(row.string("name").uppercase()) }, text = {
        Column(Modifier.heightIn(max = 500.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            platform.image(api.gson.fromJson(row, Product::class.java))
            Text("Código de barras: ${row.string("barcode").ifBlank { "Sin código" }}")
            Text("Marca: ${row.string("brand").ifBlank { "Sin marca" }}")
            var categoryName by remember(row.string("category_id")) { mutableStateOf("Sin categoría") }
            LaunchedEffect(row.string("category_id")) {
                if (row.string("category_id").isNotBlank()) try {
                    categoryName = api.request("categories").asJsonObject.objectRows("items").firstOrNull { it.string("id") == row.string("category_id") }?.string("name") ?: "Categoría no disponible"
                } catch (e: CancellationException) { throw e } catch (_: Exception) { categoryName = "No se pudo consultar la categoría" }
            }
            Text("Categoría: $categoryName")
            Text("Código interno: ${row.string("internal_code").ifBlank { "Sin código" }}")
            Text("Precio de ingreso / costo: ${row.long("average_cost_cents")?.let { "S/ ${formatCents(it)}" } ?: "Sin configurar"}")
            Text(if (row.adminFlag("is_available_web")) "Disponible en la tienda web" else "Sin disponibilidad en la tienda web")
            Text(row.string("description"))
            Text("Stock: ${row.long("stock") ?: 0} · Mínimo: ${row.long("min_stock") ?: 0}")
            Text("Precio: S/ ${formatCents(row.long("sale_price_cents") ?: 0)}")
            if (permissions.can("productos.editar_global")) OutlinedButton(onClick = { editing = row; selected = null }) { Text("Editar producto") }
            if (permissions.can("inventario.ajustar")) OutlinedButton(onClick = {
                action = ActionSpec("Ajustar stock", api.storePath("inventory/adjust"), fields = listOf(
                    uuid("product_id", "Producto").copy(default = row.string("id")), integer("quantity_delta", "Cantidad a sumar (+) o retirar (−)"), text("notes", "Motivo del ajuste")), operation = true)
            }) { Text("Ajustar stock") }
        }
    }, confirmButton = { TextButton(onClick = { selected = null }) { Text("Cerrar") } }) }
    if (creating || editing != null) ProductDialog(api, platform, editing, { creating = false; editing = null }) { refresh++; changed() }
    action?.let { command -> key(command) { CommandDialog(api, command, { action = null }) { refresh++; changed() } } }
}

internal fun productPayload(name: String, barcode: String, brand: String, description: String, categoryId: String,
    purchase: String, sale: String, stock: String, minimum: String, web: Boolean, creating: Boolean, internalCode: String = ""): JsonObject {
    require(name.isNotBlank()) { "Ingresa el nombre del producto" }
    require(barcode.trim().length in 3..64) { "El código de barras es obligatorio y debe tener entre 3 y 64 caracteres" }
    require(internalCode.trim().length <= 64) { "El código admite hasta 64 caracteres" }
    val saleCents = requireNotNull(parseAmountToCents(sale)) { "Revisa el precio de venta" }; require(saleCents >= 0)
    val minimumStock = requireNotNull(minimum.toIntOrNull()) { "Revisa el stock mínimo" }; require(minimumStock >= 0)
    return JsonObject().apply {
        addProperty("name", name.trim().uppercase(java.util.Locale.ROOT)); addProperty("barcode", barcode.trim())
        addProperty("internal_code", internalCode.trim().takeIf(String::isNotEmpty))
        addProperty("brand", brand.takeIf { it.isNotBlank() }); addProperty("description", description.takeIf { it.isNotEmpty() })
        addProperty("category_id", categoryId.takeIf { it.isNotBlank() })
        if (creating) {
            val cost = requireNotNull(parseAmountToCents(purchase)) { "Revisa el precio de compra" }; require(cost >= 0)
            val count = requireNotNull(stock.toIntOrNull()) { "Revisa el stock inicial" }; require(count >= 0)
            Math.multiplyExact(cost, count.toLong())
            addProperty("purchase_price_cents", cost); addProperty("sale_price_cents", saleCents)
            addProperty("initial_stock", count); addProperty("min_stock", minimumStock); addProperty("is_available_web", web)
        }
    }
}

@Composable
internal fun ProductDialog(api: ErpClient, platform: PlatformUi, initial: JsonObject?, close: () -> Unit, saved: () -> Unit) {
    val creating = initial == null
    val path = if (creating) api.storePath("products/full") else "products/${initial.string("id")}"
    val restored = remember(path) { runCatching { api.pendingCommand(path) } }
    var pending by remember(path) { mutableStateOf(restored.getOrNull()) }
    val editorKey = remember(path) { api.scope().key("product_fields_") + "_" + if (creating) "new" else initial.string("id").replace('-', '_') }
    val firstRead = remember(path) { runCatching {
        val data = pending?.let { JsonParser.parseString(it.body).asJsonObject } ?: initial ?: JsonObject()
        data.deepCopy().apply {
            if (pending != null) api.local.read(editorKey)?.let { stored ->
                JsonParser.parseString(stored).asJsonObject.entrySet().forEach { (key, value) -> add(key, value) }
            }
        }
    } }
    val first = firstRead.getOrDefault(initial ?: JsonObject())
    var name by remember { mutableStateOf(first.string("name")) }
    var barcode by remember { mutableStateOf(first.string("barcode")) }
    var internalCode by remember { mutableStateOf(first.string("internal_code")) }
    var brand by remember { mutableStateOf(first.string("brand")) }
    var description by remember { mutableStateOf(first.string("description")) }
    var category by remember { mutableStateOf(first.string("category_id")) }
    var categories by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var newCategory by remember { mutableStateOf("") }
    var purchase by remember { mutableStateOf(formatCents(first.long("purchase_price_cents") ?: first.long("average_cost_cents") ?: 0)) }
    var sale by remember { mutableStateOf(formatCents(first.long("sale_price_cents") ?: 0)) }
    var stock by remember { mutableStateOf((first.long("initial_stock") ?: 0).toString()) }
    var minimum by remember { mutableStateOf((first.long("min_stock") ?: 0).toString()) }
    var web by remember { mutableStateOf(!first.has("is_available_web") || first.adminFlag("is_available_web")) }
    val photoKey = remember(path) { api.scope().key("product_photo_") + "_" + if (creating) "new" else initial.string("id").replace('-', '_') }
    val recoveredPhoto = remember(path) { runCatching { api.local.read(photoKey)?.let { api.gson.fromJson(it, PendingExpense::class.java).attachment() } } }
    var photo by remember { mutableStateOf(recoveredPhoto.getOrNull()) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var camera by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val editable = !busy && pending == null
    fun choosePhoto(bytes: ByteArray, mime: String) { runCatching {
        Attachment(bytes, mime).validated().also {
            api.local.write(photoKey, api.gson.toJson(PendingExpense("{}", Base64.getEncoder().encodeToString(it.bytes), it.mime)))
        }
    }.onSuccess { photo = it; message = "" }.onFailure { message = it.message.orEmpty() } }
    LaunchedEffect(Unit) {
        try { categories = api.request("categories").asJsonObject.objectRows("items") }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { message = "No se pudieron cargar las categorías. Puedes guardar sin categoría o volver a intentarlo." }
    }
    val hid = remember { HidScannerAccumulator() }
    var beforeScan by remember { mutableStateOf<List<String>>(emptyList()) }
    var swallowEnter by remember { mutableStateOf(false) }
    val hidModifier = Modifier.onPreviewKeyEvent { event ->
        val enter = event.key == Key.Enter || event.key == Key.NumPadEnter
        if (enter && event.type == KeyEventType.KeyUp && swallowEnter) { swallowEnter = false; return@onPreviewKeyEvent true }
        if (!editable || camera || event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
        if (event.isCtrlPressed || event.isMetaPressed || event.isAltPressed) { hid.reset(); return@onPreviewKeyEvent false }
        val now = System.nanoTime() / 1_000_000
        if (enter) {
            val code = hid.finish(now)
            if (code != null) {
                if (beforeScan.size == 9) {
                    name = beforeScan[0]; brand = beforeScan[1]; description = beforeScan[2]; newCategory = beforeScan[3]
                    purchase = beforeScan[4]; sale = beforeScan[5]; stock = beforeScan[6]; minimum = beforeScan[7]; internalCode = beforeScan[8]
                }
                barcode = code; swallowEnter = true; true
            } else false
        } else {
            val char = event.utf16CodePoint
            if (char >= 32 && char != 127) {
                if (hid.startsNewFrame(now)) beforeScan = listOf(name, brand, description, newCategory, purchase, sale, stock, minimum, internalCode)
                hid.input(char, now)
            } else hid.reset()
            false
        }
    }
    val formValid = runCatching { productPayload(name, barcode, brand, description, category, purchase, sale, stock, minimum, web, creating, internalCode) }.isSuccess
    AlertDialog(onDismissRequest = { if (!busy && !camera) close() }, title = { Text(if (creating) "Nuevo producto" else "Editar producto") }, text = {
        Column(Modifier.fillMaxWidth().then(hidModifier).heightIn(max = 590.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (pending != null) InlineMessage("Hay un registro pendiente. Reintentaremos con los mismos datos para conservar su stock.")
            OutlinedTextField(name, { name = it.uppercase(java.util.Locale.ROOT) }, label = { Text("Nombre del producto *") }, enabled = editable, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(internalCode, { internalCode = it }, label = { Text("Código") }, enabled = editable, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(barcode, { barcode = it.trimEnd('\n', '\r') }, label = { Text("Código de barras *") }, supportingText = { Text("Obligatorio · mínimo 3 caracteres. Puedes usar tu lector.") }, singleLine = true, enabled = editable, modifier = Modifier.fillMaxWidth())
            if (editable) platform.scanner({ barcode = it }, { camera = it })
            OutlinedTextField(brand, { brand = it }, label = { Text("Marca · opcional") }, enabled = editable, modifier = Modifier.fillMaxWidth())
            LabeledChoice("Categoría", category, listOf("" to "Sin categoría") + categories.map { it.string("id") to it.string("name") }, editable) { category = it }
            OutlinedTextField(newCategory, { newCategory = it }, label = { Text("Nueva categoría · opcional") }, supportingText = { Text("Se creará al guardar el producto") }, enabled = editable, modifier = Modifier.fillMaxWidth())
            if (creating) OutlinedTextField(purchase, { purchase = it }, label = { Text("Precio de compra / ingreso (S/)") }, enabled = editable, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(sale, { sale = it }, label = { Text("Precio de venta (S/)") }, enabled = editable, singleLine = true, modifier = Modifier.fillMaxWidth())
            if (creating) OutlinedTextField(stock, { stock = it }, label = { Text("Stock inicial") }, enabled = editable, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(minimum, { minimum = it }, label = { Text("Stock mínimo") }, enabled = editable, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(description, { description = it }, label = { Text("Descripción · opcional") }, enabled = editable, modifier = Modifier.fillMaxWidth())
            Row { Switch(web, { web = it }, enabled = editable); Text("Disponible en la tienda web", Modifier.padding(12.dp)) }
            Text("Foto del producto · opcional, máximo 5 MB")
            if (!busy) platform.productPhotoPicker?.invoke(::choosePhoto) ?: platform.imagePicker(::choosePhoto)
            photo?.let {
                Text("Imagen seleccionada · ${it.bytes.size / 1024} KB")
                TextButton(enabled = !busy, onClick = { runCatching { api.local.write(photoKey, null); photo = null }.onFailure { message = "No se pudo quitar la imagen. Inténtalo nuevamente." } }) { Text("Quitar imagen") }
            }
            if (message.isNotBlank()) InlineMessage(message, true)
            if (restored.isFailure || recoveredPhoto.isFailure || firstRead.isFailure) InlineMessage("No se pudo recuperar la solicitud guardada. Revisa el catálogo antes de registrar otro producto.", true)
        }
    }, confirmButton = { Button(enabled = !busy && !camera && restored.isSuccess && recoveredPhoto.isSuccess && firstRead.isSuccess && (pending != null || formValid), onClick = { scope.launch {
        busy = true; message = ""
        val retrying = pending != null
        var productConfirmed = false
        try {
            if (pending == null) {
                if (newCategory.isNotBlank()) {
                    val fresh = api.request("categories").asJsonObject.objectRows("items")
                    category = fresh.firstOrNull { it.string("name").equals(newCategory.trim(), true) }?.string("id")
                        ?: api.request("categories", "POST", api.gson.toJsonTree(mapOf("name" to newCategory.trim()))).asJsonObject.string("id")
                }
                photo?.let { api.local.write(photoKey, api.gson.toJson(PendingExpense("{}", Base64.getEncoder().encodeToString(it.bytes), it.mime))) }
                api.local.write(editorKey, api.gson.toJson(mapOf("sale_price_cents" to requireNotNull(parseAmountToCents(sale)), "min_stock" to minimum.toInt(), "is_available_web" to web)))
                pending = api.prepareCommand(path, if (creating) "POST" else "PATCH", productPayload(name, barcode, brand, description, category, purchase, sale, stock, minimum, web, creating, internalCode), creating)
            }
            val result = api.send(requireNotNull(pending)).asJsonObject
            productConfirmed = true
            val id = if (creating) result.string("id") else initial.string("id")
            if (!creating && api.session.value!!.checker.can("tienda.gestionar_precios")) api.request(api.storePath("products/$id"), "PATCH", api.gson.toJsonTree(mapOf(
                "sale_price_cents" to requireNotNull(parseAmountToCents(sale)), "min_stock" to minimum.toInt(), "is_available_web" to web)))
            photo?.let { api.uploadImage(id, it.bytes, it.mime) }
            api.clearCommand(path); api.local.write(photoKey, null); api.local.write(editorKey, null); pending = null
            saved(); close()
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            message = if (e is ApiError) e.message.orEmpty() else administrationError(e, "No se pudo completar el producto. Reintenta el mismo registro.")
            if (!retrying && !productConfirmed && e is ApiError && e.status in listOf(400, 403, 422)) runCatching { api.clearCommand(path) }.onSuccess { pending = null }
        } finally { busy = false }
    } }) { Text(if (busy) "Guardando…" else if (pending != null) "Reintentar registro" else "Guardar producto") } },
        dismissButton = { TextButton(enabled = !busy && !camera, onClick = close) { Text("Cerrar") } })
}

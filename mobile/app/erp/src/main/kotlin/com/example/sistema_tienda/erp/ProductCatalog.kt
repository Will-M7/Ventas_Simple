package com.example.sistema_tienda.erp

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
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
    var saved by remember { mutableStateOf(false) }
    LaunchedEffect(saved) { if (saved) { delay(2400); saved = false } }
    var groups by remember { mutableStateOf(false) }
    var exporting by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var scanning by remember { mutableStateOf(false) }
    var intake by remember { mutableStateOf<ProductLookup?>(null) }
    val setup = initialSetupOpen(api)
    val fullPath = api.storePath("products/full")
    var recovering by remember { mutableStateOf(runCatching { api.pendingCommand(fullPath) != null }.getOrDefault(false)) }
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
    if (groups) {
        GroupManager(api, platform) { groups = false; refresh++ }
        return
    }
    if (exporting) ExportDialog(api, platform, query.trim()) { exporting = false }
    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        item("catalog-controls") {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (permissions.can("productos.crear")) {
                    if (setup == false) InlineMessage(SETUP_ENDED)
                    StoreButton(onClick = { scanning = true }, modifier = Modifier.fillMaxWidth()) {
                        Text(if (recovering) "Reintentar registro" else "Nuevo producto")
                    }
                    OutlinedButton(enabled = canGenerate(false, setup) && !busy && !recovering, onClick = {
                        busy = true
                        scope.launch {
                            try { intake = ProductLookup(api.nextBarcode(false), null, true, generated = true) }
                            catch (e: CancellationException) { throw e }
                            catch (e: Exception) { error = e.message ?: "No se pudo generar el código" }
                            finally { busy = false }
                        }
                    }, modifier = Modifier.fillMaxWidth()) { WorkspaceIcon("barcodes"); Text("  Código y producto") }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (permissions.can("productos.ver"))
                        OutlinedButton(onClick = { groups = true }, modifier = Modifier.weight(1f)) { Text("Categorías y Marcas") }
                    OutlinedButton(onClick = { exporting = true }) { Text("Exportar") }
                }
                OutlinedTextField(query, { query = it }, label = { Text("Nombre, código, categoría o marca") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                TextButton(enabled = !busy, onClick = { refresh++ }) { Text("Actualizar") }
                if (saved) StateLabel("Producto guardado", success = true)
                if (busy) LoadingRows(compact = rows.isNotEmpty())
                if (error.isNotBlank()) InlineMessage(error, true)
            }
        }
        if (!busy && rows.isEmpty()) item { Text("No hay productos para esta búsqueda.") }
        itemsIndexed(rows, key = { index, row -> administrationItemKey("products", row.string("id"), index) }) { index, row ->
            OutlinedCard(Modifier.fillMaxWidth().enter(index)) {
                Row(Modifier.padding(10.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(row.string("name").uppercase(), style = MaterialTheme.typography.titleSmall)
                        if (row.adminFlag("is_configured") && row.adminFlag("is_active") &&
                            lowStock(api.gson.fromJson(row, Product::class.java))) {
                            StateLabel("Stock bajo", warning = true)
                        }
                        row.string("brand").takeIf { it.isNotBlank() }?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                        Text("${row.long("sale_price_cents")?.let { "S/ ${formatCents(it)}" } ?: "Precio sin configurar"} · Stock: ${row.long("stock") ?: 0}", style = MaterialTheme.typography.bodySmall)
                    }
                    TextButton(enabled = !busy, onClick = { selected = row }) { Text("Ver más") }
                }
            }
        }
        item { Pager(offset, total, rows.size, busy, { offset = (offset - 30).coerceAtLeast(0) }, { offset += 30 }) }
    }
    selected?.let { row -> StoreDialog(onDismissRequest = { selected = null }, title = { Text(row.string("name").uppercase()) }, text = {
        Column(Modifier.heightIn(max = 500.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            platform.image(api.gson.fromJson(row, Product::class.java))
            ProductBarcodeDetails(row.string("name"), row.string("barcode"), row.long("sale_price_cents") ?: 0, platform)
            Text("Marca: ${row.string("brand").ifBlank { "Sin marca" }}")
            Text("Categoría: ${row.string("category_name").ifBlank { "Sin categoría" }}")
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
    if (scanning && !recovering) ProductIntakeScanner(api, platform, setup == true, { scanning = false }) {
        scanning = false
        if (it.linked) editing = it.master else intake = it
    }
    if (intake != null || editing != null || scanning && recovering) {
        val close = {
            scanning = false
            intake = null
            editing = null
            recovering = runCatching { api.pendingCommand(fullPath) != null }.getOrDefault(false)
        }
        ProductDialog(api, platform, editing, intake, setup, close) { saved = true; refresh++; changed() }
    }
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
internal fun ProductDialog(api: ErpClient, platform: PlatformUi, initial: JsonObject?, intake: ProductLookup?, setup: Boolean?, close: () -> Unit, purchaseLine: ((ExpenseLineInput) -> Unit)? = null, saved: () -> Unit) {
    val creating = initial == null
    val buying = purchaseLine != null
    val path = if (creating) api.storePath("products/full") else "products/${initial.string("id")}"
    val restored = remember(path) { runCatching { if (buying) null else api.pendingCommand(path) } }
    var pending by remember(path) { mutableStateOf(restored.getOrNull()) }
    val editorKey = remember(path) { api.scope().key("product_fields_") + "_" + if (creating) "new" else initial.string("id").replace('-', '_') }
    val firstRead = remember(path) { runCatching {
        val data = pending?.let { JsonParser.parseString(it.body).asJsonObject } ?: initial ?: intake?.master ?: JsonObject()
        data.deepCopy().apply {
            if (pending != null) api.local.read(editorKey)?.let { stored ->
                JsonParser.parseString(stored).asJsonObject.entrySet().forEach { (key, value) -> add(key, value) }
            }
        }
    } }
    val first = firstRead.getOrDefault(initial ?: JsonObject())
    var name by remember { mutableStateOf(first.string("name")) }
    var barcode by remember { mutableStateOf(first.string("barcode").ifBlank { intake?.barcode.orEmpty() }) }
    val lockedBarcode = intake?.generated == true || intake?.readOnlyBarcode == true || initial != null && barcode.isNotBlank()
    val expired = creating && !buying && setup == false && pending == null
    var internalCode by remember { mutableStateOf(first.string("internal_code")) }
    var brand by remember { mutableStateOf(first.string("brand_id")) }
    var description by remember { mutableStateOf(first.string("description")) }
    var category by remember { mutableStateOf(first.string("category_id")) }
    var categories by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var brands by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var aliases by remember { mutableStateOf(first.stringRows("search_aliases")) }
    var purchase by remember { mutableStateOf(formatCents(first.long("purchase_price_cents") ?: first.long("average_cost_cents") ?: 0)) }
    var sale by remember { mutableStateOf(formatCents(first.long("sale_price_cents") ?: 0)) }
    var stock by remember { mutableStateOf((first.long("initial_stock") ?: if (buying) 1 else 0).toString()) }
    var minimum by remember { mutableStateOf((first.long("min_stock") ?: 0).toString()) }
    var web by remember { mutableStateOf(first.adminFlag("is_available_web", true)) }
    val photoKey = remember(path) { api.scope().key("product_photo_") + "_" + if (creating) "new" else initial.string("id").replace('-', '_') }
    val recoveredPhoto = remember(path) { runCatching { if (pending == null) null else api.local.read(photoKey)?.let { api.gson.fromJson(it, PendingExpense::class.java).attachment() } } }
    var photo by remember { mutableStateOf(recoveredPhoto.getOrNull()) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val editable = !busy && pending == null && !expired
    fun choosePhoto(bytes: ByteArray, mime: String) { runCatching {
        Attachment(bytes, mime).validated()
    }.onSuccess { photo = it; message = "" }.onFailure { message = it.message.orEmpty() } }
    LaunchedEffect(Unit) {
        try {
            categories = api.request("categories").asJsonObject.objectRows("items").filter { it.adminFlag("is_active", true) }
            brands = api.request("brands").asJsonObject.objectRows("items")
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { message = "No se pudieron cargar las categorías y marcas." }
    }
    val formValid = runCatching {
        productPayload(name, barcode, "", description, category, purchase, sale, stock, minimum, web, creating, internalCode)
        require(!buying || stock.toInt() > 0)
        normalizedAliases(aliases, name)
    }.isSuccess
    StoreDialog(onDismissRequest = { if (!busy) close() }, title = { Text(if (creating) "Nuevo producto" else "Editar producto") }, text = {
        Column(Modifier.fillMaxWidth().heightIn(max = 590.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (expired) InlineMessage(SETUP_ENDED)
            if (pending != null) InlineMessage("Hay un registro pendiente. Reintentaremos con los mismos datos para conservar su stock.")
            OutlinedTextField(name, { name = it.uppercase(java.util.Locale.ROOT) }, label = { Text("Nombre del producto *") }, enabled = editable, modifier = Modifier.fillMaxWidth())
            AliasFields(aliases, editable) { aliases = it }
            if (!buying) OutlinedTextField(internalCode, { internalCode = it }, label = { Text("Código") }, enabled = editable, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(barcode, { barcode = it.trim() }, label = { Text("Código de barras *") }, readOnly = lockedBarcode, singleLine = true, enabled = editable, modifier = Modifier.fillMaxWidth())
            if (intake?.generated == true && pending == null) {
                var digits by remember { mutableIntStateOf(barcode.length) }
                fun regenerate(length: Int) {
                    busy = true
                    scope.launch {
                        try { barcode = api.nextBarcode(buying, length); digits = length; message = "" }
                        catch (e: CancellationException) { throw e }
                        catch (e: Exception) { message = e.message ?: "No se pudo generar el código" }
                        finally { busy = false }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(13, 8).forEach { n -> FilterChip(digits == n, { regenerate(n) }, enabled = editable, label = { Text("EAN-$n") }) }
                    TextButton(enabled = editable, onClick = { regenerate(digits) }) { Text("Regenerar") }
                }
            }
            GroupChoice(api, platform, "Categoría", category, categories, editable) { category = it }
            GroupChoice(api, platform, "Marca", brand, brands, editable) { brand = it }
            if (creating && !expired) OutlinedTextField(purchase, { purchase = it }, label = { Text("Precio de compra / ingreso (S/)") }, enabled = editable, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(sale, { sale = it }, label = { Text("Precio de venta (S/)") }, enabled = editable, singleLine = true, modifier = Modifier.fillMaxWidth())
            if (creating && !expired) OutlinedTextField(stock, { stock = it }, label = { Text(if (buying) "Cantidad recibida" else "Stock inicial") }, enabled = editable, singleLine = true, modifier = Modifier.fillMaxWidth())
            if (!buying) OutlinedTextField(minimum, { minimum = it }, label = { Text("Stock mínimo") }, enabled = editable, singleLine = true, modifier = Modifier.fillMaxWidth())
            if (!buying) OutlinedTextField(description, { description = it }, label = { Text("Descripción · opcional") }, enabled = editable, modifier = Modifier.fillMaxWidth())
            if (!buying) Row { Switch(web, { web = it }, enabled = editable); Text("Disponible en la tienda web", Modifier.padding(12.dp)) }
            if (first.string("image_path").isNotBlank()) platform.image(api.gson.fromJson(first, Product::class.java))
            Text("Foto del producto · opcional, máximo 5 MB")
            if (!busy) platform.productPhotoPicker?.invoke(::choosePhoto) ?: platform.imagePicker(::choosePhoto)
            photo?.let {
                Text("Imagen seleccionada · ${it.bytes.size / 1024} KB")
                TextButton(enabled = !busy, onClick = { runCatching { if (!buying) api.local.write(photoKey, null); photo = null }.onFailure { message = "No se pudo quitar la imagen. Inténtalo nuevamente." } }) { Text("Quitar imagen") }
            }
            if (message.isNotBlank()) InlineMessage(message, true)
            if (restored.isFailure || recoveredPhoto.isFailure || firstRead.isFailure) InlineMessage("No se pudo recuperar la solicitud guardada. Revisa el catálogo antes de registrar otro producto.", true)
        }
    }, confirmButton = { StoreButton(busy = busy, enabled = !busy && !expired && restored.isSuccess && recoveredPhoto.isSuccess && firstRead.isSuccess && (pending != null || formValid), onClick = { scope.launch {
        busy = true; message = ""
        val retrying = pending != null
        var productConfirmed = false
        try {
            if (pending == null) {
                val clean = normalizedAliases(aliases, name)
                if (purchaseLine != null) {
                    purchaseLine(ExpenseLineInput("new:$barcode", stock, purchase, name.trim().uppercase(), sale, barcode, category,
                        photo?.let { Base64.getEncoder().encodeToString(it.bytes) }, brandId = brand, aliases = clean))
                    close()
                    return@launch
                }
                api.local.write(photoKey, photo?.let { api.gson.toJson(PendingExpense("{}", Base64.getEncoder().encodeToString(it.bytes), it.mime)) })
                api.local.write(editorKey, api.gson.toJson(mapOf("sale_price_cents" to requireNotNull(parseAmountToCents(sale)), "min_stock" to minimum.toInt(), "is_available_web" to web)))
                val body = productPayload(name, barcode, "", description, category, purchase, sale, stock, minimum, web, creating, internalCode)
                body.remove("brand")
                body.addProperty("brand_id", brand.ifBlank { null })
                body.add("search_aliases", api.gson.toJsonTree(clean))
                intake?.master?.let { body.addProperty("master_product_id", it.string("id")) }
                pending = api.prepareCommand(path, if (creating) "POST" else "PATCH", body, creating)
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
            if (!productConfirmed && e is ApiError && ((!retrying && e.status in listOf(400, 403, 409, 422)) || e.code == "initial_setup_ended")) runCatching { api.clearCommand(path) }.onSuccess { pending = null }
        } finally { busy = false }
    } }) { Text(if (busy) "Guardando…" else if (pending != null) "Reintentar registro" else if (buying) "Agregar a la compra" else "Guardar producto") } },
        dismissButton = { TextButton(enabled = !busy, onClick = close) { Text("Cerrar") } })
}

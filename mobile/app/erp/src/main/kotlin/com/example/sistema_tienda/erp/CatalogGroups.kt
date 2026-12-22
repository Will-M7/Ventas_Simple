package com.example.sistema_tienda.erp

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.unit.dp
import com.google.gson.JsonObject
import kotlinx.coroutines.*

internal fun normalizedAliases(values: List<String>, name: String): List<String> =
    values.map { it.trim().uppercase() }.filter { it.isNotEmpty() && it != name.trim().uppercase() }
        .distinct().also { require(it.all { alias -> alias.length <= 200 }) }

@Composable
internal fun AliasFields(values: List<String>, enabled: Boolean, update: (List<String>) -> Unit) {
    values.forEachIndexed { index, alias ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(alias, { value -> update(values.toMutableList().apply { this[index] = value.take(200).uppercase() }) },
                enabled = enabled, singleLine = true, modifier = Modifier.weight(1f), label = { Text("Otro nombre") })
            TextButton(enabled = enabled, onClick = { update(values.toMutableList().apply { removeAt(index) }) }) { Text("Quitar") }
        }
    }
    TextButton(enabled = enabled, onClick = { update(values + "") }) { Text("+ Agregar otro nombre") }
    Text("Solo se usan para encontrar el producto más rápido al buscar; no se muestran en la tienda web.",
        style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun Logo(api: ErpClient, platform: PlatformUi, row: JsonObject?, photo: Attachment? = null, large: Boolean = false) {
    val path = row?.string("logo_url").orEmpty()
    if (path.isBlank() && photo == null) return
    val bitmap by produceState<ImageBitmap?>(null, path, photo) {
        value = null
        try {
            value = withContext(Dispatchers.IO) { platform.decodeLogo(photo?.bytes ?: api.logoBytes(path)) }
        } catch (e: CancellationException) { throw e } catch (_: Exception) { value = null }
    }
    bitmap?.let {
        Surface(shape = MaterialTheme.shapes.small, color = androidx.compose.ui.graphics.Color.White) {
            Image(it, "Logo de marca", Modifier.size(if (large) 80.dp else 32.dp).padding(2.dp))
        }
        Spacer(Modifier.width(6.dp))
    }
}

@Composable
internal fun GroupChoice(api: ErpClient, platform: PlatformUi, label: String, id: String, rows: List<JsonObject>,
    enabled: Boolean, select: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val current = rows.find { it.string("id") == id }
    val empty = "Sin " + label.lowercase()
    Box {
        OutlinedButton(enabled = enabled, onClick = { expanded = true }, modifier = Modifier.fillMaxWidth()) {
            Logo(api, platform, current)
            Text(label + " · " + (current?.string("name") ?: empty), Modifier.weight(1f))
            Text("▾")
        }
        DropdownMenu(expanded, { expanded = false }, modifier = Modifier.heightIn(max = 320.dp)) {
            DropdownMenuItem(text = { Text(empty) }, onClick = { select(""); expanded = false })
            rows.forEach { row ->
                DropdownMenuItem(text = { Text(row.string("name")) }, leadingIcon = { Logo(api, platform, row) },
                    onClick = { select(row.string("id")); expanded = false })
            }
        }
    }
}

@Composable
internal fun GroupManager(api: ErpClient, platform: PlatformUi, back: () -> Unit) {
    var brand by remember { mutableStateOf(false) }
    val path = if (brand) "brands" else "categories"
    val label = if (brand) "marca" else "categoría"
    val canEdit = api.session.value!!.checker.can("productos.editar_global")
    var rows by remember(path) { mutableStateOf(emptyList<JsonObject>()) }
    var editing by remember { mutableStateOf<JsonObject?>(null) }
    var deleting by remember { mutableStateOf<JsonObject?>(null) }
    var selected by remember { mutableStateOf<JsonObject?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    fun runAction(action: suspend () -> Unit) {
        busy = true
        error = ""
        scope.launch {
            try { action(); refresh++ }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = administrationError(e, "No se pudo guardar el cambio.") }
            finally { busy = false }
        }
    }
    var loading by remember(path) { mutableStateOf(true) }
    LaunchedEffect(path, refresh) {
        loading = true
        error = ""
        try { rows = api.request(path).asJsonObject.objectRows("items") }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = administrationError(e, "Error al cargar los datos.") }
        finally { loading = false }
    }
    selected?.let { row ->
        Membership(api, path, row, canEdit) { selected = null }
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = back) { Text("‹  Productos y Stock") }
        Text("Categorías y Marcas", style = MaterialTheme.typography.titleLarge)
        StoreTabs(listOf(false to "Categorías", true to "Marcas"), brand) { brand = it }
        if (api.session.value!!.checker.can("productos.crear"))
            StoreButton(onClick = { editing = JsonObject() }) { Text("Crear $label") }
        if (error.isNotBlank()) InlineMessage(error, true)
        if (loading) LoadingRows(compact = rows.isNotEmpty())
        LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            itemsIndexed(rows, key = { _, item -> item.string("id") }) { index, row ->
                OutlinedCard(Modifier.fillMaxWidth().enter(index)) {
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Logo(api, platform, row)
                        Text(row.string("name"), style = MaterialTheme.typography.titleMedium)
                    }
                    Row {
                        TextButton(onClick = { selected = row }) { Text("Productos") }
                        if (canEdit) {
                            TextButton(onClick = { editing = row }) { Text("Editar") }
                            TextButton(onClick = { deleting = row }) { Text("Eliminar") }
                        }
                    }
                }
            }
        }
    }
    deleting?.let { row ->
        StoreDialog(onDismissRequest = { if (!busy) deleting = null }, title = { Text("Eliminar " + row.string("name")) },
            text = { Column {
                Text("Se desvinculará de los productos de todas las sucursales. Los productos conservarán sus existencias.")
                if (error.isNotBlank()) InlineMessage(error, true)
            } }, confirmButton = { StoreButton(enabled = !busy, onClick = { runAction {
                api.request(path + "/" + row.string("id"), "DELETE"); deleting = null
            } }) { Text("Eliminar") } }, dismissButton = { TextButton(enabled = !busy, onClick = { deleting = null }) { Text("Cancelar") } })
    }
    editing?.let { row ->
        var id by remember { mutableStateOf(row.string("id")) }
        var name by remember { mutableStateOf(row.string("name")) }
        var photo by remember { mutableStateOf<Attachment?>(null) }
        var remove by remember { mutableStateOf(false) }
        StoreDialog(onDismissRequest = { if (!busy) editing = null }, title = { Text((if (id.isBlank()) "Crear " else "Editar ") + label) },
            text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it.take(120) }, enabled = !busy, label = { Text("Nombre") }, singleLine = true)
                if (brand && canEdit) {
                    if (!remove) Logo(api, platform, row, photo, true)
                    if (!busy) {
                        Text("Logo de marca · opcional")
                        (platform.productPhotoPicker ?: platform.imagePicker) { bytes, mime ->
                            runCatching { Attachment(bytes, mime).validated() }.onSuccess { photo = it; remove = false }
                                .onFailure { error = it.message.orEmpty() }
                        }
                        if (!remove && (photo != null || row.string("logo_url").isNotBlank()))
                            TextButton(onClick = { photo = null; remove = true }) { Text("Quitar logo") }
                    }
                }
                if (error.isNotBlank()) InlineMessage(error, true)
            } }, confirmButton = { StoreButton(busy = busy, enabled = !busy && name.isNotBlank(), onClick = { runAction {
                val body = api.gson.toJsonTree(mapOf("name" to name.trim()))
                if (id.isBlank()) id = api.request(path, "POST", body).asJsonObject.string("id")
                else api.request("$path/$id", "PATCH", body)
                if (remove && row.string("logo_url").isNotBlank()) api.request("brands/$id/logo", "DELETE")
                photo?.let { api.uploadImage(id, it.bytes, it.mime, brand = true) }
                editing = null
            } }) { Text("Guardar") } }, dismissButton = { TextButton(enabled = !busy, onClick = { editing = null; refresh++ }) { Text("Cerrar") } })
    }
}

@Composable
private fun Membership(api: ErpClient, path: String, group: JsonObject, editable: Boolean, back: () -> Unit) {
    var query by remember { mutableStateOf("") }
    var onlyIncluded by remember { mutableStateOf(true) }
    var rows by remember { mutableStateOf(emptyList<JsonObject>()) }
    var offset by remember { mutableIntStateOf(0) }
    var total by remember { mutableLongStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var refresh by remember { mutableIntStateOf(0) }
    val selected = remember { mutableStateMapOf<String, Boolean>() }
    val id = group.string("id")
    val scope = rememberCoroutineScope()
    LaunchedEffect(query, onlyIncluded, offset, refresh) {
        busy = true
        try {
            delay(200)
            val params = mapOf("q" to query.trim(), "limit" to "30", "offset" to offset.toString(),
                (if (path == "brands") "brand_id" else "category_id") to id, "exclude_group" to (!onlyIncluded).toString())
            val data = api.request(api.storePath("products") + queryString(params)).asJsonObject
            rows = data.objectRows("items")
            total = data.long("total") ?: 0
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { message = administrationError(e, "Error al cargar productos.") }
        finally { busy = false }
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        TextButton(enabled = !busy, onClick = back) { Text("‹  Categorías y Marcas") }
        Text(group.string("name"), style = MaterialTheme.typography.titleLarge)
        Text("Los cambios se aplican al producto maestro en todas las sucursales.", style = MaterialTheme.typography.bodySmall)
        if (editable) StoreTabs(listOf(true to "Incluidos", false to "Por incluir"), onlyIncluded, !busy) { value ->
            onlyIncluded = value; offset = 0; selected.clear(); message = ""
        }
        OutlinedTextField(query, { query = it; offset = 0 }, label = { Text("Buscar productos") }, singleLine = true)
        if (message.isNotBlank()) InlineMessage(message, true)
        if (selected.isNotEmpty()) StoreButton(enabled = !busy, onClick = {
            busy = true
            scope.launch {
                try {
                    api.request("$path/$id/products", "PATCH", api.gson.toJsonTree(mapOf("product_ids" to selected.keys.toList(), "assign" to !onlyIncluded)))
                    selected.clear(); offset = 0; refresh++; message = ""
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { message = administrationError(e, "No se pudieron actualizar los productos.") }
                finally { busy = false }
            }
        }) { Text((if (onlyIncluded) "Quitar" else "Incluir") + " (" + selected.size + ")") }
        if (busy) LoadingRows(compact = true)
        LazyColumn(Modifier.weight(1f)) {
            itemsIndexed(rows, key = { _, item -> item.string("id") }) { index, product ->
                val key = product.string("id")
                Row(Modifier.enter(index), verticalAlignment = Alignment.CenterVertically) {
                    if (editable) Checkbox(selected[key] == true, { if (it) selected[key] = true else selected.remove(key) }, enabled = !busy)
                    Text(product.string("name"))
                }
            }
            item { Pager(offset, total, rows.size, busy, { offset -= 30 }, { offset += 30 }) }
        }
    }
}

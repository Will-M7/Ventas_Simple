package com.example.sistema_tienda.erp

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.google.gson.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.util.UUID

enum class InputType { TEXT, MONEY, INTEGER, UUID, BOOL, PASSWORD }
data class Field(
    val key: String, val label: String, val type: InputType = InputType.TEXT,
    val optional: Boolean = false, val options: List<String> = emptyList(),
    val default: String = "", val nullable: Boolean = false
)
data class ActionSpec(
    val title: String, val path: String, val method: String = "POST", val fields: List<Field> = emptyList(),
    val initial: JsonObject = JsonObject(), val operation: Boolean = false,
    val kind: String = "", val warning: String? = null,
    val after: ((JsonElement) -> Unit)? = null
) {
    val replaySafe get() = operation || method in listOf("PUT", "PATCH", "DELETE") || kind == "status" || kind == "void"
}
fun text(key: String, label: String, optional: Boolean = false) = Field(key, label, optional = optional)
fun money(key: String, label: String, optional: Boolean = false) = Field(key, "$label (S/)", InputType.MONEY, optional)
fun uuid(key: String, label: String, optional: Boolean = false, nullable: Boolean = false) = Field(key, label, InputType.UUID, optional, nullable = nullable)
fun bool(key: String, label: String, default: Boolean = true) = Field(key, label, InputType.BOOL, default = default.toString())
fun integer(key: String, label: String, default: String = "") = Field(key, label, InputType.INTEGER, default = default)
fun choice(key: String, label: String, options: List<String>, optional: Boolean = false) = Field(key, label, optional = optional, options = options, default = if (optional) "" else options.first())
val frequencies = listOf("DIARIO", "SEMANAL", "QUINCENAL", "MENSUAL")
val payments = PaymentMethod.entries.map { it.name }
val digitalPayments = listOf("YAPE_PLIN", "TARJETA", "TRANSFERENCIA")

@Composable fun ChoiceInput(label: String, value: String, options: List<String>, enabled: Boolean = true, onChange: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(enabled = enabled, onClick = { expanded = true }) { Text("$label: ${value.ifBlank { "Todos / sin valor" }}") }
        DropdownMenu(expanded, { expanded = false }) {
            options.forEach { item -> DropdownMenuItem(text = { Text(item.ifBlank { "Todos / sin valor" }) }, onClick = { onChange(item); expanded = false }) }
        }
    }
}

internal fun readFields(fields: List<Field>, values: Map<String, String>, base: JsonObject = JsonObject()): JsonObject = base.deepCopy().apply {
    fields.forEach { field ->
        val value = values[field.key].orEmpty().trim()
        if (value.isBlank() && field.optional) {
            if (field.nullable) add(field.key, JsonNull.INSTANCE)
        } else {
            require(value.isNotBlank()) { "Completa ${field.label}" }
            when (field.type) {
                InputType.MONEY -> addProperty(field.key, requireNotNull(parseAmountToCents(value)) { "${field.label}: importe inválido o fuera de rango" }.also { require(it >= 0) { "${field.label}: usa un importe positivo" } })
                InputType.INTEGER -> addProperty(field.key, requireNotNull(value.toIntOrNull()) { "${field.label}: entero fuera de rango" })
                InputType.UUID -> addProperty(field.key, UUID.fromString(value).toString())
                InputType.BOOL -> addProperty(field.key, value == "true")
                InputType.PASSWORD -> {
                    require(value.length >= 12 && value.toByteArray().size <= 1024) { "La contraseña requiere al menos 12 caracteres y como máximo 1024 bytes" }
                    addProperty(field.key, values[field.key])
                }
                else -> addProperty(field.key, value)
            }
        }
    }
}

@Composable private fun FieldInput(api: ErpClient, field: Field, value: String, enabled: Boolean, onChange: (String) -> Unit) {
    when {
        field.type == InputType.BOOL -> Row {
            Checkbox(value == "true", { onChange(it.toString()) }, enabled = enabled)
            Text(field.label, Modifier.padding(top = 12.dp))
        }
        field.options.isNotEmpty() -> ChoiceInput(field.label, value, (if (field.optional) listOf("") else emptyList()) + field.options, enabled, onChange)
        field.type == InputType.UUID -> ReferenceInput(api, field, value, enabled, onChange)
        else -> OutlinedTextField(value, onChange, enabled = enabled,
            label = { Text(field.label + if (field.optional) " (opcional)" else "") },
            visualTransformation = if (field.type == InputType.PASSWORD) PasswordVisualTransformation() else VisualTransformation.None,
            modifier = Modifier.fillMaxWidth(), singleLine = true)
    }
}

@Composable private fun ReferenceInput(api: ErpClient, field: Field, value: String, enabled: Boolean, onChange: (String) -> Unit) {
    var choosing by remember { mutableStateOf(false) }
    var selection by remember { mutableStateOf(value to value) }
    val title = if (selection.first == value) selection.second else value
    Column {
        OutlinedButton(enabled = enabled, onClick = { choosing = true }) { Text("${field.label}: ${title.ifBlank { if (field.optional) "Sin valor / global" else "Seleccionar" }}") }
        if (field.optional && value.isNotBlank()) TextButton(enabled = enabled, onClick = { onChange("") }) { Text("Quitar selección / usar valor por defecto") }
    }
    if (choosing) {
        var query by remember { mutableStateOf("") }; var applied by remember { mutableStateOf("") }
        var offset by remember { mutableIntStateOf(0) }; var total by remember { mutableLongStateOf(0) }
        var rows by remember { mutableStateOf<List<JsonObject>>(emptyList()) }; var error by remember { mutableStateOf("") }
        var loading by remember { mutableStateOf(false) }
        val path = when (field.key) {
            "product_id" -> api.storePath("products")
            "role_id" -> api.storePath("roles")
            "user_id" -> if (api.session.value?.checker?.can("tienda.gestionar_usuarios") == true) "users" else api.storePath("staff")
            "category_id" -> "categories"
            "store_id" -> "stores"
            else -> ""
        }
        LaunchedEffect(path, offset, applied) {
            loading = true; error = ""
            try {
                val data = api.request(path + queryString(mapOf("q" to applied, "limit" to "30", "offset" to offset.toString()))).asJsonObject
                rows = data.getAsJsonArray("items").map { it.asJsonObject }
                total = data.long("total") ?: rows.size.toLong()
            } catch (e: CancellationException) { throw e } catch (e: Exception) { error = e.message.orEmpty() }
            finally { loading = false }
        }
        AlertDialog(onDismissRequest = { choosing = false }, title = { Text(field.label) }, text = {
            Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState())) {
                OutlinedTextField(query, { query = it }, label = { Text("Buscar por nombre, SKU o usuario") })
                TextButton(onClick = { applied = query; offset = 0 }) { Text("Buscar") }
                if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(error, color = MaterialTheme.colorScheme.error)
                rows.filter { row ->
                    // Non-paginated catalogs ignore q, so also filter locally.
                    applied.isBlank() || row.toString().contains(applied, ignoreCase = true)
                }.forEach { row ->
                    val label = listOf(row.string("sku"), row.string("code"), row.string("name"), row.string("full_name"), row.string("username"), row.string("role_name")).filter { it.isNotBlank() }.joinToString(" · ")
                    val id = if (field.key == "user_id" && path.endsWith("/staff")) row.string("user_id") else row.string("id")
                    TextButton(onClick = { selection = id to label; onChange(id); choosing = false }) { Text(label) }
                }
                Row {
                    TextButton(enabled = offset > 0 && !loading, onClick = { offset = (offset - 30).coerceAtLeast(0) }) { Text("Anterior") }
                    TextButton(enabled = offset + 30 < total && offset < 999_970 && !loading, onClick = { offset += 30 }) { Text("Siguiente") }
                }
                // Allows references supplied by an administrator when the role cannot read the lookup catalog.
                OutlinedTextField(value, onChange, label = { Text("Referencia existente (opcional)") }, singleLine = true)
            }
        }, confirmButton = { TextButton(onClick = { choosing = false }) { Text("Aceptar") } })
    }
}

@Composable fun CommandDialog(api: ErpClient, action: ActionSpec, onClose: () -> Unit, onSaved: (JsonElement) -> Unit) {
    val scope = rememberCoroutineScope()
    val initialPending = remember(action) { api.pendingCommand(action.path) }
    val initialValues = remember(action) { initialPending?.let { JsonParser.parseString(it.body).asJsonObject } ?: action.initial }
    val values = remember(action) { mutableStateMapOf<String, String>().apply {
        action.fields.forEach { f ->
            val existing = initialValues[f.key]?.takeUnless { it.isJsonNull }
            put(f.key, if (existing != null) { if (f.type == InputType.MONEY) formatCents(existing.asLong) else existing.asString } else f.default)
        }
    } }
    var pending by remember(action) { mutableStateOf(initialPending) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var permissions by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    val selected = remember(action) { mutableStateListOf<String>().apply { initialValues.getAsJsonArray("permission_keys")?.forEach { add(it.asString) } } }
    val lineFields = when (action.kind) {
        "purchase" -> listOf(uuid("product_id", "Producto"), integer("quantity", "Cantidad", "1"), money("unit_cost_cents", "Costo unitario"))
        "journal" -> listOf(text("account_code", "Código de cuenta"), text("account_name", "Nombre de cuenta"), money("debit_cents", "Debe").copy(default = "0.00"), money("credit_cents", "Haber").copy(default = "0.00"))
        else -> emptyList()
    }
    val lines = remember(action) { mutableStateListOf<Map<String, String>>().apply {
        if (lineFields.isNotEmpty()) {
            val stored = initialValues.getAsJsonArray(if (action.kind == "journal") "lines" else "items")
            if (stored != null) stored.forEach { row -> add(lineFields.associate { field -> field.key to (if (field.type == InputType.MONEY) formatCents(row.asJsonObject[field.key].asLong) else row.asJsonObject[field.key].asString) }) }
            else repeat(if (action.kind == "journal") 2 else 1) { add(lineFields.associate { it.key to it.default }) }
        }
    } }
    LaunchedEffect(action) {
        if (action.kind == "role") try {
            permissions = api.request("permissions").asJsonObject.getAsJsonArray("items").map { it.asJsonObject }
        } catch (e: CancellationException) { throw e } catch (e: Exception) { error = e.message }
    }
    AlertDialog(onDismissRequest = { if (!busy) onClose() }, title = { Text(action.title) },
        text = {
            Column(Modifier.fillMaxWidth().heightIn(max = 560.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                action.warning?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (pending != null) Text("Solicitud guardada. El resultado puede haberse aplicado. Los datos están bloqueados; revisa el listado o reintenta la misma operación cuando sea seguro.")
                action.fields.forEach { f -> FieldInput(api, f, values[f.key].orEmpty(), !busy && pending == null) { values[f.key] = it } }
                if (action.kind == "role") {
                    Text("Permisos de este rol")
                    permissions.forEach { permission ->
                        val key = permission.string("key")
                        Row {
                            Checkbox(key in selected, { checked -> if (checked) selected.add(key) else selected.remove(key) },
                                enabled = !busy && pending == null && api.session.value?.checker?.can(key) == true)
                            Text(permission.string("description") + " · " + key, Modifier.padding(top = 10.dp))
                        }
                    }
                }
                lines.forEachIndexed { index, row ->
                    HorizontalDivider(); Text("Línea ${index + 1}")
                    lineFields.forEach { f -> FieldInput(api, f, row[f.key].orEmpty(), !busy && pending == null) { next -> lines[index] = row + (f.key to next) } }
                    TextButton(enabled = !busy && pending == null && lines.size > 1, onClick = { lines.removeAt(index) }) { Text("Quitar línea") }
                }
                if (lineFields.isNotEmpty()) TextButton(enabled = !busy && pending == null, onClick = { lines.add(lineFields.associate { it.key to it.default }) }) { Text("Agregar línea") }
                if (action.kind == "purchase") {
                    val total = runCatching { lines.fold(0L) { sum, row ->
                        val quantity = requireNotNull(row["quantity"]?.toIntOrNull()).also { require(it > 0) }
                        val cost = requireNotNull(parseAmountToCents(row["unit_cost_cents"].orEmpty())).also { require(it >= 0) }
                        Math.addExact(sum, Math.multiplyExact(cost, quantity.toLong()))
                    } }.getOrNull()
                    Text(total?.let { "Total de compra: S/ ${formatCents(it)}" } ?: "Completa cantidades y costos válidos dentro de rango")
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (pending != null) TextButton(enabled = !busy, onClick = {
                    // Explicit operator reconciliation; never discard an ambiguous write automatically.
                    api.clearCommand(action.path); pending = null; error = null
                }) { Text("Verifiqué en el listado que NO se aplicó: desbloquear") }
            }
        }, confirmButton = {
            Button(enabled = !busy && (pending == null || action.replaySafe) && (action.kind != "role" || permissions.isNotEmpty()), onClick = click@{
                if (busy) return@click
                busy = true
                scope.launch {
                    error = null
                    try {
                        val command = pending ?: run {
                            val body = readFields(action.fields, values)
                            if (action.kind == "role") body.add("permission_keys", api.gson.toJsonTree(selected.toList()))
                            if (lineFields.isNotEmpty()) {
                                val parsed = lines.map { readFields(lineFields, it) }
                                if (action.kind == "journal") {
                                    val debit = parsed.fold(0L) { sum, line -> Math.addExact(sum, line["debit_cents"].asLong) }
                                    val credit = parsed.fold(0L) { sum, line -> Math.addExact(sum, line["credit_cents"].asLong) }
                                    require(parsed.size >= 2 && debit == credit && debit > 0 && parsed.all { (it["debit_cents"].asLong > 0) xor (it["credit_cents"].asLong > 0) }) { "Cada línea debe tener solo Debe o Haber y el asiento debe estar balanceado" }
                                } else require(parsed.all { it["quantity"].asInt > 0 }) { "La cantidad debe ser positiva" }
                                body.add(if (action.kind == "purchase") "items" else "lines", api.gson.toJsonTree(parsed))
                            }
                            if (body.string("payment_method") == "MIXTO") require(body.long("cash_amount_cents") != null && body.long("cash_amount_cents")!! in 0..requireNotNull(body.long("amount_cents"))) { "Indica el efectivo mixto entre cero y el total" }
                            api.prepareCommand(action.path, action.method, body, action.operation).also { pending = it }
                        }
                        val result = api.send(command)
                        api.clearCommand(action.path); pending = null
                        onSaved(result); action.after?.invoke(result); onClose()
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        error = e.message ?: "No se pudo completar"
                        if (e is ApiError && e.status in listOf(400, 403, 422)) { api.clearCommand(action.path); pending = null }
                    } finally { busy = false }
                }
            }) { Text(if (busy) "Procesando…" else if (pending != null) "Reintentar solicitud guardada" else "Confirmar") }
        }, dismissButton = { TextButton(enabled = !busy, onClick = onClose) { Text("Cerrar") } })
}

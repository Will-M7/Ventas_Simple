package com.example.sistema_tienda.erp

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import androidx.compose.ui.unit.dp
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Platform-independent state holder. Persistence always precedes exposing an edited draft. */
class SaleViewModel(private val store: DraftStore, val scope: DraftScope) {
    var draft by mutableStateOf(store.load(scope))
        private set

    fun update(next: SaleDraft) {
        store.save(scope, next)
        draft = next
    }

    fun begin(method: PaymentMethod, cashId: String?, cashCents: Long?): PendingSale {
        update(draft.begin(method, cashId, cashCents))
        return requireNotNull(draft.pending)
    }

    fun confirmed() = update(SaleDraft())

    fun confirmWithReceipt(receipt: SaleReceipt, archive: ReceiptArchive) {
        archive.save(scope, receipt)
        confirmed()
    }

    fun rejected() = update(draft.copy(pending = null))
}

@Composable
fun PosScreen(api: ErpClient, platform: PlatformUi, openCash: () -> Unit, openHistory: (() -> Unit)? = null) {
    val loaded = remember { runCatching { SaleViewModel(api.drafts, api.scope()) } }
    val vm = loaded.getOrNull()
    if (vm == null) {
        InlineMessage(
            loaded.exceptionOrNull()?.message ?: "No se puede recuperar el borrador",
            true,
        )
        return
    }
    val scope = rememberCoroutineScope()
    val p = api.session.value!!.checker
    var products by remember { mutableStateOf<List<Product>>(emptyList()) }
    var categories by remember { mutableStateOf<List<com.google.gson.JsonObject>>(emptyList()) }
    var query by remember { mutableStateOf("") }
    var applied by remember { mutableStateOf("") }
    var category by remember { mutableStateOf("") }
    var offset by remember { mutableIntStateOf(0) }
    var total by remember { mutableLongStateOf(0) }
    val previous = remember {
        vm.draft.pending?.let { JsonParser.parseString(it.payload).asJsonObject }
    }
    var method by remember {
        mutableStateOf(
            previous?.string("payment_method")?.let { PaymentMethod.valueOf(it) }
                ?: PaymentMethod.EFECTIVO
        )
    }
    var cashValue by remember {
        mutableStateOf(previous?.long("cash_amount_cents")?.let(::formatCents).orEmpty())
    }
    var received by remember { mutableStateOf("") }
    var cashId by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }
    var result by remember { mutableStateOf<JsonElement?>(null) }
    var reconcile by remember { mutableStateOf(false) }
    var history by remember { mutableStateOf(false) }
    var cameraModal by remember { mutableStateOf(false) }
    var focusedInput by remember { mutableStateOf("") }
    var scanNotice by remember { mutableStateOf<String?>(null) }
    var scanError by remember { mutableStateOf(false) }
    var scanSequence by remember { mutableIntStateOf(0) }
    var receiptStore by remember { mutableStateOf(api.fallbackReceiptStore()) }
    val scans = remember { Channel<String>(32) }
    var pendingScans by remember { mutableIntStateOf(0) }
    fun submitScan(code: String) {
        pendingScans++
        if (scans.trySend(code).isFailure) { pendingScans--; scanError = true; scanNotice = "Espera un momento y vuelve a pasar el producto"; scanSequence++ }
    }
    DisposableEffect(Unit) { onDispose { scans.close() } }
    LaunchedEffect(Unit) {
        try { receiptStore = api.loadReceiptStore() }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { /* Optional address/phone do not block selling. */ }
    }
    LaunchedEffect(Unit) {
        for (code in scans) {
            try {
                if (history || cameraModal || reconcile || result != null || busy || !vm.draft.editable) continue
                val match = api.findScannedProduct(code)
                if (history || cameraModal || reconcile || result != null || busy || !vm.draft.editable) continue
                vm.update(addScannedProduct(vm.draft, match))
                scanSequence++
                scanError = false
                scanNotice = "Agregado: ${match.name}"
                platform.scanFeedback(true)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                scanSequence++
                scanError = true
                scanNotice = when (e) {
                    is ArithmeticException -> "El importe del carrito supera el límite permitido"
                    is IllegalArgumentException, is IllegalStateException, is ApiError -> e.message
                    else -> "No se pudo consultar el producto. Revisa la conexión y vuelve a pasar el código"
                }
                platform.scanFeedback(false)
            } finally { pendingScans = (pendingScans - 1).coerceAtLeast(0) }
        }
    }
    LaunchedEffect(scanSequence) { if (scanNotice != null) { delay(2500); scanNotice = null } }
    LaunchedEffect(query) {
        kotlinx.coroutines.delay(250)
        applied = query.trim()
        offset = 0
    }
    LaunchedEffect(Unit) {
        if (p.can("productos.ver"))
            try {
                categories =
                    api.request("categories").asJsonObject.getAsJsonArray("items").map {
                        it.asJsonObject
                    }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message
            }
    }
    LaunchedEffect(applied, category, offset, refresh) {
        loading = true
        try {
            if (p.can("productos.ver")) {
                val data =
                    api.request(
                            api.storePath("products") +
                                queryString(
                                    mapOf(
                                        "q" to applied,
                                        "category_id" to category,
                                        "limit" to "30",
                                        "offset" to "$offset",
                                    )
                                )
                        )
                        .asJsonObject
                products =
                    data.getAsJsonArray("items").map { api.gson.fromJson(it, Product::class.java) }
                total = data.long("total") ?: 0L
            } else error = "Tu rol necesita acceso al catálogo para consultar los productos de venta."
            if (p.can("caja.abrir_cerrar") || p.can("caja.ver_historial"))
                cashId =
                    api.request(api.storePath("cash-sessions/active"))
                        .asJsonObject["session"]
                        ?.takeUnless { it.isJsonNull }
                        ?.asJsonObject
                        ?.string("id")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message
        } finally {
            loading = false
        }
    }
    if (history) {
        Column(Modifier.fillMaxSize()) {
            TextButton(onClick = { history = false }) { Text("Volver a vender") }
            SalesHistoryScreen(api, platform)
        }
        return
    }
    val draft = vm.draft
    val editable = draft.editable && !busy
    fun change(block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            error = e.message
        }
    }
    val charge: () -> Unit = charge@{
        if (busy || pendingScans > 0) return@charge
        busy = true
        scope.launch {
            error = null
            try {
                if (
                    vm.draft.pending == null &&
                        method == PaymentMethod.EFECTIVO &&
                        received.isNotBlank()
                )
                    require((parseAmountToCents(received) ?: -1) >= vm.draft.totalCents) {
                        "El efectivo recibido no cubre el total"
                    }
                val saved = vm.begin(method, cashId, parseAmountToCents(cashValue))
                val response =
                    api.request(
                        api.storePath("sales"),
                        "POST",
                        JsonParser.parseString(saved.payload),
                    )
                vm.confirmWithReceipt(SaleReceipt.fromSale(response.asJsonObject, receiptStore), api.receipts)
                result = response
                refresh++
                received = ""
                cashValue = ""
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: "Resultado desconocido. Reintenta la venta guardada."
                if (e is ApiError && e.status in listOf(400, 403, 422)) vm.rejected()
            } finally {
                busy = false
            }
        }
    }
    val cart: @Composable (Boolean) -> Unit = { wide ->
        Column(
            Modifier.fillMaxWidth()
                .then(if (wide) Modifier.fillMaxHeight() else Modifier.heightIn(max = 340.dp)),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    "Carrito · ${draft.cart.sumOf{it.quantity}} unidades",
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    "S/ ${formatCents(draft.totalCents)}",
                    style = MaterialTheme.typography.titleLarge,
                )
            }
            Column(
                Modifier.weight(1f, wide).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (draft.cart.isEmpty())
                    Text(
                        "Agrega productos de esta tienda.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                draft.cart.forEach { line ->
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(line.product.name, style = MaterialTheme.typography.bodyMedium)
                            Text(
                                "S/ ${formatCents(Math.multiplyExact(line.product.sale_price_cents!!,line.quantity.toLong()))}",
                                style = MaterialTheme.typography.labelLarge,
                            )
                        }
                        TextButton(
                            enabled = editable,
                            onClick = { change { vm.update(vm.draft.decrease(line.product.id)) } },
                            modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                        ) {
                            Text("−")
                        }
                        Text("${line.quantity}")
                        TextButton(
                            enabled = editable && line.quantity < line.product.stock,
                            onClick = { change { vm.update(vm.draft.add(line.product)) } },
                            modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                        ) {
                            Text("+")
                        }
                    }
                }
                HorizontalDivider()
                ChoiceInput("Medio de pago", method.name, payments, editable) {
                    method = PaymentMethod.valueOf(it)
                }
                if (method == PaymentMethod.MIXTO)
                    OutlinedTextField(
                        cashValue,
                        { cashValue = it },
                        enabled = editable,
                        label = { Text("Componente efectivo · S/") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().onFocusChanged { if (it.isFocused) focusedInput = "cash" else if (focusedInput == "cash") focusedInput = "" },
                    )
                if (method == PaymentMethod.EFECTIVO)
                    OutlinedTextField(
                        received,
                        { received = it },
                        enabled = editable,
                        label = { Text("Efectivo recibido · S/ (opcional)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().onFocusChanged { if (it.isFocused) focusedInput = "received" else if (focusedInput == "received") focusedInput = "" },
                    )
                if (method == PaymentMethod.EFECTIVO && received.isNotBlank()) {
                    val amount = parseAmountToCents(received)
                    Text(
                        if (amount == null || amount < draft.totalCents)
                            "El recibido debe cubrir el total"
                        else
                            "Vuelto: S/ ${formatCents(Math.subtractExact(amount,draft.totalCents))}",
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
                val needsCash = method in listOf(PaymentMethod.EFECTIVO, PaymentMethod.MIXTO)
                StateLabel(
                    if (cashId != null) "Mi caja abierta" else "Sin caja propia abierta",
                    needsCash && cashId == null,
                )
                if (needsCash && cashId == null && draft.pending == null) {
                    InlineMessage("Para cobrar en efectivo o mixto necesitas abrir tu caja.")
                    if (p.can("caja.abrir_cerrar"))
                        OutlinedButton(
                            onClick = openCash,
                            enabled = !busy,
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text("Abrir Caja Ahora")
                        }
                }
                if (draft.pending != null) {
                    InlineMessage(
                        "Resultado pendiente. Conservamos la referencia y los datos de la venta. Reintenta sin modificarlos."
                    )
                    TextButton(onClick = { reconcile = true }, enabled = !busy) {
                        Text("Conciliar con historial")
                    }
                }
            }
            Button(
                onClick = charge,
                enabled =
                    !busy && pendingScans == 0 &&
                        draft.cart.isNotEmpty() &&
                        (draft.pending != null ||
                            method !in listOf(PaymentMethod.EFECTIVO, PaymentMethod.MIXTO) ||
                            cashId != null),
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
            ) {
                Text(
                    if (busy) "Confirmando…"
                    else if (draft.pending != null) "Reintentar misma venta"
                    else "Cobrar S/ ${formatCents(draft.totalCents)}"
                )
            }
        }
    }
    val catalogue: @Composable () -> Unit = {
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            ) {
                Text("Nueva venta", style = MaterialTheme.typography.headlineSmall)
                if (openHistory != null) OutlinedButton(onClick = openHistory, enabled = !busy) {
                    Text("Historial de Ventas")
                }
            }
            OutlinedTextField(
                query,
                { query = it },
                enabled = editable,
                label = { Text("Buscar nombre, SKU o código de barras") },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { if (editable && query.isNotBlank()) submitScan(query.trim()) }),
                modifier = Modifier.fillMaxWidth().onFocusChanged { if (it.isFocused) focusedInput = "search" else if (focusedInput == "search") focusedInput = "" },
                singleLine = true,
            )
            Text("Pasa el producto por el lector o escribe su código y pulsa Enter", style = MaterialTheme.typography.labelSmall)
            scanNotice?.let { InlineMessage(it, scanError) }
            if (pendingScans > 0) Text("Consultando códigos: $pendingScans", style = MaterialTheme.typography.labelSmall)
            Row(
                Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (editable)
                    platform.scanner({ code -> submitScan(code) }, { cameraModal = it })
                OutlinedButton(onClick = { refresh++ }, enabled = !loading && !busy) {
                    Text("Actualizar stock")
                }
            }
            Row(
                Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilterChip(
                    category.isBlank(),
                    {
                        category = ""
                        offset = 0
                    },
                    label = { Text("Todas las categorías") },
                )
                categories.forEach { c ->
                    FilterChip(
                        category == c.string("id"),
                        {
                            category = c.string("id")
                            offset = 0
                        },
                        label = { Text(c.string("name")) },
                    )
                }
            }
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            error?.let { InlineMessage(it, true) }
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!loading && products.isEmpty())
                    item { Text("No hay productos para esta búsqueda.") }
                itemsIndexed(products, key = { index, product -> administrationItemKey("products", product.id, index) }) { _, product ->
                    Panel {
                        Row(
                            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            if (product.image_path != null) platform.image(product)
                            Column(
                                Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(product.name, style = MaterialTheme.typography.titleSmall)
                                Text(
                                    product.sku,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    product.sale_price_cents?.let { "S/ ${formatCents(it)}" }
                                        ?: "Sin precio",
                                    style = MaterialTheme.typography.titleMedium,
                                )
                                StateLabel(
                                    if (product.stock > 0) "${product.stock} disponibles"
                                    else "Agotado",
                                    product.stock <= 0,
                                )
                            }
                            OutlinedButton(
                                enabled =
                                    editable &&
                                        product.is_active &&
                                        product.is_configured &&
                                        product.sale_price_cents != null &&
                                        product.stock > 0,
                                onClick = { change { vm.update(vm.draft.add(product)) } },
                                modifier = Modifier.heightIn(min = 48.dp),
                            ) {
                                Text("Agregar")
                            }
                        }
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(
                    enabled = offset > 0 && !loading,
                    onClick = { offset = (offset - 30).coerceAtLeast(0) },
                ) {
                    Text("Anterior")
                }
                Text("${products.size} / $total", Modifier.padding(top = 12.dp))
                TextButton(
                    enabled = offset + 30 < total && offset < 999970 && !loading,
                    onClick = { offset += 30 },
                ) {
                    Text("Siguiente")
                }
            }
        }
    }
    val focus = remember { FocusRequester() }
    val scanner = remember { HidScannerAccumulator() }
    var beforeQuery by remember { mutableStateOf("") }
    var beforeCash by remember { mutableStateOf("") }
    var beforeReceived by remember { mutableStateOf("") }
    var swallowEnterUp by remember { mutableStateOf(false) }
    val modal = cameraModal || reconcile || result != null
    LaunchedEffect(modal) { scanner.reset(); if (!modal) focus.requestFocus() }
    BoxWithConstraints(Modifier.fillMaxSize().focusRequester(focus).onPreviewKeyEvent { event ->
        val enter = event.key == Key.Enter || event.key == Key.NumPadEnter
        if (enter && event.type == KeyEventType.KeyUp && swallowEnterUp) { swallowEnterUp = false; return@onPreviewKeyEvent true }
        if (modal || !editable || event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
        if (event.isCtrlPressed || event.isMetaPressed || event.isAltPressed) { scanner.reset(); return@onPreviewKeyEvent false }
        val now = System.nanoTime() / 1_000_000
        if (enter) {
            val hadCharacters = !scanner.isEmpty
            val code = scanner.finish(now, if (focusedInput.isBlank()) 1 else 3)
            val complete = code ?: query.trim().takeIf { focusedInput == "search" && it.isNotBlank() }
            if (complete != null) {
                if (code != null) { query = beforeQuery; cashValue = beforeCash; received = beforeReceived }
                swallowEnterUp = true
                submitScan(complete)
                true
            } else if (hadCharacters) {
                swallowEnterUp = true
                scanError = true
                scanNotice = "Lectura incompleta. Vuelve a pasar el producto o escribe su código en el buscador"
                scanSequence++
                true
            } else false
        } else {
            val char = event.utf16CodePoint
            if (char >= 32 && char != 127) {
                if (scanner.startsNewFrame(now)) { beforeQuery = query; beforeCash = cashValue; beforeReceived = received }
                scanner.input(char, now)
            } else if (event.key == Key.Backspace || event.key == Key.Escape || event.key == Key.Tab) scanner.reset()
            false
        }
    }.focusable()) {
        if (platform.isDesktop && maxWidth >= 880.dp)
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                Box(Modifier.weight(1f)) { catalogue() }
                OutlinedCard(Modifier.width(370.dp).fillMaxHeight()) {
                    Box(Modifier.padding(16.dp)) { cart(true) }
                }
            }
        else
            Scaffold(
                contentWindowInsets = WindowInsets(0, 0, 0, 0),
                bottomBar = {
                    Surface(tonalElevation = 2.dp) {
                        Column(Modifier.padding(top = 12.dp)) {
                            HorizontalDivider()
                            Box(Modifier.padding(top = 10.dp)) { cart(false) }
                        }
                    }
                },
            ) { padding ->
                Box(Modifier.padding(padding)) { catalogue() }
            }
    }
    if (reconcile)
        AlertDialog(
            onDismissRequest = { reconcile = false },
            title = { Text("Verificar venta pendiente") },
            text = {
                Text(
                    "Busca la referencia ${draft.pending?.operationId} en el historial. Solo descarta el borrador si comprobaste que la venta está confirmada. Si hay dudas, conserva la referencia y reintenta."
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        change {
                            vm.confirmed()
                            reconcile = false
                        }
                    }
                ) {
                    Text("Verifiqué la venta confirmada")
                }
            },
            dismissButton = {
                TextButton(onClick = { reconcile = false }) { Text("Conservar borrador") }
            },
        )
    result?.let { response ->
        ReceiptDialog(api, response.asJsonObject, platform, { result = null })
    }
}

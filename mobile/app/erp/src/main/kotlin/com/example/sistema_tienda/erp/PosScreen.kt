package com.example.sistema_tienda.erp

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.google.gson.JsonObject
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

    fun begin(method: PaymentMethod, cashId: String?, cashCents: Long?, customer: SaleCustomer = SaleCustomer(), phone: String = ""): PendingSale {
        update(draft.begin(method, cashId, cashCents, customer, phone))
        return requireNotNull(draft.pending)
    }

    fun confirmed() = update(SaleDraft())

    fun newSale() {
        check(draft.pending == null) { "Confirma o concilia la venta pendiente antes de iniciar otra" }
        if (draft != SaleDraft()) update(SaleDraft())
    }

    fun confirmWithReceipt(receipt: SaleReceipt, archive: ReceiptArchive) {
        archive.save(scope, receipt)
        confirmed()
    }

    fun rejected() = update(draft.copy(pending = null))
}

@Composable
fun PosScreen(api: ErpClient, platform: PlatformUi) {
    val session = api.session.value ?: return
    key(session.login.token, session.login.user.id, session.activeStoreId) {
        PosSession(api, platform, session)
    }
}

@Composable
private fun PosSession(api: ErpClient, platform: PlatformUi, session: Session) {
    val loaded = remember {
        runCatching { SaleViewModel(api.drafts, api.scope()) }
    }
    val vm = loaded.getOrNull()
    if (vm == null) {
        InlineMessage(loaded.exceptionOrNull()?.message ?: "No se pudo recuperar la venta.", true)
        return
    }
    val scope = rememberCoroutineScope()
    val permissions = session.checker
    val previous = remember { vm.draft.pending?.let { JsonParser.parseString(it.payload).asJsonObject } }
    var method by remember { mutableStateOf(previous?.string("payment_method")?.let(PaymentMethod::valueOf) ?: PaymentMethod.EFECTIVO) }
    var customer by remember { mutableStateOf(previous?.let(SaleCustomer::fromBody) ?: SaleCustomer()) }
    var phone by remember { mutableStateOf(vm.draft.pending?.customerPhone.orEmpty()) }
    var customerDialog by remember { mutableStateOf(false) }
    var received by remember { mutableStateOf("") }
    var turn by remember { mutableStateOf<JsonObject?>(null) }
    var loadedTurn by remember { mutableStateOf(false) }
    var opening by remember { mutableStateOf("0.00") }
    var counted by remember { mutableStateOf("") }
    var closeTurn by remember { mutableStateOf(false) }
    var closedTurn by remember { mutableStateOf<JsonObject?>(null) }
    val preference = remember { ScannerPreference(api.local, !platform.isDesktop && platform.cameraSupported) }
    var mode by remember { mutableStateOf(preference.read()) }
    var scanning by remember { mutableStateOf(false) }
    var hidActive by remember { mutableStateOf(false) }
    var hidSession by remember { mutableIntStateOf(0) }
    var pendingScans by remember { mutableIntStateOf(0) }
    var hidNotice by remember { mutableStateOf("Lector activo · escanea un producto") }
    val queue = remember { kotlinx.coroutines.channels.Channel<String>(32) }
    DisposableEffect(queue) { onDispose { queue.close() } }
    LaunchedEffect(queue) {
        for (code in queue) {
            try {
                val product = api.lookupProductCode(code, forSale = true)
                vm.update(addScannedProduct(vm.draft, product))
                hidNotice = "Agregado · " + product.name
                platform.scanFeedback(true)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                hidNotice = administrationError(e, "No se pudo agregar el producto.")
                platform.scanFeedback(false)
            } finally { pendingScans-- }
        }
    }
    var busy by remember { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf("") }
    var printedSale by remember { mutableStateOf<SaleReceipt?>(null) }
    val draft = vm.draft
    val currentCash = turn?.string("id")?.takeIf(String::isNotBlank)
    val cashPayment = method == PaymentMethod.EFECTIVO || method == PaymentMethod.MIXTO
    val balance = cashBalance(received, draft.totalCents)
    val canOpen = permissions.can("caja.abrir_cerrar")
    val canReadTurn = canOpen || permissions.can("caja.ver_historial")
    val editable = !busy && draft.editable && printedSale == null

    LaunchedEffect(refresh) {
        if (!canReadTurn) return@LaunchedEffect
        loadedTurn = false
        try {
            val response = api.request(api.storePath("cash-sessions/active")).asJsonObject
            turn = response.get("session")?.takeIf { it.isJsonObject }?.asJsonObject
            loadedTurn = true
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            error = e.message ?: "No se pudo consultar el turno."
        }
    }
    fun change(block: () -> Unit) {
        try { block(); error = "" }
        catch (e: Exception) { error = e.message ?: "No se pudo actualizar el carrito." }
    }
    fun finishSale() {
        scope.launch {
            val retrying = vm.draft.pending != null
            busy = true
            error = ""
            try {
                require(retrying || !cashPayment || balance != null && balance >= 0) {
                    "El efectivo recibido debe cubrir el total"
                }
                val command = requireNotNull(vm.begin(method, currentCash, null, customer, phone))
                val saved = api.request(api.storePath("sales"), "POST", JsonParser.parseString(command.payload)).asJsonObject
                val complete = if (saved.objectRows("items").isEmpty()) {
                    val id = java.util.UUID.fromString(saved.string("id"))
                    api.request(api.storePath("sales/$id")).asJsonObject
                } else saved
                val receipt = SaleReceipt.fromSale(complete, api.fallbackReceiptStore()).copy(customerPhone = command.customerPhone)
                require(receipt.itemsAvailable) { "El servidor aún no ha confirmado el detalle del comprobante." }
                vm.confirmWithReceipt(receipt, api.receipts)
                hidActive = false
                printedSale = receipt
                received = ""
                phone = ""
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (!retrying && e is ApiError && e.status in listOf(400, 403, 422))
                    runCatching { vm.rejected() }
                error = e.message ?: "No se pudo confirmar la venta."
            } finally { busy = false }
        }
    }

    if (scanning) {
        ContinuousProductScan(platform, startCamera = true, onStop = { scanning = false }) { code ->
            val product = api.lookupProductCode(code, forSale = true)
            vm.update(addScannedProduct(vm.draft, product))
            "Agregado: ${product.name}"
        }
        return
    }

    PosHeader(platform, mode, !busy && pendingScans == 0) {
        preference.save(it)
        mode = it
        hidActive = false
    }
    if (hidActive && editable) key(hidSession) {
        HidCapture(hidNotice) { code ->
            if (queue.trySend(code).isSuccess) pendingScans++ else hidNotice = "Espera a que terminen las lecturas."
        }
    }
    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item("turn") {
            Panel {
                when {
                    canReadTurn && !loadedTurn -> {
                        if (error.isBlank()) LoadingRows(compact = true) else Text("Consultar turno de caja")
                        TextButton(enabled = !busy, onClick = { refresh++ }) { Text("Consultar turno") }
                    }
                    currentCash != null -> {
                        StateLabel("Turno de caja abierto", success = true)
                        if (canOpen) OutlinedButton(enabled = !busy && pendingScans == 0 && !scanning && draft.editable, onClick = {
                            counted = ""
                            closeTurn = true
                        }) { Text("Cerrar turno") }
                    }
                    else -> {
                        Text("Caja cerrada", style = MaterialTheme.typography.titleMedium)
                        OutlinedTextField(opening, { opening = it }, label = { Text("Monto inicial (S/)") },
                            enabled = canOpen && !busy, singleLine = true, modifier = Modifier.fillMaxWidth())
                        val amount = parseAmountToCents(opening)?.takeIf { it >= 0 }
                        StoreButton(enabled = canOpen && amount != null && !busy && !scanning, onClick = {
                            scope.launch {
                                busy = true
                                error = ""
                                try {
                                    turn = api.request(api.storePath("cash-sessions/open"), "POST", JsonObject().apply {
                                        addProperty("opening_amount_cents", requireNotNull(amount))
                                    }).asJsonObject
                                    loadedTurn = true
                                } catch (e: CancellationException) { throw e }
                                catch (e: Exception) { error = e.message ?: "No se pudo iniciar el turno."; refresh++ }
                                finally { busy = false }
                            }
                        }) { Text("Iniciar turno") }
                    }
                }
            }
        }
        item("new") {
            StoreButton(colors = if (draft.cart.isEmpty()) null else ButtonDefaults.filledTonalButtonColors(
                containerColor = MaterialTheme.colorScheme.surface, contentColor = MaterialTheme.colorScheme.onSurface),
                enabled = !busy && pendingScans == 0 && !scanning && draft.editable && permissions.can("productos.ver"), onClick = {
                change {
                    vm.newSale()
                    printedSale = null
                    received = ""
                    method = PaymentMethod.EFECTIVO
                    customer = SaleCustomer()
                    phone = ""
                    hidSession++
                    hidActive = mode == PosScanner.HID
                    hidNotice = "Lector activo · escanea un producto"
                    scanning = mode == PosScanner.CAMERA
                }
            }, modifier = Modifier.fillMaxWidth()) { Text("Nueva venta") }
        }
        if (printedSale == null) {
            if (!scanning && editable) item("search") {
                ProductSearch(api, permissions.can("productos.ver"), forSale = true,
                    include = { it.is_active && it.is_configured && it.stock > 0 && it.sale_price_cents != null },
                    onPick = { product -> change { vm.update(addScannedProduct(vm.draft, product)) } })
            }
            itemsIndexed(draft.cart, key = { _, item -> "cart:${item.product.id}" }) { index, line ->
                Panel(Modifier.enter(index.coerceAtMost(1))) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(line.product.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                        StoreNumber(Math.multiplyExact(line.product.sale_price_cents ?: 0, line.quantity.toLong()),
                            style = MaterialTheme.typography.titleMedium)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(enabled = editable && !scanning, onClick = {
                            change { vm.update(vm.draft.decrease(line.product.id)) }
                        }) { Text("−") }
                        StoreNumber(line.quantity.toLong(), money = false)
                        TextButton(enabled = editable && !scanning && line.quantity < line.product.stock, onClick = {
                            change { vm.update(vm.draft.add(line.product)) }
                        }) { Text("+") }
                        Spacer(Modifier.weight(1f))
                        TextButton(enabled = editable && !scanning, onClick = {
                            change { vm.update(vm.draft.remove(line.product.id)) }
                        }) { Text("Eliminar") }
                    }
                }
            }
            item("payment") {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) {
                        LabeledChoice("Medio de pago", method.name, listOf(
                            "EFECTIVO" to "Efectivo", "YAPE_PLIN" to "Yape/Plin",
                            "TARJETA" to "Tarjeta", "TRANSFERENCIA" to "Transferencia",
                            // Legacy drafts keep their original payment method when retried.
                        ) + if (method == PaymentMethod.MIXTO) listOf("MIXTO" to "Mixto") else emptyList(),
                            editable && !scanning) { method = PaymentMethod.valueOf(it) }
                    }
                    OutlinedButton(enabled = editable && !scanning, onClick = { customerDialog = true }) {
                        Text("Venta: ${CustomerType.valueOf(customer.type).label}")
                    }
                }
            }
            item("total") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    StoreNumber(draft.totalCents, "Total a pagar: ", style = MaterialTheme.typography.headlineSmall)
                    if (cashPayment && draft.editable) {
                        OutlinedTextField(received, { received = it }, label = { Text("Efectivo recibido (S/)") },
                            enabled = editable && !scanning, singleLine = true, modifier = Modifier.fillMaxWidth())
                        balance?.let {
                            StateLabel(if (it >= 0) "Vuelto: S/ ${formatCents(it)}" else "Faltan: S/ ${formatCents(-it)}",
                                error = it < 0, success = it >= 0)
                        }
                    }
                    StoreButton(enabled = !busy && pendingScans == 0 && !scanning && draft.cart.isNotEmpty() && (draft.pending != null ||
                        (!cashPayment || currentCash != null && balance != null && balance >= 0)),
                        busy = busy, onClick = ::finishSale, modifier = Modifier.fillMaxWidth()) {
                        Text(if (busy) "Procesando…" else "Finalizar venta")
                    }
                }
            }
        }
        printedSale?.let { receipt ->
            item("print") {
                StateLabel("Venta confirmada", success = true)
                StoreButton(enabled = !busy && platform.receiptOutput != null, onClick = {
                    scope.launch {
                        busy = true
                        error = ""
                        try {
                            val paper = TicketPaper.entries.firstOrNull { it.name == api.local.read("ticket_paper") } ?: TicketPaper.MM58
                            requireNotNull(platform.receiptOutput).print(receipt, paper)
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) { error = "No se pudo imprimir la boleta. Verifica la impresora." }
                        finally { busy = false }
                    }
                }, modifier = Modifier.fillMaxWidth()) { Text("Imprimir boleta") }
            }
        }
        if (error.isNotBlank()) item("error") { InlineMessage(error, true) }
    }

    if (customerDialog) CustomerDialog(customer, phone, { customerDialog = false }) { updated, number ->
        customer = updated
        phone = number
        customerDialog = false
    }
    if (closeTurn && currentCash != null) {
        val amount = parseAmountToCents(counted)?.takeIf { it >= 0 }
        StoreDialog(
            onDismissRequest = { if (!busy) closeTurn = false },
            title = { Text("¿Confirmas cerrar el turno de caja actual?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    turn?.long("opening_amount_cents")?.let { Text("Fondo inicial: S/ ${formatCents(it)}") }
                    Text("Arqueo de caja", style = MaterialTheme.typography.titleMedium)
                    OutlinedTextField(counted, { counted = it }, label = { Text("Efectivo contado (S/)") },
                        enabled = !busy, singleLine = true)
                    if (error.isNotBlank()) InlineMessage(error, true)
                }
            },
            confirmButton = {
                StoreButton(busy = busy, enabled = !busy && amount != null, onClick = {
                    scope.launch {
                        busy = true
                        error = ""
                        try {
                            closedTurn = api.request(api.storePath("cash-sessions/$currentCash/close"), "POST", JsonObject().apply {
                                addProperty("declared_cash_cents", requireNotNull(amount))
                            }).asJsonObject
                            closeTurn = false
                            turn = null
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) { error = e.message ?: "No se pudo cerrar el turno." }
                        finally { busy = false }
                    }
                }) { Text("Confirmar cierre") }
            },
            dismissButton = { TextButton(enabled = !busy, onClick = { closeTurn = false }) { Text("Cancelar") } },
        )
    }
    closedTurn?.let { summary ->
        StoreDialog(onDismissRequest = { closedTurn = null }, title = { Text("Arqueo de caja") }, text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("Efectivo esperado" to "expected_cash_cents", "Efectivo contado" to "declared_cash_cents",
                    "Diferencia" to "difference_cents").forEach { (label, key) ->
                    summary.long(key)?.let { StoreNumber(it, "$label: ", countIn = true) }
                }
            }
        }, confirmButton = { TextButton(onClick = { closedTurn = null }) { Text("Aceptar") } })
    }
}

@Composable
private fun CustomerDialog(initial: SaleCustomer, initialPhone: String, close: () -> Unit, save: (SaleCustomer, String) -> Unit) {
    var type by remember { mutableStateOf(CustomerType.valueOf(initial.type)) }
    var name by remember { mutableStateOf(initial.name) }
    var document by remember { mutableStateOf(initial.document) }
    var address by remember { mutableStateOf(initial.address) }
    var phone by remember { mutableStateOf(initialPhone) }
    val data = SaleCustomer(type.name, name, document, address)
    val valid = runCatching { data.writeTo(JsonObject()) }
    StoreDialog(onDismissRequest = close, title = { Text("Tipo de venta") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            LabeledChoice("Cliente", type.name, CustomerType.entries.map { it.name to it.label }) {
                type = CustomerType.valueOf(it)
                name = ""
                document = ""
                address = ""
                phone = ""
            }
            if (type == CustomerType.EMPRESA)
                OutlinedTextField(document, { document = it.take(11) }, label = { Text("RUC (11 dígitos)") }, singleLine = true)
            if (type != CustomerType.RAPIDA)
                OutlinedTextField(name, { name = it.take(200) },
                    label = { Text(if (type == CustomerType.EMPRESA) "Razón social" else "Nombre completo") }, singleLine = true)
            if (type == CustomerType.PERSONA) {
                OutlinedTextField(document, { document = it.take(64) }, label = { Text("DNI / Documento *") }, singleLine = true)
                OutlinedTextField(phone, { phone = it.take(30) }, label = { Text("Teléfono (opcional)") }, singleLine = true)
            }
            if (type == CustomerType.EMPRESA)
                OutlinedTextField(address, { address = it.take(500) }, label = { Text("Dirección (opcional)") })
        }
    }, confirmButton = {
        StoreButton(enabled = valid.isSuccess && (type != CustomerType.PERSONA || document.isNotBlank()),
            onClick = { save(data, phone) }) { Text("Aceptar") }
    }, dismissButton = { TextButton(onClick = close) { Text("Cancelar") } })
}

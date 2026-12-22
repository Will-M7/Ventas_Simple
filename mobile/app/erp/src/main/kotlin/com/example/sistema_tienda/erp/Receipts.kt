package com.example.sistema_tienda.erp

import com.google.gson.Gson
import com.google.gson.JsonObject
import java.security.MessageDigest

/** Only server-confirmed, immutable item snapshots enter a receipt. Never current catalog prices. */
data class ReceiptStore(val id: String, val code: String, val name: String, val address: String = "", val phone: String = "")
data class ReceiptItem(val name: String, val quantity: Int, val unitPriceCents: Long, val subtotalCents: Long)
data class SaleReceipt(
    val id: String,
    val store: ReceiptStore,
    val series: String,
    val number: Long,
    val createdAt: String,
    val channel: String,
    val paymentMethod: String,
    val cashCents: Long,
    val totalCents: Long,
    val items: List<ReceiptItem>,
    val status: String = "COMPLETADA",
    val itemsAvailable: Boolean = true,
    val customerPhone: String? = null,
    val cashierName: String? = null,
) {
    val reference get() = "$series-${number.toString().padStart(6, '0')}"
    val localDate get() = DateTimeParser.display(createdAt, includeSeconds = true)
    fun validated(): SaleReceipt {
        require(number > 0 && totalCents >= 0 && cashCents in 0..totalCents) { "Los importes del comprobante no son válidos" }
        require(store.id.isNotBlank() && id.isNotBlank() && series.isNotBlank()) { "Faltan datos del comprobante" }
        if (itemsAvailable) {
            require(items.isNotEmpty()) { "Falta el detalle de productos de esta venta" }
            val sum = items.fold(0L) { sum, item ->
                require(item.quantity > 0 && item.unitPriceCents >= 0 && item.subtotalCents >= 0) { "Detalle de venta inválido" }
                require(Math.multiplyExact(item.unitPriceCents, item.quantity.toLong()) == item.subtotalCents) { "El subtotal no coincide con el detalle confirmado" }
                Math.addExact(sum, item.subtotalCents)
            }
            require(sum == totalCents) { "El total no coincide con los productos confirmados" }
        }
        require(channel in listOf("POS", "WEB")) { "Canal de venta no reconocido" }
        require(paymentMethod in PaymentMethod.entries.map { it.name }) { "Medio de pago no reconocido" }
        return this
    }
    companion object {
        fun fromSale(sale: JsonObject, store: ReceiptStore): SaleReceipt {
            require(sale.string("store_id") == store.id) { "La venta pertenece a otra sucursal" }
            val branch = sale.get("store")?.takeIf { it.isJsonObject }?.asJsonObject
            val snapshot = if (branch?.string("id") == store.id) ReceiptStore(
                store.id, branch.string("code").ifBlank { store.code }, branch.string("name").ifBlank { store.name },
                branch.string("address").ifBlank { store.address }, branch.string("phone").ifBlank { store.phone },
            ) else store
            val cashier = sale.get("cashier")?.takeIf { it.isJsonObject }?.asJsonObject?.string("full_name")
            val rows = sale.get("items")?.takeIf { it.isJsonArray }?.asJsonArray
            val hasDetails = rows != null && rows.size() > 0 && rows.all { it.isJsonObject }
            val lines = if (hasDetails) rows.map { row ->
                val i = row.asJsonObject
                ReceiptItem(
                    i.string("product_name_snapshot"), i.string("quantity").toInt(),
                    requireNotNull(i.long("unit_price_cents")), requireNotNull(i.long("subtotal_cents")),
                )
            } else emptyList()
            return SaleReceipt(
                sale.string("id"), snapshot, sale.string("receipt_series"), requireNotNull(sale.string("receipt_number").toLongOrNull()),
                sale.string("created_at"), sale.string("channel"), sale.string("payment_method"), sale.string("cash_amount_cents").ifBlank { "0" }.toLong(),
                requireNotNull(sale.long("total_cents")), lines, sale.string("status").ifBlank { "COMPLETADA" }, hasDetails, cashierName = cashier,
            ).validated()
        }
    }
}

enum class TicketPaper(val columns: Int, val label: String) { MM58(32, "58 mm"), MM80(48, "80 mm") }
enum class TicketAlignment { LEFT, CENTER, RIGHT }
data class TicketLine(val text: String, val alignment: TicketAlignment = TicketAlignment.LEFT, val bold: Boolean = false, val keepWithNext: Boolean = false)

object TicketFormatter {
    // Strip control/escape codes supplied in product/store names before constructing any printer command.
    fun clean(text: String) = text.map { if (it.code < 32 || it.code in 127..159) ' ' else it }.joinToString("").trim()
    private val cp850 = "ÇüéâäàåçêëèïîìÄÅÉæÆôöòûùÿÖÜø£Ø×ƒáíóúñÑªº¿®¬½¼¡«»░▒▓│┤ÁÂÀ©╣║╗╝¢¥┐└┴┬├─┼ãÃ╚╔╩╦╠═╬¤ðÐÊËÈıÍÎÏ┘┌█▄¦Ì▀ÓßÔÒõÕµþÞÚÛÙýÝ¯´\u00ad±‗¾¶§÷¸°¨·¹³²■\u00a0"
    private fun encoded(text: String) = text.map { char -> if (char.code in 32..126) char.code.toByte() else cp850.indexOf(char).takeIf { it >= 0 }?.let { (it + 128).toByte() } ?: 63.toByte() }.toByteArray()
    private fun wrap(text: String, width: Int): List<String> {
        var remaining = clean(text)
        val lines = mutableListOf<String>()
        while (remaining.length > width) {
            val end = remaining.lastIndexOf(' ', width).takeIf { it > 0 } ?: width
            lines += remaining.take(end)
            remaining = remaining.drop(end).trimStart()
        }
        if (remaining.isNotEmpty()) lines += remaining
        return lines.ifEmpty { listOf("") }
    }
    fun lines(receipt: SaleReceipt, paper: TicketPaper): List<TicketLine> {
        receipt.validated()
        val width = paper.columns
        return buildList {
            fun text(value: String, align: TicketAlignment = TicketAlignment.LEFT, bold: Boolean = false, keep: Boolean = false) {
                val wrapped = wrap(value, width)
                wrapped.forEachIndexed { index, line -> add(TicketLine(line, align, bold, keep || index < wrapped.lastIndex)) }
            }
            fun pair(label: String, amount: String, bold: Boolean = false, keep: Boolean = false) {
                if (label.length + amount.length + 1 <= width)
                    add(TicketLine(label + " ".repeat(width - label.length - amount.length) + amount, bold = bold, keepWithNext = keep))
                else { text(label, bold = bold, keep = true); text(amount, TicketAlignment.RIGHT, bold, keep) }
            }
            text("${receipt.store.code} · ${receipt.store.name}", TicketAlignment.CENTER, true)
            if (receipt.store.address.isNotBlank()) text(receipt.store.address, TicketAlignment.CENTER)
            if (receipt.store.phone.isNotBlank()) text("Teléfono: ${receipt.store.phone}", TicketAlignment.CENTER)
            text(if (receipt.itemsAvailable) "COMPROBANTE DE VENTA" else "RESUMEN DE VENTA", TicketAlignment.CENTER, true)
            text(receipt.reference, TicketAlignment.CENTER, true)
            if (receipt.status == "ANULADA") text("VENTA ANULADA", TicketAlignment.CENTER, true)
            text("Fecha: ${receipt.localDate}")
            receipt.cashierName?.takeIf(String::isNotBlank)?.let { text("Cajero: $it") }
            text("Canal: ${if (receipt.channel == "WEB") "Web" else "Tienda (POS)"}")
            text("Pago: ${displayValue(receipt.paymentMethod)}")
            text("-".repeat(width))
            if (!receipt.itemsAvailable) text("Detalle de productos no disponible en el historial del servidor")
            else {
                text("Cant. Producto")
                pair("Precio unitario", "Subtotal")
                receipt.items.forEach { item ->
                    text("${item.quantity} x ${item.name}", keep = true)
                    pair("S/ ${formatCents(item.unitPriceCents)}", "S/ ${formatCents(item.subtotalCents)}")
                }
            }
            text("-".repeat(width), keep = true)
            pair("TOTAL", "S/ ${formatCents(receipt.totalCents)}", true, keep = true)
            if (receipt.paymentMethod == "MIXTO") {
                pair("Efectivo", "S/ ${formatCents(receipt.cashCents)}", keep = true)
                pair("Otros medios", "S/ ${formatCents(Math.subtractExact(receipt.totalCents, receipt.cashCents))}", keep = true)
            }
            text("Gracias por tu compra", TicketAlignment.CENTER)
        }
    }
    fun aligned(line: TicketLine, columns: Int): String = when (line.alignment) {
        TicketAlignment.LEFT -> line.text
        TicketAlignment.RIGHT -> line.text.padStart(columns)
        TicketAlignment.CENTER -> " ".repeat((columns - line.text.length).coerceAtLeast(0) / 2) + line.text
    }
    /** Standard PC850 (ESC t 2): preserves Spanish accents on common ESC/POS printers. */
    fun escPos(receipt: SaleReceipt, paper: TicketPaper): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        fun command(vararg bytes: Int) { bytes.forEach { output.write(it) } }
        command(27, 64) // ESC @
        command(27, 116, 2) // PC850
        command(27, 77, 0) // Font A: 32 columns / 48 columns at the configured paper width.
        lines(receipt, paper).forEach { line ->
            command(27, 97, when(line.alignment) { TicketAlignment.LEFT -> 0; TicketAlignment.CENTER -> 1; TicketAlignment.RIGHT -> 2 })
            command(27, 69, if (line.bold) 1 else 0)
            output.write(encoded(line.text))
            command(10)
        }
        command(27, 69, 0, 27, 97, 0, 27, 100, 4) // Reset style and feed.
        command(29, 86, 1) // Partial cut; devices without a cutter ignore it.
        return output.toByteArray()
    }
}

class ReceiptArchive(private val local: LocalStore) {
    private val gson = Gson()
    private fun key(scope: DraftScope, id: String) = scope.key("receipt_") + "_" + MessageDigest.getInstance("SHA-256").digest(id.toByteArray()).joinToString("") { "%02x".format(it) }
    fun save(scope: DraftScope, receipt: SaleReceipt) {
        require(scope.storeId == receipt.store.id && receipt.itemsAvailable) { "Solo se archivan comprobantes completos de esta sucursal" }
        local.write(key(scope, receipt.id), gson.toJson(receipt.validated()))
    }
    fun load(scope: DraftScope, id: String): SaleReceipt? = local.read(key(scope, id))?.let { gson.fromJson(it, SaleReceipt::class.java).validated() }
}

interface ReceiptOutput {
    suspend fun print(receipt: SaleReceipt, paper: TicketPaper): String
    suspend fun exportPdf(receipt: SaleReceipt, paper: TicketPaper): String
}

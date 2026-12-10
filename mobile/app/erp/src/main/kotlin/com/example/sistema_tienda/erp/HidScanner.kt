package com.example.sistema_tienda.erp

/** Monotonic timestamps, key-down only. Slow typing, controls and overlong frames never form a scan. */
class HidScannerAccumulator(
    private val maxGapMillis: Long = 60,
    private val maxAverageMillis: Long = 35,
    private val minLength: Int = 3,
    private val maxLength: Int = 128,
) {
    private val buffer = StringBuilder()
    private var firstAt = 0L
    private var lastAt = 0L
    private var characters = 0
    private var overflow = false
    val isEmpty get() = buffer.isEmpty()
    fun startsNewFrame(atMillis: Long) = characters == 0 || atMillis < lastAt || atMillis - lastAt > maxGapMillis
    fun reset() { buffer.setLength(0); characters = 0; overflow = false }
    fun finish(atMillis: Long, requiredLength: Int = minLength): String? {
        val scan = buffer.toString().takeIf {
            !overflow && characters >= requiredLength && atMillis >= lastAt && atMillis - lastAt <= maxGapMillis &&
                lastAt - firstAt <= maxAverageMillis * (characters - 1)
        }
        reset()
        return scan
    }
    fun input(codePoint: Int, atMillis: Long, repeated: Boolean = false): String? {
        if (repeated) return null
        if (codePoint == 10 || codePoint == 13) return finish(atMillis)
        if (!Character.isValidCodePoint(codePoint) || Character.isISOControl(codePoint)) { reset(); return null }
        if (characters > 0 && (atMillis < lastAt || atMillis - lastAt > maxGapMillis)) reset()
        if (characters == 0) firstAt = atMillis
        lastAt = atMillis
        characters++
        if (characters > maxLength) { overflow = true; return null }
        buffer.appendCodePoint(codePoint)
        return null
    }
}

fun exactScannedProduct(products: List<Product>, code: String): Product {
    val matches = products.filter { it.is_active && it.is_configured && it.sale_price_cents != null && (it.barcode == code || it.sku == code) }.distinctBy { it.id }
    require(matches.size <= 1) { "El código coincide con varios productos. Revisa el catálogo de esta sucursal" }
    return matches.singleOrNull() ?: throw IllegalArgumentException("Código no encontrado en esta sucursal")
}

fun addScannedProduct(draft: SaleDraft, product: Product): SaleDraft {
    check(draft.editable) { "Finaliza o verifica la venta pendiente antes de agregar productos" }
    require(product.is_active && product.is_configured && product.sale_price_cents != null) { "Código no encontrado en esta sucursal" }
    val inCart = draft.cart.firstOrNull { it.product.id == product.id }?.quantity ?: 0
    require(product.stock > 0 && inCart < product.stock) { "Stock insuficiente para ${product.name}" }
    val fresh = draft.copy(cart = draft.cart.map { if (it.product.id == product.id) it.copy(product = product) else it })
    return fresh.add(product)
}

suspend fun ErpClient.findScannedProduct(code: String): Product {
    require(code.isNotBlank() && code.length <= 64) { "Código no encontrado en esta sucursal" }
    val escaped = code.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
    var offset = 0
    val matches = mutableListOf<Product>()
    do {
        val (page, total) = products(escaped, offset)
        matches += page.filter { it.barcode == code || it.sku == code }
        offset += page.size
        if (page.isEmpty() || offset >= total) break
        check(offset <= 999970) { "No se pudo completar la búsqueda. Revisa el código del producto" }
    } while (true)
    return exactScannedProduct(matches, code)
}

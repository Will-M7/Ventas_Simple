package com.example.sistema_tienda.erp

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.annotations.SerializedName
import java.security.MessageDigest
import java.util.UUID

/** Decimal input with at most two places. No rounding and no floating point. */
fun parseAmountToCents(value: String): Long? {
    val text = value.trim().replace(',', '.')
    if (!text.matches(Regex("[+-]?[0-9]+(?:\\.[0-9]{1,2})?"))) return null
    val negative = text.startsWith('-')
    val unsigned = text.removePrefix("-").removePrefix("+")
    val parts = unsigned.split('.')
    val digits =
        (parts[0] + parts.getOrElse(1) { "" }.padEnd(2, '0')).trimStart('0').ifEmpty { "0" }
    return ((if (negative) "-" else "") + digits).toLongOrNull()
}

fun formatCents(value: Long): String {
    val digits = value.toString().removePrefix("-").padStart(3, '0')
    return (if (value < 0) "-" else "") + digits.dropLast(2) + "." + digits.takeLast(2)
}

data class ErpUser(
    val id: String,
    val username: String,
    val full_name: String,
    val system_role: String,
    val is_root_admin: Boolean = false,
    val global_screens: List<String>? = null,
    val global_role_id: String? = null,
    val has_google_linked: Boolean = false,
    val google_email: String? = null,
)

data class AccessibleStore(
    @SerializedName(value = "id", alternate = ["store_id"]) val id: String,
    @SerializedName(value = "code", alternate = ["store_code"]) val code: String,
    @SerializedName(value = "name", alternate = ["store_name"]) val name: String,
    val role_id: String? = null,
    val role_name: String? = null,
    val permissions: List<String> = emptyList(),
)

data class LoginResponse(
    val token: String,
    val expires_in: Long,
    val user: ErpUser,
    val accessible_stores: List<AccessibleStore>,
)

data class Session(
    val origin: String,
    val login: LoginResponse,
    val activeStoreId: String? = null,
    val expiresAtEpochSeconds: Long = 0,
) {
    val store
        get() = login.accessible_stores.firstOrNull { it.id == activeStoreId }

    val checker
        get() = PermissionChecker(login.user.system_role, store?.permissions.orEmpty(), login.user.global_screens, login.user.is_root_admin)
}

class PermissionChecker(
    private val systemRole: String,
    private val permissions: Collection<String>,
    private val globalScreens: Collection<String>? = null,
    private val root: Boolean = false,
) {
    fun isSuperAdmin() = systemRole == "SUPER_ADMIN"

    fun isEconomista() = systemRole == "ECONOMISTA"

    fun isGlobal() = isSuperAdmin() || isEconomista()

    fun hasGlobalScreen(screen: String): Boolean = when {
        root && isSuperAdmin() -> screen in GLOBAL_SCREEN_TITLES
        isEconomista() -> screen == "finanzas_globales"
        isSuperAdmin() -> screen in (globalScreens ?: GLOBAL_SCREEN_TITLES.keys)
        else -> false
    }

    fun can(key: String): Boolean = when (key) {
        "accounting.adjustments", "accounting.close", "accounting.periods", "accounting.journal" -> hasGlobalScreen("finanzas_globales")
        "governance.economistas" -> hasGlobalScreen("usuarios") || isEconomista()
        "stores.manage" -> hasGlobalScreen("sucursales")
        else -> when {
            isSuperAdmin() -> when (key) {
                "tienda.gestionar_roles", "tienda.gestionar_usuarios" -> hasGlobalScreen("usuarios")
                "gastos.ver" -> hasGlobalScreen("sucursales") || hasGlobalScreen("auditoria") || hasGlobalScreen("finanzas_globales")
                "dashboard.finanzas_tienda", "dashboard.consolidado_global" -> hasGlobalScreen("finanzas_globales")
                in STRUCTURAL_PERMISSIONS -> hasGlobalScreen("sucursales")
                else -> false
            }
            isEconomista() -> key.startsWith("dashboard.") && key in OPERATIONAL_PERMISSIONS || key in ECONOMIST_READ
            else -> key in OPERATIONAL_PERMISSIONS && key in permissions
        }
    }

    companion object {
        val STRUCTURAL_PERMISSIONS =
            setOf(
                "inventario.ingresar_compra", "gastos.ver", "gastos.registrar",
                "productos.ver",
                "productos.crear",
                "productos.editar_global",
                "tienda.gestionar_roles",
                "tienda.gestionar_usuarios",
                "dashboard.operativo_tienda",
                "inventario.ver", "inventario.ver_kardex", "inventario.ajustar", "tienda.gestionar_precios",
            )
        val ECONOMIST_READ =
            setOf(
                "caja.ver_historial",
                "inventario.ver",
                "inventario.ver_kardex",
                "productos.ver",
                "personal.ver",
            )
        val OPERATIONAL_PERMISSIONS =
            setOf(
                "gastos.ver", "gastos.registrar",
                "pos.vender",
                "pos.anular_venta",
                "pos.ver_pedidos_web",
                "caja.abrir_cerrar",
                "caja.registrar_gasto",
                "caja.ver_historial",
                "productos.ver",
                "productos.crear",
                "productos.editar_global",
                "inventario.ver",
                "inventario.ingresar_compra",
                "inventario.ajustar",
                "inventario.ver_kardex",
                "tienda.gestionar_precios",
                "tienda.gestionar_roles",
                "tienda.gestionar_usuarios",
                "personal.ver",
                "personal.registrar_pago",
                "dashboard.operativo_tienda",
                "dashboard.finanzas_tienda",
                "dashboard.consolidado_global",
                "pos.aplicar_descuento",
            )
    }
}

data class Product(
    val id: String,
    val sku: String,
    val name: String,
    val barcode: String? = null,
    val brand: String? = null,
    val description: String? = null,
    val category_id: String? = null,
    val image_path: String? = null,
    val is_active: Boolean = true,
    val is_configured: Boolean = false,
    val sale_price_cents: Long? = null,
    val average_cost_cents: Long? = null,
    val stock: Int = 0,
    val min_stock: Int? = null,
    val is_available_web: Boolean? = null,
    val internal_code: String? = null,
)

data class CartLine(val product: Product, val quantity: Int)

enum class PaymentMethod {
    EFECTIVO,
    YAPE_PLIN,
    TARJETA,
    TRANSFERENCIA,
    MIXTO,
}

data class PendingSale(val operationId: String, val payload: String, val customerPhone: String? = null)

data class SaleDraft(val cart: List<CartLine> = emptyList(), val pending: PendingSale? = null) {
    val editable
        get() = pending == null

    val totalCents: Long
        get() =
            cart.fold(0L) { sum, line ->
                Math.addExact(
                    sum,
                    Math.multiplyExact(
                        requireNotNull(line.product.sale_price_cents),
                        line.quantity.toLong(),
                    ),
                )
            }

    fun add(product: Product): SaleDraft {
        if (
            !editable ||
                !product.is_active ||
                !product.is_configured ||
                product.sale_price_cents == null ||
                product.stock <= 0
        )
            return this
        val previous = cart.firstOrNull { it.product.id == product.id }
        if (previous != null && previous.quantity >= product.stock) return this
        val next =
            if (previous == null) cart + CartLine(product, 1)
            else
                cart.map {
                    if (it.product.id == product.id) it.copy(quantity = it.quantity + 1) else it
                }
        return SaleDraft(next).also { it.totalCents }
    }

    fun decrease(id: String) =
        if (!editable) this
        else
            SaleDraft(
                cart.mapNotNull {
                    if (it.product.id != id) it
                    else if (it.quantity > 1) it.copy(quantity = it.quantity - 1) else null
                }
            )

    fun remove(id: String) = if (editable) SaleDraft(cart.filterNot { it.product.id == id }) else this

    fun begin(
        method: PaymentMethod,
        cashSessionId: String?,
        cashCents: Long?,
        customer: SaleCustomer = SaleCustomer(),
        phone: String = "",
        newId: () -> String = { UUID.randomUUID().toString() },
    ): SaleDraft {
        if (pending != null) return this
        require(cart.isNotEmpty()) { "Agrega productos" }
        if (method == PaymentMethod.EFECTIVO || method == PaymentMethod.MIXTO) {
            require(!cashSessionId.isNullOrBlank()) { "Abre tu caja antes de vender en efectivo" }
        }
        cashSessionId?.let(UUID::fromString)
        if (method == PaymentMethod.MIXTO)
            require(cashCents != null && cashCents in 0..totalCents) {
                "El efectivo mixto debe estar entre cero y el total"
            }
        val operationId = newId().also { UUID.fromString(it) }
        val body =
            JsonObject().apply {
                addProperty("operation_id", operationId)
                addProperty("payment_method", method.name)
                if (cashSessionId != null) addProperty("cash_session_id", cashSessionId)
                if (method == PaymentMethod.MIXTO) addProperty("cash_amount_cents", cashCents)
                add(
                    "items",
                    Gson()
                        .toJsonTree(
                            cart.map {
                                mapOf("product_id" to it.product.id, "quantity" to it.quantity)
                            }
                        ),
                )
                customer.writeTo(this)
            }
        return copy(pending = PendingSale(operationId, body.toString(), phone.trim().takeIf { customer.type == "PERSONA" && it.isNotBlank() }))
    }

    fun validated(): SaleDraft {
        require(cart.size <= 1000 && cart.map { it.product.id }.distinct().size == cart.size)
        cart.forEach {
            UUID.fromString(it.product.id)
            require(
                it.quantity > 0 &&
                    it.quantity <= it.product.stock &&
                    it.product.is_configured &&
                    it.product.is_active &&
                    (it.product.sale_price_cents ?: -1L) >= 0
            )
        }
        totalCents
        pending?.let {
            UUID.fromString(it.operationId)
            val body = com.google.gson.JsonParser.parseString(it.payload).asJsonObject
            require(body["operation_id"].asString == it.operationId)
            require(body.getAsJsonArray("items").size() == cart.size)
            body.getAsJsonArray("items").forEachIndexed { index, item ->
                require(
                    item.asJsonObject["product_id"].asString == cart[index].product.id &&
                        item.asJsonObject["quantity"].asInt == cart[index].quantity
                )
            }
            val rebuilt =
                SaleDraft(cart).begin(
                    PaymentMethod.valueOf(body["payment_method"].asString),
                    body.string("cash_session_id").ifBlank { null },
                    body.long("cash_amount_cents"),
                    SaleCustomer.fromBody(body),
                ) {
                    it.operationId
                }
            require(com.google.gson.JsonParser.parseString(rebuilt.pending!!.payload) == body)
        }
        return this
    }
}

interface LocalStore {
    fun read(key: String): String?

    /** Must be durable before returning, or throw. */
    fun write(key: String, value: String?)
}

data class DraftScope(val serverUrl: String, val userId: String, val storeId: String) {
    fun key(prefix: String = "sale_"): String =
        prefix +
            MessageDigest.getInstance("SHA-256")
                .digest(listOf(serverUrl, userId, storeId).joinToString("\u0000").toByteArray())
                .joinToString("") { "%02x".format(it) }
}

class DraftStore(private val local: LocalStore) {
    private val gson = Gson()

    fun load(scope: DraftScope): SaleDraft =
        local.read(scope.key())?.let {
            try {
                gson.fromJson(it, SaleDraft::class.java).validated()
            } catch (e: Exception) {
                throw IllegalStateException(
                    "Borrador dañado. Revisa las ventas antes de repetir el cobro.",
                    e,
                )
            }
        } ?: SaleDraft()

    fun save(scope: DraftScope, draft: SaleDraft) =
        local.write(scope.key(), gson.toJson(draft.validated()))
}

package com.example.sistema_tienda.erp

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Elevation is memory-only, bound to the current session, and never extends its lifetime. */
class ElevationManager {
    private var value: String? = null
    private var until: Long = 0
    private val mutex = Mutex()
    private var answer: CompletableDeferred<Boolean>? = null
    private val requested = MutableStateFlow(false)
    val challenge = requested.asStateFlow()
    @Synchronized fun remainingSeconds() = (until - System.currentTimeMillis() / 1000).coerceAtLeast(0)
    @Synchronized fun token(): String? = value?.takeIf { remainingSeconds() > 0 }
    @Synchronized fun accept(token: String, expires: Long) { value = token; until = expires }
    @Synchronized fun invalidate() { value = null; until = 0 }
    @Synchronized fun finish(success: Boolean) { answer?.complete(success) }
    @Synchronized fun clear() { invalidate(); finish(false); requested.value = false }
    suspend fun requireActive() = mutex.withLock {
        if (token() != null) return@withLock
        val pending = CompletableDeferred<Boolean>()
        synchronized(this) { answer = pending; requested.value = true }
        try {
            check(pending.await() && token() != null) { "Confirmación cancelada. Puedes volver a intentarlo" }
        } finally {
            synchronized(this) { answer = null; requested.value = false }
        }
    }
}

interface BiometricCredentials {
    fun available(): Boolean
    fun enabled(): Boolean
    suspend fun save(password: String)
    suspend fun unlock(): String
    fun clear()
}

val screenPermissions = linkedMapOf(
    "Pantalla de Ventas (POS)" to listOf("pos.vender", "productos.ver"),
    "Anulación de Ventas" to listOf("pos.anular_venta"),
    "Pedidos Web de Clientes" to listOf("pos.ver_pedidos_web"),
    "Control de Caja y Gastos" to listOf("caja.abrir_cerrar", "caja.registrar_gasto", "caja.ver_historial"),
    "Inventario, Compras y Kardex" to listOf("inventario.ver", "inventario.ingresar_compra", "inventario.ajustar", "inventario.ver_kardex", "productos.ver"),
    "Catálogo y Precios de Tienda" to listOf("productos.ver", "productos.crear", "productos.editar_global", "tienda.gestionar_precios"),
    "Pagos al Personal" to listOf("personal.ver", "personal.registrar_pago"),
    "Panel Operativo de Tienda" to listOf("dashboard.operativo_tienda"),
)

fun displayValue(value: String): String = when(value) {
    "stores.create" -> "Creación de sucursal"
    "stores.update" -> "Edición de sucursal"
    "users.create" -> "Creación de usuario"
    "users.update" -> "Edición de usuario"
    "users.status" -> "Cambio de actividad de usuario"
    "users.delete" -> "Baja de usuario"
    "users.reset_password" -> "Restablecimiento de contraseña"
    "roles.create" -> "Creación de rol"
    "roles.update" -> "Edición de rol"
    "roles.delete" -> "Retiro de rol"
    "assignments.create" -> "Asignación a sucursal"
    "assignments.update" -> "Cambio de asignación"
    "products.create" -> "Creación de producto"
    "products.update" -> "Edición de producto"
    "products.image" -> "Cambio de imagen de producto"
    "categories.create" -> "Creación de categoría"
    "store_products.configure" -> "Configuración de precio y disponibilidad"
    "cash.open" -> "Apertura de caja"
    "cash.close" -> "Cierre de caja"
    "cash.expense" -> "Registro de gasto de caja"
    "sales.void" -> "Anulación de venta"
    "web_orders.status" -> "Cambio de estado de pedido web"
    "web_orders.expire" -> "Vencimiento de pedido web"
    "PEDIDO_WEB" -> "Pedido web"
    "ANULACION_VENTA" -> "Anulación de venta"
    "auth.change_password" -> "Cambio de contraseña propia"
    "NONE" -> "Colaborador"
    "SUPER_ADMIN" -> "Administrador General"
    "ECONOMISTA" -> "Economista"
    "POS" -> "Venta en tienda"
    "WEB" -> "Venta web"
    "YAPE_PLIN" -> "Yape o Plin"
    "AJUSTE_INVENTARIO" -> "Ajuste de inventario"
    "APERTURA_CAJA" -> "Apertura de caja"
    "CIERRE_CAJA" -> "Cierre de caja"
    "ADMINISTRACION" -> "Cambios administrativos"
    "AJUSTE_CONTABLE" -> "Ajuste contable"
    "PAGO_PERSONAL" -> "Pago al personal"
    "GASTO_CAJA" -> "Gasto de caja"
    in PermissionChecker.OPERATIONAL_PERMISSIONS -> screenPermissions.entries.firstOrNull { value in it.value }?.key ?: "Gestión de tienda"
    else -> if (value.matches(Regex("[A-Z_]+"))) value.lowercase().replace('_', ' ').replaceFirstChar { it.uppercase() } else value
}

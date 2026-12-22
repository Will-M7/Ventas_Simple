package com.example.sistema_tienda.erp

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

@Composable
internal fun Panel(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    OutlinedCard(
        modifier.fillMaxWidth(),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        colors =
            CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(
            Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            content = content,
        )
    }
}

@Composable
internal fun Metric(label: String, value: Long?, modifier: Modifier = Modifier, index: Int = 0) {
    Panel(modifier.enter(index)) {
        Text(
            label,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (value != null) StoreNumber(value, style = MaterialTheme.typography.headlineSmall, countIn = true)
        else Text("No disponible", style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
internal fun StateLabel(text: String, error: Boolean = false, success: Boolean = false, warning: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    val dark = colors.surface == Mayis.Dark.surface
    val (background, foreground) = when {
        error -> colors.errorContainer to colors.onErrorContainer
        success -> if (dark) Color(0xFF18372C) to Color(0xFFA6DCC6) else Mayis.SuccessBg to Mayis.Success
        warning -> if (dark) Color(0xFF382D18) to Color(0xFFE8C885) else Mayis.WarningBg to Mayis.Warning
        else -> colors.surfaceContainerHigh to colors.onSurface
    }
    Surface(color = background, contentColor = foreground, shape = MaterialTheme.shapes.small) {
        Row(Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            if (success && !error) SuccessMark()
            Text(text, style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
internal fun InlineMessage(text: String, error: Boolean = false) {
    Surface(
        color =
            if (error) MaterialTheme.colorScheme.errorContainer
            else MaterialTheme.colorScheme.surfaceContainer,
        shape = MaterialTheme.shapes.medium,
    ) {
        Text(
            text,
            Modifier.fillMaxWidth().padding(12.dp),
            style = MaterialTheme.typography.bodyMedium,
            color =
                if (error) MaterialTheme.colorScheme.onErrorContainer
                else MaterialTheme.colorScheme.onSurface,
        )
    }
}

internal fun operationImpact(action: ActionSpec, values: Map<String, String>): String? =
    when {
        action.method == "DELETE" && action.path.startsWith("global-roles/") ->
            "Se eliminará el rol global. Sus cuentas perderán las pantallas asignadas y necesitarán una nueva asignación."
        action.method == "DELETE" && action.path.endsWith("google-link") ->
            "La cuenta dejará de ingresar y recuperar su contraseña con Google. Se cerrarán sus sesiones actuales."
        action.kind == "void" ->
            "Se anulará la venta, se devolverán sus existencias y se registrará un contra-asiento. Si hubo efectivo, la caja original debe seguir abierta y tener fondos."
        action.path.endsWith("periods/close") ->
            "El período seleccionado quedará cerrado. No podrán registrarse nuevas operaciones financieras en ese mes y alcance. No se puede reabrir desde esta aplicación."
        action.path.endsWith("/close") ->
            "El turno quedará cerrado y ya no admitirá ventas ni gastos. El servidor calculará el efectivo esperado y la diferencia frente al efectivo contado."
        values["is_active"] == "false" ->
            "Se desactivará este registro. Si es un usuario se revocará su sesión; si es una tienda o rol, sus operaciones y accesos dejarán de estar disponibles."
        action.method == "DELETE" ->
            "El registro se retirará. Si el rol tiene asignaciones se desactivará; si no tiene uso, se eliminará."
        action.path.endsWith("/status") && values["status"] == "CANCELADO" ->
            "El pedido pendiente se cancelará. Esta acción no devuelve pagos externos."
        else -> null
    }

internal val operationalOrderStates =
    listOf("PAGADO_RESERVADO", "LISTO_RECOJO", "PENDIENTE_PAGO", "ENTREGADO", "HISTORIAL")

internal fun nextOrderAction(status: String, canSell: Boolean): String? =
    when (status) {
        "PAGADO_RESERVADO" -> "Marcar Listo para Recojo"
        "LISTO_RECOJO" -> "Confirmar Entrega al Cliente"
        "PENDIENTE_PAGO" -> if (canSell) "Confirmar Pago Manual" else null
        else -> null
    }

internal fun lowStock(product: Product) = product.min_stock?.let { product.stock <= it } ?: false

internal fun cashDifference(declared: Long, expected: Long) = Math.subtractExact(declared, expected)

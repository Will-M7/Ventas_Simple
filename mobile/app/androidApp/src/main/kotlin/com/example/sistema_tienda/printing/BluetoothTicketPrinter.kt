package com.example.sistema_tienda.printing

import android.Manifest
import android.app.AlertDialog
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.example.sistema_tienda.data.local.UserPreferencesManager
import com.example.sistema_tienda.erp.SaleReceipt
import com.example.sistema_tienda.erp.TicketFormatter
import com.example.sistema_tienda.erp.TicketPaper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.UUID
import kotlin.concurrent.thread
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Paired Classic Bluetooth SPP printers. No background discovery or permission prompts on startup. */
class BluetoothTicketPrinter(private val context: Context, private val preferences: UserPreferencesManager) {
    data class Printer(val address: String, val name: String)
    fun printers(): List<Printer> {
        if (Build.VERSION.SDK_INT >= 31 && ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) return emptyList()
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return emptyList()
        if (!adapter.isEnabled) return emptyList()
        val last = preferences.read("ticket_bluetooth_printer")
        return adapter.bondedDevices.map { Printer(it.address, it.name ?: "Impresora Bluetooth") }.sortedWith(compareBy<Printer> { it.address != last }.thenBy { it.name })
    }
    suspend fun choose(printers: List<Printer>): Printer? = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { continuation ->
            val choices = printers.map { "${it.name}\n${it.address}" } + "Servicio de impresión de Android"
            val dialog = AlertDialog.Builder(context).setTitle("Elegir impresora")
                .setItems(choices.toTypedArray()) { _, index -> if (continuation.isActive) continuation.resume(printers.getOrNull(index)) }
                .setNegativeButton("Cancelar") { _, _ -> continuation.cancel() }
                .setOnCancelListener { continuation.cancel() }.create()
            continuation.invokeOnCancellation { dialog.dismiss() }
            dialog.show()
        }
    }
    suspend fun print(printer: Printer, receipt: SaleReceipt, paper: TicketPaper): String = withContext(Dispatchers.Main) {
        val adapter = requireNotNull(context.getSystemService(BluetoothManager::class.java)?.adapter) { "Bluetooth no disponible" }
        val payload = TicketFormatter.escPos(receipt, paper)
        try { withTimeout(15000) {
            suspendCancellableCoroutine<Unit> { continuation ->
                val socket = adapter.getRemoteDevice(printer.address).createRfcommSocketToServiceRecord(UUID.fromString("00001101-0000-1000-8000-00805F9B34FB"))
                continuation.invokeOnCancellation { runCatching { socket.close() } }
                thread(name = "Impresion-ticket", isDaemon = true) {
                    try {
                        adapter.cancelDiscovery()
                        socket.use {
                            it.connect()
                            it.outputStream.write(payload)
                            it.outputStream.flush()
                        }
                        if (continuation.isActive) continuation.resume(Unit)
                    } catch (error: Exception) {
                        runCatching { socket.close() }
                        if (continuation.isActive) continuation.resumeWithException(error)
                    }
                }
            }
        }
        } catch (error: kotlinx.coroutines.TimeoutCancellationException) {
            throw IllegalStateException("La impresora no respondió a tiempo. Revisa el ticket antes de reintentar", error)
        }
        preferences.write("ticket_bluetooth_printer", printer.address)
        "Ticket enviado a ${printer.name}"
    }
}

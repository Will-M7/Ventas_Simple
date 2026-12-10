package com.example.sistema_tienda.printing

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.print.*
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.example.sistema_tienda.data.local.UserPreferencesManager
import com.example.sistema_tienda.erp.*
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

class PrintPermissionGate(private val context: Context) {
    var launch: (Array<String>) -> Unit = {}
    private var pending: CancellableContinuation<Boolean>? = null
    fun complete(granted: Map<String, Boolean>) {
        pending?.takeIf { it.isActive }?.resume(granted.values.isNotEmpty() && granted.values.all { it })
        pending = null
    }
    suspend fun request(): Boolean = withContext(Dispatchers.Main) {
        if (Build.VERSION.SDK_INT < 31) return@withContext true
        val permissions = arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
        if (permissions.all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }) return@withContext true
        suspendCancellableCoroutine { continuation ->
            check(pending == null) { "Ya hay una solicitud de permiso pendiente" }
            pending = continuation
            continuation.invokeOnCancellation { pending = null }
            launch(permissions)
        }
    }
    fun cancel() { pending?.cancel(); pending = null }
}

data class AndroidPdfLayout(val width: Int = 420, val height: Int = 842, val left: Int = 20, val top: Int = 30, val right: Int = 20, val bottom: Int = 30) {
    fun fontSize(paper: TicketPaper) = minOf(10f, (width - left - right).coerceAtLeast(1) / (paper.columns * 0.6f)).coerceAtLeast(1f)
    fun rows(paper: TicketPaper) = ((height - top - bottom - 20) / (fontSize(paper) * 1.4f)).toInt().coerceAtLeast(1)
    companion object {
        fun from(attributes: PrintAttributes?): AndroidPdfLayout {
            val media = attributes?.mediaSize ?: return AndroidPdfLayout()
            val margins = attributes.minMargins ?: PrintAttributes.Margins.NO_MARGINS
            fun points(mils: Int) = (mils * 72.0 / 1000).toInt()
            return AndroidPdfLayout(points(media.widthMils), points(media.heightMils), points(margins.leftMils), points(margins.topMils), points(margins.rightMils), points(margins.bottomMils))
        }
    }
}

object AndroidTicketPdf {
    fun pageCount(receipt: SaleReceipt, paper: TicketPaper, layout: AndroidPdfLayout) = TicketPdf.pages(receipt, paper, layout.rows(paper)).size
    /** The system printer's media size and margins are honored. Long receipts retain every line. */
    fun write(receipt: SaleReceipt, paper: TicketPaper, output: java.io.OutputStream, ranges: Array<out PageRange> = arrayOf(PageRange.ALL_PAGES), layout: AndroidPdfLayout = AndroidPdfLayout(), cancelled: () -> Boolean = { false }): List<Int> {
        val pages = TicketPdf.pages(receipt, paper, layout.rows(paper))
        val written = mutableListOf<Int>()
        val document = PdfDocument()
        try {
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.BLACK }
            pages.forEachIndexed { index, lines ->
                if (cancelled()) throw java.util.concurrent.CancellationException()
                if (ranges.none { index in it.start..it.end }) return@forEachIndexed
                val page = document.startPage(PdfDocument.PageInfo.Builder(layout.width, layout.height, index + 1).create())
                try {
                    val font = layout.fontSize(paper)
                    val x = layout.left + (layout.width - layout.left - layout.right - paper.columns * font * 0.6f) / 2
                    paint.textSize = font
                    lines.forEachIndexed { row, line ->
                        paint.typeface = Typeface.create(Typeface.MONOSPACE, if (line.bold) Typeface.BOLD else Typeface.NORMAL)
                        page.canvas.drawText(TicketFormatter.aligned(line, paper.columns), x, layout.top + font + row * font * 1.4f, paint)
                    }
                    paint.typeface = Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL)
                    paint.textSize = minOf(8f, font)
                    page.canvas.drawText("Página ${index + 1} de ${pages.size}", layout.left.toFloat(), (layout.height - layout.bottom).toFloat(), paint)
                } finally { document.finishPage(page) }
                written += index
            }
            if (cancelled()) throw java.util.concurrent.CancellationException()
            check(written.isNotEmpty()) { "No hay páginas en el rango seleccionado" }
            document.writeTo(output)
        } finally { document.close() }
        return written
    }
}

class AndroidReceiptOutput(private val activity: Activity, private val preferences: UserPreferencesManager, private val permission: PrintPermissionGate) : ReceiptOutput {
    private val bluetooth = BluetoothTicketPrinter(activity, preferences)
    override suspend fun print(receipt: SaleReceipt, paper: TicketPaper): String = withContext(Dispatchers.Main) {
        if (activity.getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter != null && permission.request()) {
            val printers = bluetooth.printers()
            if (printers.isNotEmpty()) {
                val chosen = bluetooth.choose(printers)
                if (chosen != null) return@withContext bluetooth.print(chosen, receipt, paper)
            }
        }
        val manager = activity.getSystemService(Context.PRINT_SERVICE) as PrintManager
        manager.print(receipt.reference, TicketPrintAdapter(receipt, paper), PrintAttributes.Builder().setMediaSize(PrintAttributes.MediaSize.ISO_A5).setColorMode(PrintAttributes.COLOR_MODE_MONOCHROME).build())
        "Se abrió el servicio de impresión de Android"
    }
    override suspend fun exportPdf(receipt: SaleReceipt, paper: TicketPaper): String {
        val file = withContext(Dispatchers.IO) {
            val directory = File(activity.cacheDir, "comprobantes").apply { check(isDirectory || mkdirs()) }
            File.createTempFile("comprobante-", ".pdf", directory).also { file ->
                try { file.outputStream().use { AndroidTicketPdf.write(receipt, paper, it) } }
                catch (error: Exception) { file.delete(); throw error }
            }
        }
        return withContext(Dispatchers.Main) {
            val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.comprobantes", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "application/pdf"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "Comprobante ${receipt.reference}")
                clipData = ClipData.newRawUri("Comprobante de venta", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            activity.startActivity(Intent.createChooser(intent, "Abrir o compartir comprobante"))
            "PDF listo para abrir o compartir"
        }
    }
}

private class TicketPrintAdapter(private val receipt: SaleReceipt, private val paper: TicketPaper) : PrintDocumentAdapter() {
    private var layout = AndroidPdfLayout()
    private val worker = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
    override fun onLayout(oldAttributes: PrintAttributes?, newAttributes: PrintAttributes?, cancellationSignal: CancellationSignal?, callback: LayoutResultCallback, extras: Bundle?) {
        if (cancellationSignal?.isCanceled == true) { callback.onLayoutCancelled(); return }
        layout = AndroidPdfLayout.from(newAttributes)
        callback.onLayoutFinished(PrintDocumentInfo.Builder("${receipt.reference}.pdf").setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT).setPageCount(AndroidTicketPdf.pageCount(receipt, paper, layout)).build(), oldAttributes != newAttributes)
    }
    override fun onWrite(pages: Array<out PageRange>, destination: ParcelFileDescriptor, cancellationSignal: CancellationSignal, callback: WriteResultCallback) {
        val selectedLayout = layout
        worker.launch {
            try {
                val written = FileOutputStream(destination.fileDescriptor).use { AndroidTicketPdf.write(receipt, paper, it, pages, selectedLayout) { cancellationSignal.isCanceled } }
                withContext(Dispatchers.Main) { if (cancellationSignal.isCanceled) callback.onWriteCancelled() else callback.onWriteFinished(written.map { PageRange(it, it) }.toTypedArray()) }
            } catch (_: java.util.concurrent.CancellationException) { withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) { callback.onWriteCancelled() } }
            catch (_: Exception) { withContext(Dispatchers.Main) { callback.onWriteFailed("No se pudo preparar el comprobante para imprimir") } }
        }
    }
    override fun onFinish() { worker.cancel() }
}

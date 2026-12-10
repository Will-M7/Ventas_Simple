package com.example.sistema_tienda

import com.example.sistema_tienda.erp.*
import java.awt.Desktop
import java.awt.Font
import java.awt.Graphics2D
import java.awt.print.PageFormat
import java.awt.print.Printable
import java.awt.print.PrinterJob
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.swing.Swing
import kotlinx.coroutines.withContext

/** Uses the OS print queue/driver for both USB thermal printers and standard printers. */
class DesktopReceiptOutput : ReceiptOutput {
    override suspend fun print(receipt: SaleReceipt, paper: TicketPaper): String {
        val job = withContext(Dispatchers.Swing) {
            PrinterJob.getPrinterJob().apply {
                jobName = "Comprobante ${receipt.reference}"
                setPrintable(TicketPrintable(receipt, paper))
            }.takeIf { it.printDialog() }
        } ?: return "Impresión cancelada"
        withContext(Dispatchers.IO) { job.print() }
        return "Ticket enviado a la cola de impresión"
    }
    override suspend fun exportPdf(receipt: SaleReceipt, paper: TicketPaper): String = withContext(Dispatchers.IO) {
        val home = Path.of(System.getProperty("user.home"))
        val directory = listOf("Downloads", "Descargas", "Documents", "Documentos").map(home::resolve).firstOrNull(Files::isDirectory) ?: home.resolve("Downloads").also { Files.createDirectories(it) }
        val name = receipt.reference.replace(Regex("[^A-Za-z0-9_-]"), "_")
        val path = Files.createTempFile(directory, "Comprobante-$name-", ".pdf")
        try { Files.write(path, TicketPdf.bytes(receipt, paper)) }
        catch (error: Exception) { Files.deleteIfExists(path); throw error }
        val opened = runCatching {
            check(Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.OPEN))
            Desktop.getDesktop().open(path.toFile())
        }.isSuccess
        "PDF guardado en: $path" + if (opened) "" else "\nPuedes abrirlo desde esta carpeta"
    }
}

private class TicketPrintable(private val receipt: SaleReceipt, private val paper: TicketPaper) : Printable {
    override fun print(graphics: java.awt.Graphics, pageFormat: PageFormat, pageIndex: Int): Int {
        val sample = "0".repeat(paper.columns)
        val measuredWidth = maxOf(graphics.getFontMetrics(Font(Font.MONOSPACED, Font.PLAIN, 10)).stringWidth(sample), graphics.getFontMetrics(Font(Font.MONOSPACED, Font.BOLD, 10)).stringWidth(sample)).coerceAtLeast(1)
        val fontSize = (10 * minOf(1.0, pageFormat.imageableWidth / measuredWidth)).coerceAtLeast(1.0).toFloat()
        val rowHeight = fontSize * 1.4
        val perPage = ((pageFormat.imageableHeight - rowHeight) / rowHeight).toInt().coerceAtLeast(1)
        val pages = TicketPdf.pages(receipt, paper, perPage)
        val lines = pages.getOrNull(pageIndex) ?: return Printable.NO_SUCH_PAGE
        val g = graphics.create() as Graphics2D
        try {
            g.translate(pageFormat.imageableX, pageFormat.imageableY)
            g.color = java.awt.Color.BLACK
            lines.forEachIndexed { index, line ->
                g.font = Font(Font.MONOSPACED, if (line.bold) Font.BOLD else Font.PLAIN, 10).deriveFont(fontSize)
                g.drawString(TicketFormatter.aligned(line, paper.columns), 0f, ((index + 1) * rowHeight).toFloat())
            }
        } finally { g.dispose() }
        return Printable.PAGE_EXISTS
    }
}

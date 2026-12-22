package com.example.sistema_tienda.erp

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.google.zxing.oned.Code128Writer
import com.google.zxing.oned.EAN13Writer
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

enum class LabelFormat(val title: String) { CODE128("Code-128"), EAN13("EAN-13") }

class BarcodeLabel(val name: String, val value: String, val modules: BooleanArray, val priceCents: Long = 0) {
    val priceText get() = "S/ ${formatCents(priceCents)}"
    fun bars(): List<IntRange> = buildList {
        var start = -1
        for (index in modules.indices) {
            if (modules[index] && start < 0) start = index
            if (!modules[index] && start >= 0) {
                add(start until index)
                start = -1
            }
        }
        if (start >= 0) add(start until modules.size)
    }
}

private val barcodeRandom = SecureRandom()
internal fun eanCheckDigit(body: String): Int {
    require(body.matches(Regex("[0-9]{12}"))) { "EAN-13 admite 12 o 13 dígitos" }
    val sum = body.mapIndexed { i, digit -> (digit - '0') * if (i % 2 == 0) 1 else 3 }.sum()
    return (10 - sum % 10) % 10
}

internal fun generatedBarcode(format: LabelFormat): String = when (format) {
    LabelFormat.CODE128 -> "P-" + List(10) { barcodeRandom.nextInt(36).digitToChar(36) }.joinToString("").uppercase(Locale.ROOT)
    LabelFormat.EAN13 -> {
        val body = "2" + List(11) { barcodeRandom.nextInt(10) }.joinToString("")
        body + eanCheckDigit(body)
    }
}

internal fun barcodeLabel(name: String, raw: String, format: LabelFormat, priceCents: Long = 0): BarcodeLabel {
    val input = raw.trim()
    val value: String
    val pattern: BooleanArray
    when (format) {
        LabelFormat.CODE128 -> {
            require(input.length in 1..64 && input.all { it in ' '..'~' }) { "Code-128 admite hasta 64 caracteres ASCII imprimibles" }
            value = input
            pattern = if (value.matches(Regex("[0-9]{8}")) && validEan(value)) com.google.zxing.oned.EAN8Writer().encode(value) else Code128Writer().encode(value)
        }
        LabelFormat.EAN13 -> {
            require(input.matches(Regex("[0-9]{12,13}"))) { "EAN-13 admite 12 o 13 dígitos" }
            val correct = input.take(12) + eanCheckDigit(input.take(12))
            require(input.length == 12 || input == correct) { "El dígito de control EAN-13 no coincide" }
            value = correct
            pattern = EAN13Writer().encode(value)
        }
    }
    val margin = 12 // quiet zone on each side
    val modules = BooleanArray(pattern.size + margin * 2)
    pattern.copyInto(modules, destinationOffset = margin)
    return BarcodeLabel(name.trim().ifBlank { "Producto" }, value, modules, priceCents)
}

internal fun barcodeLabelPdf(labels: List<BarcodeLabel>): ByteArray {
    require(labels.isNotEmpty() && labels.size <= 100)
    val columns = if (labels.any { it.modules.size > 360 }) 1 else 2
    val pages = labels.chunked(columns * 8)
    val objects = mutableListOf<String>()
    objects += "<< /Type /Catalog /Pages 2 0 R >>"
    objects += "<< /Type /Pages /Count ${pages.size} /Kids [${pages.indices.joinToString(" ") { "${4 + it * 2} 0 R" }}] >>"
    objects += "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >>"
    val encoding = charset("windows-1252")
    fun pdfText(value: String) = value.filterNot(Char::isISOControl).replace("\\", "\\\\").replace("(", "\\(").replace(")", "\\)")
    fun measure(value: Double) = String.format(Locale.ROOT, "%.4f", value)
    pages.forEachIndexed { pageIndex, page ->
        val pageId = 4 + pageIndex * 2
        objects += "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] /Resources << /Font << /F1 3 0 R >> >> /Contents ${pageId + 1} 0 R >>"
        val content = buildString {
            page.forEachIndexed { index, label ->
                val width = 535.0 / columns
                val x = 30.0 + width * (index % columns)
                val y = 744 - index / columns * 96
                val module = minOf(1.7, (width - 22.0) / label.modules.size)
                val origin = x + (width - module * label.modules.size) / 2
                val name = pdfText(label.name.take(if (columns == 1) 80 else 42))
                append("BT /F1 11 Tf ${measure(x + 11)} ${y + 63} Td ($name) Tj ET\n")
                label.bars().forEach { bar ->
                    append("${measure(origin + bar.first * module)} ${y + 18} ${measure(bar.count() * module)} 38 re f\n")
                }
                append("BT /F1 9 Tf ${measure(x + 11)} ${y + 5} Td (${pdfText(label.priceText)}) Tj ET\n")
            }
        }
        objects += "<< /Length ${content.toByteArray(encoding).size} >>\nstream\n${content}endstream"
    }
    return ByteArrayOutputStream().apply {
        fun writeText(value: String) = write(value.toByteArray(encoding))
        writeText("%PDF-1.4\n")
        val offsets = objects.mapIndexed { index, obj ->
            size().also { writeText("${index + 1} 0 obj\n$obj\nendobj\n") }
        }
        val start = size()
        writeText("xref\n0 ${objects.size + 1}\n0000000000 65535 f \n")
        offsets.forEach { writeText(String.format(Locale.ROOT, "%010d 00000 n \n", it)) }
        writeText("trailer\n<< /Size ${objects.size + 1} /Root 1 0 R >>\nstartxref\n$start\n%%EOF\n")
    }.toByteArray()
}

@Composable
private fun BarcodePreview(label: BarcodeLabel) {
    Surface(color = Color.White, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(label.name, color = Color.Black, style = MaterialTheme.typography.titleMedium)
            Canvas(Modifier.fillMaxWidth().height(84.dp)) {
                val step = size.width / label.modules.size
                label.bars().forEach { bar ->
                    drawRect(Color.Black, Offset(bar.first * step, 0f), Size(bar.count() * step, size.height))
                }
            }
            Text(label.priceText, color = Color.Black, style = MaterialTheme.typography.headlineSmall, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
        }
    }
}

@Composable
internal fun ProductBarcodeDetails(name: String, code: String, priceCents: Long, platform: PlatformUi) {
    val label = remember(name, code, priceCents) {
        val ean = code.length == 13 && code.all(Char::isDigit) && runCatching { eanCheckDigit(code.take(12)) == code.last() - '0' }.getOrDefault(false)
        runCatching { barcodeLabel(name, code, if (ean) LabelFormat.EAN13 else LabelFormat.CODE128, priceCents) }.getOrNull()
    }
    if (label == null) {
        Text(code.ifBlank { "Sin código de barras" })
        return
    }
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    fun export(share: Boolean) {
        busy = true
        message = ""
        scope.launch {
            try {
                val bytes = platform.labelPng(label)
                val file = "codigo-" + code.replace(Regex("[^a-zA-Z0-9_-]"), "_") + ".png"
                if (share) requireNotNull(platform.shareLabel)(bytes, "image/png", file)
                else if (platform.downloadLabel != null) {
                    platform.downloadLabel.invoke(bytes, file)
                    message = "Código guardado en Pictures/SistemaTienda."
                } else if (platform.saveLabel(bytes, "image/png", file)) message = "Código guardado."
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { message = "No se pudo exportar el código de barras." }
            finally { busy = false }
        }
    }
    BarcodePreview(label)
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        TextButton(enabled = !busy, onClick = { export(false) }) { Text("Descargar") }
        if (platform.shareLabel != null) TextButton(enabled = !busy, onClick = { export(true) }) { Text("Compartir") }
    }
    if (message.isNotBlank()) Text(message)
}

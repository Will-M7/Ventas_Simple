package com.example.sistema_tienda.erp

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class LabelFormat(val title: String) { CODE128("Code-128"), EAN13("EAN-13") }

class BarcodeLabel(val name: String, val value: String, val modules: BooleanArray) {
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

internal fun barcodeLabel(name: String, raw: String, format: LabelFormat): BarcodeLabel {
    val input = raw.trim()
    val value: String
    val pattern: BooleanArray
    when (format) {
        LabelFormat.CODE128 -> {
            require(input.length in 1..64 && input.all { it in ' '..'~' }) { "Code-128 admite hasta 64 caracteres ASCII imprimibles" }
            value = input
            pattern = Code128Writer().encode(value)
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
    return BarcodeLabel(name.trim().ifBlank { "Producto" }, value, modules)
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
                append("BT /F1 9 Tf ${measure(x + 11)} ${y + 5} Td (${pdfText(label.value)}) Tj ET\n")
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
internal fun BarcodeLabelsScreen(api: ErpClient, platform: PlatformUi) {
    var format by remember { mutableStateOf(LabelFormat.CODE128) }
    var name by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var choosing by remember { mutableStateOf(false) }
    var sheet by remember { mutableStateOf<List<BarcodeLabel>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val computed = remember(name, code, format) { runCatching { barcodeLabel(name, code, format) } }
    val label = computed.getOrNull()
    fun export(pdf: Boolean, share: Boolean = false) {
        scope.launch {
            busy = true
            notice = ""
            error = ""
            try {
                val bytes = if (pdf) withContext(Dispatchers.Default) { barcodeLabelPdf(sheet.ifEmpty { listOf(requireNotNull(label)) }) }
                    else platform.labelPng(requireNotNull(label))
                val mime = if (pdf) "application/pdf" else "image/png"
                val filename = if (pdf) "planilla-etiquetas.pdf" else "codigo-de-barras.png"
                if (share) requireNotNull(platform.shareLabel)(bytes, mime, filename)
                else if (platform.saveLabel(bytes, mime, filename)) notice = "Archivo guardado."
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = e.message ?: "No se pudo exportar el archivo." }
            finally { busy = false }
        }
    }
    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item("fields") {
            LabeledChoice("Formato", format.name, LabelFormat.entries.map { it.name to it.title }, !busy) { format = LabelFormat.valueOf(it) }
            OutlinedTextField(name, { name = it.take(200) }, label = { Text("Nombre del producto") }, singleLine = true, enabled = !busy, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(code, { code = it.take(64) }, label = { Text("Código de barras") }, singleLine = true, enabled = !busy, modifier = Modifier.fillMaxWidth())
            TextButton(enabled = !busy, onClick = { choosing = !choosing }) { Text("Elegir producto") }
            if (choosing) ProductSearch(api, !busy, include = { it.is_active }, onPick = { product ->
                name = product.name
                code = product.barcode.orEmpty()
                format = if (code.length in 12..13 && runCatching { barcodeLabel(name, code, LabelFormat.EAN13) }.isSuccess) LabelFormat.EAN13 else LabelFormat.CODE128
                choosing = false
            })
            Button(enabled = !busy, onClick = { code = generatedBarcode(format) }) { Text("Generar código automático") }
        }
        if (label != null) item("preview") {
            Surface(color = Color.White, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(label.name, color = Color.Black, style = MaterialTheme.typography.titleMedium)
                    Canvas(Modifier.fillMaxWidth().height(84.dp)) {
                        val step = size.width / label.modules.size
                        label.bars().forEach { bar ->
                            drawRect(Color.Black, Offset(bar.first * step, 0f), Size(bar.count() * step, size.height))
                        }
                    }
                    Text(label.value, color = Color.Black)
                }
            }
            OutlinedButton(enabled = !busy, onClick = { export(false) }) { Text("Guardar PNG") }
            if (platform.shareLabel != null) OutlinedButton(enabled = !busy, onClick = { export(false, true) }) { Text("Compartir PNG") }
            OutlinedButton(enabled = !busy && sheet.size < 100, onClick = { sheet = sheet + label }) { Text("Agregar etiqueta a la planilla") }
        }
        if (label == null && code.isNotBlank()) item("invalid") { Text(computed.exceptionOrNull()?.message.orEmpty()) }
        item("pdf") {
            Button(enabled = !busy && (sheet.isNotEmpty() || label != null), onClick = { export(true) }) { Text("Guardar planilla PDF") }
            if (notice.isNotBlank()) Text(notice)
            if (error.isNotBlank()) InlineMessage(error, true)
        }
        itemsIndexed(sheet, key = { index, _ -> "label:$index" }) { index, item ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("${item.name} · ${item.value}", Modifier.weight(1f))
                TextButton(enabled = !busy, onClick = { sheet = sheet.filterIndexed { i, _ -> i != index } }) { Text("Quitar") }
            }
        }
    }
}

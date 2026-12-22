package com.example.sistema_tienda

import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.toComposeImageBitmap
import com.example.sistema_tienda.erp.*
import java.awt.Color
import java.awt.FileDialog
import java.awt.Font
import java.awt.Frame
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private fun chooseFile(title: String, mode: Int, filename: String? = null): File? {
    val dialog = FileDialog(null as Frame?, title, mode)
    return try {
        dialog.file = filename
        dialog.isVisible = true
        dialog.file?.let { File(dialog.directory, it) }
    } finally { dialog.dispose() }
}

@Composable
internal fun DesktopProductPhotoPicker(selected: (ByteArray, String) -> Unit) {
    var photo by remember { mutableStateOf<EditablePhoto?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    OutlinedButton(enabled = !busy && photo == null, onClick = {
        scope.launch {
            busy = true
            error = ""
            try {
                val file = chooseFile("Elegir imagen", FileDialog.LOAD)
                if (file != null) photo = withContext(Dispatchers.IO) { desktopPhoto(file) }
            } catch (e: CancellationException) { throw e }
            catch (_: OutOfMemoryError) { error = "No hay memoria suficiente para abrir esta imagen." }
            catch (e: Exception) { error = e.message ?: "No se pudo abrir la imagen." }
            finally { busy = false }
        }
    }) { Text("Elegir imagen") }
    if (error.isNotBlank()) InlineMessage(error, true)
    photo?.let { PhotoCropRotateDialog(it, { photo = null }) { bytes -> selected(bytes, "image/jpeg"); photo = null } }
}

private fun desktopPhoto(file: File): EditablePhoto {
    val input = requireNotNull(ImageIO.createImageInputStream(file)) { "No se pudo leer el archivo" }
    val bitmap = input.use {
        val readers = ImageIO.getImageReaders(it)
        require(readers.hasNext()) { "Selecciona una imagen JPG, PNG o WebP" }
        val reader = readers.next()
        try {
            require(reader.formatName.lowercase() in listOf("png", "jpeg", "jpg", "webp")) { "Selecciona una imagen JPG, PNG o WebP" }
            reader.input = it
            val sample = photoSampleSize(reader.getWidth(0), reader.getHeight(0))
            reader.read(0, reader.defaultReadParam.apply { setSourceSubsampling(sample, sample, 0, 0) })
        } finally { reader.dispose() }
    }
    return EditablePhoto(bitmap.toComposeImageBitmap()) { edit ->
        withContext(Dispatchers.Default) {
            val size = edit.rotatedSize(bitmap.width, bitmap.height)
            val turned = BufferedImage(size.width, size.height, BufferedImage.TYPE_INT_ARGB)
            turned.createGraphics().let { g ->
                try {
                    g.translate(size.width / 2.0, size.height / 2.0)
                    g.rotate(edit.turns * Math.PI / 2)
                    g.translate(-bitmap.width / 2.0, -bitmap.height / 2.0)
                    g.drawImage(bitmap, 0, 0, null)
                } finally { g.dispose() }
            }
            val crop = edit.pixels(bitmap.width, bitmap.height)
            val region = turned.getSubimage(crop.x, crop.y, crop.width, crop.height)
            var limit = PHOTO_MAX_EDGE
            var bytes: ByteArray
            do {
                val target = photoFit(crop.width, crop.height, limit)
                val result = BufferedImage(target.width, target.height, BufferedImage.TYPE_INT_RGB)
                result.createGraphics().let { g ->
                    try {
                        g.color = Color.WHITE
                        g.fillRect(0, 0, target.width, target.height)
                        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
                        g.drawImage(region, 0, 0, target.width, target.height, null)
                    } finally { g.dispose() }
                }
                val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
                bytes = try {
                    ByteArrayOutputStream().use { output ->
                        ImageIO.createImageOutputStream(output).use {
                            writer.output = it
                            writer.write(null, IIOImage(result, null, null), writer.defaultWriteParam.apply {
                                compressionMode = ImageWriteParam.MODE_EXPLICIT
                                compressionQuality = PHOTO_QUALITY / 100f
                            })
                        }
                        output.toByteArray()
                    }
                } finally { writer.dispose() }
                limit = limit * 3 / 4
            } while (bytes.size >= PHOTO_MAX_BYTES && limit >= 100)
            bytes
        }
    }
}

internal suspend fun desktopBarcodePng(label: BarcodeLabel): ByteArray = withContext(Dispatchers.Default) {
    val module = 4
    val width = maxOf(320, label.modules.size * module + 32)
    val image = BufferedImage(width, 208, BufferedImage.TYPE_INT_RGB)
    image.createGraphics().let { g ->
        try {
            g.color = Color.WHITE
            g.fillRect(0, 0, width, 208)
            g.color = Color.BLACK
            g.font = Font(Font.SANS_SERIF, Font.PLAIN, 24)
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            var title = label.name.take(200)
            while (g.fontMetrics.stringWidth(title) > width - 20) title = title.dropLast(1)
            g.drawString(title, (width - g.fontMetrics.stringWidth(title)) / 2, 30)
            val origin = (width - label.modules.size * module) / 2
            label.bars().forEach { bar -> g.fillRect(origin + bar.first * module, 45, bar.count() * module, 117) }
            g.font = Font(Font.SANS_SERIF, Font.BOLD, 34)
            while (g.fontMetrics.stringWidth(label.priceText) > width - 20) g.font = g.font.deriveFont(g.font.size2D - 1f)
            g.drawString(label.priceText, (width - g.fontMetrics.stringWidth(label.priceText)) / 2, 197)
        } finally { g.dispose() }
    }
    ByteArrayOutputStream().use { output -> check(ImageIO.write(image, "png", output)); output.toByteArray() }
}

internal suspend fun saveDesktopLabel(bytes: ByteArray, mime: String, filename: String): Boolean {
    val file = chooseFile(if (mime == "image/png") "Guardar código de barras" else "Guardar planilla", FileDialog.SAVE, filename)
        ?: return false
    withContext(Dispatchers.IO) {
        val extension = filename.substringAfterLast('.')
        val output = if (file.extension.equals(extension, ignoreCase = true)) file else File("${file.path}.$extension")
        output.writeBytes(bytes)
    }
    return true
}

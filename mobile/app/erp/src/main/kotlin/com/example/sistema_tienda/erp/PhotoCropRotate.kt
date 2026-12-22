package com.example.sistema_tienda.erp

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlin.math.*

internal const val PHOTO_MAX_EDGE = 1400
internal const val PHOTO_MAX_BYTES = 1_500_000
internal const val PHOTO_QUALITY = 85

internal data class CropBox(val left: Float = 0f, val top: Float = 0f, val right: Float = 1f, val bottom: Float = 1f) {
    fun clockwise() = CropBox(1f - bottom, left, 1f - top, right)

    fun drag(leftCorner: Boolean, topCorner: Boolean, dx: Float, dy: Float): CropBox {
        val x = if (leftCorner) (left + dx).coerceIn(0f, right - 0.05f) else (right + dx).coerceIn(left + 0.05f, 1f)
        val y = if (topCorner) (top + dy).coerceIn(0f, bottom - 0.05f) else (bottom + dy).coerceIn(top + 0.05f, 1f)
        return CropBox(if (leftCorner) x else left, if (topCorner) y else top, if (leftCorner) right else x, if (topCorner) bottom else y)
    }
}

internal data class PhotoCropRotate(val turns: Int = 0, val crop: CropBox = CropBox()) {
    fun rotate() = PhotoCropRotate((turns + 1) % 4, crop.clockwise())

    fun rotatedSize(width: Int, height: Int) = if (turns % 2 == 0) IntSize(width, height) else IntSize(height, width)

    fun pixels(width: Int, height: Int): PhotoPixels {
        val size = rotatedSize(width, height)
        val x = floor(crop.left * size.width).toInt().coerceIn(0, size.width - 1)
        val y = floor(crop.top * size.height).toInt().coerceIn(0, size.height - 1)
        val right = ceil(crop.right * size.width).toInt().coerceIn(x + 1, size.width)
        val bottom = ceil(crop.bottom * size.height).toInt().coerceIn(y + 1, size.height)
        return PhotoPixels(x, y, right - x, bottom - y)
    }
}

internal data class PhotoPixels(val x: Int, val y: Int, val width: Int, val height: Int)

internal fun photoFit(width: Int, height: Int, limit: Int = PHOTO_MAX_EDGE): IntSize {
    require(width > 0 && height > 0 && limit > 0)
    val scale = min(1.0, limit.toDouble() / max(width, height))
    return IntSize((width * scale).roundToInt().coerceAtLeast(1), (height * scale).roundToInt().coerceAtLeast(1))
}

internal fun photoSampleSize(width: Int, height: Int): Int {
    require(width > 0 && height > 0) { "No se pudieron leer las dimensiones de la imagen" }
    var sample = 1
    while (max(width, height).toLong() > 2400L * sample ||
        ceil(width.toDouble() / sample) * ceil(height.toDouble() / sample) > 4_000_000)
        sample *= 2
    return sample
}

internal class EditablePhoto(val preview: ImageBitmap, val encode: suspend (PhotoCropRotate) -> ByteArray)

@Composable
internal fun PhotoCropRotateDialog(photo: EditablePhoto, cancel: () -> Unit, use: (ByteArray) -> Unit) {
    var edit by remember(photo) { mutableStateOf(PhotoCropRotate()) }
    var cropping by remember(photo) { mutableStateOf(false) }
    var busy by remember(photo) { mutableStateOf(false) }
    var error by remember(photo) { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val image = photo.preview
    fun fit(viewWidth: Float, viewHeight: Float, state: PhotoCropRotate): Pair<Float, Float> {
        val original = state.rotatedSize(image.width, image.height)
        val scale = min(viewWidth / original.width, viewHeight / original.height)
        return original.width * scale to original.height * scale
    }

    StoreDialog(onDismissRequest = { if (!busy) cancel() }, title = { Text("Editar foto") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Canvas(Modifier.fillMaxWidth().height(250.dp).pointerInput(photo, cropping, busy) {
                if (!cropping || busy) return@pointerInput
                var left = false
                var top = false
                detectDragGestures(onDragStart = { position ->
                    val (w, h) = fit(size.width.toFloat(), size.height.toFloat(), edit)
                    left = position.x < (size.width - w) / 2 + w * (edit.crop.left + edit.crop.right) / 2
                    top = position.y < (size.height - h) / 2 + h * (edit.crop.top + edit.crop.bottom) / 2
                }) { change, motion ->
                    change.consume()
                    val (w, h) = fit(size.width.toFloat(), size.height.toFloat(), edit)
                    if (w > 0 && h > 0) edit = edit.copy(crop = edit.crop.drag(left, top, motion.x / w, motion.y / h))
                }
            }) {
                val (w, h) = fit(size.width, size.height, edit)
                val x = (size.width - w) / 2
                val y = (size.height - h) / 2
                val drawW = if (edit.turns % 2 == 0) w else h
                val drawH = if (edit.turns % 2 == 0) h else w
                drawRect(Color(0xFF18181B))
                rotate(edit.turns * 90f, center) {
                    drawImage(image, dstOffset = IntOffset(((size.width - drawW) / 2).roundToInt(), ((size.height - drawH) / 2).roundToInt()),
                        dstSize = IntSize(drawW.roundToInt().coerceAtLeast(1), drawH.roundToInt().coerceAtLeast(1)))
                }
                val left = x + edit.crop.left * w
                val top = y + edit.crop.top * h
                val right = x + edit.crop.right * w
                val bottom = y + edit.crop.bottom * h
                if (cropping || edit.crop != CropBox()) {
                    val shade = Color.Black.copy(alpha = 0.58f)
                    drawRect(shade, Offset(x, y), Size(w, top - y))
                    drawRect(shade, Offset(x, bottom), Size(w, y + h - bottom))
                    drawRect(shade, Offset(x, top), Size(left - x, bottom - top))
                    drawRect(shade, Offset(right, top), Size(x + w - right, bottom - top))
                    drawRect(Color.White, Offset(left, top), Size(right - left, bottom - top), style = Stroke(2.dp.toPx()))
                    if (cropping) listOf(Offset(left, top), Offset(right, top), Offset(left, bottom), Offset(right, bottom))
                        .forEach { drawCircle(Color.White, 5.dp.toPx(), it) }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TextButton(enabled = !busy, onClick = { edit = edit.rotate() }) { Text("Girar 90°") }
                FilterChip(selected = cropping, enabled = !busy, onClick = { cropping = !cropping }, label = { Text("Recortar") })
            }
            if (cropping) Text("Arrastra las esquinas del marco.", style = MaterialTheme.typography.bodySmall)
            if (error.isNotBlank()) InlineMessage(error, true)
        }
    }, confirmButton = {
        StoreButton(enabled = !busy, onClick = {
            scope.launch {
                busy = true
                error = ""
                try {
                    val bytes = photo.encode(edit)
                    require(bytes.isNotEmpty() && bytes.size < PHOTO_MAX_BYTES) { "La foto editada supera 1.5 MB" }
                    use(bytes)
                } catch (e: CancellationException) { throw e }
                catch (_: OutOfMemoryError) { error = "No hay memoria suficiente para preparar esta foto." }
                catch (e: Exception) { error = e.message ?: "No se pudo preparar la foto." }
                finally { busy = false }
            }
        }) { Text(if (busy) "Preparando…" else "Usar foto") }
    }, dismissButton = { TextButton(onClick = cancel, enabled = !busy) { Text("Cancelar") } })
}

package com.example.sistema_tienda.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.exifinterface.media.ExifInterface
import com.example.sistema_tienda.erp.*
import java.io.ByteArrayOutputStream
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private fun readProductPhoto(open: () -> InputStream): EditablePhoto {
    val info = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    open().use { BitmapFactory.decodeStream(it, null, info) }
    require(info.outWidth > 0 && info.outHeight > 0) { "No se pudo leer la imagen seleccionada." }
    val options = BitmapFactory.Options().apply {
        inSampleSize = photoSampleSize(info.outWidth, info.outHeight)
        inPreferredConfig = Bitmap.Config.ARGB_8888
    }
    val decoded = requireNotNull(open().use { BitmapFactory.decodeStream(it, null, options) }) { "La imagen está dañada o no se admite." }
    val exif = runCatching { open().use(::ExifInterface) }.getOrNull()
    val bitmap = if (exif != null && (exif.isFlipped || exif.rotationDegrees != 0)) {
        val orientation = Matrix().apply {
            if (exif.isFlipped) postScale(-1f, 1f)
            postRotate(exif.rotationDegrees.toFloat())
        }
        Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, orientation, true)
    } else decoded
    return EditablePhoto(bitmap.asImageBitmap()) { edit ->
        withContext(Dispatchers.Default) {
            val oriented = if (edit.turns == 0) bitmap else Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height,
                Matrix().apply { postRotate(edit.turns * 90f) }, true)
            val area = edit.pixels(bitmap.width, bitmap.height)
            var limit = PHOTO_MAX_EDGE
            var output: ByteArray
            do {
                val size = photoFit(area.width, area.height, limit)
                val cropped = Bitmap.createBitmap(size.width, size.height, Bitmap.Config.ARGB_8888)
                try {
                    val canvas = android.graphics.Canvas(cropped)
                    canvas.drawColor(android.graphics.Color.WHITE)
                    canvas.drawBitmap(oriented,
                        android.graphics.Rect(area.x, area.y, area.x + area.width, area.y + area.height),
                        android.graphics.Rect(0, 0, size.width, size.height),
                        android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
                    output = ByteArrayOutputStream().use {
                        check(cropped.compress(Bitmap.CompressFormat.JPEG, PHOTO_QUALITY, it))
                        it.toByteArray()
                    }
                } finally { cropped.recycle() }
                limit = limit * 3 / 4
            } while (output.size >= PHOTO_MAX_BYTES && limit >= 100)
            if (oriented !== bitmap) oriented.recycle()
            output
        }
    }
}

@Composable
internal fun AndroidProductPhotoPicker(selected: (ByteArray, String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var photo by remember { mutableStateOf<EditablePhoto?>(null) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    suspend fun load(open: () -> InputStream) {
        loading = true
        error = ""
        try { photo = withContext(Dispatchers.IO) { readProductPhoto(open) } }
        catch (e: CancellationException) { throw e }
        catch (_: OutOfMemoryError) { error = "No hay memoria suficiente para abrir esta imagen." }
        catch (e: Exception) { error = e.message ?: "No se pudo abrir la imagen." }
        finally { loading = false }
    }
    val gallery = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch { load { requireNotNull(context.contentResolver.openInputStream(uri)) } }
    }
    AndroidCameraButton(enabled = !loading && photo == null) { file -> load { file.inputStream() } }
    OutlinedButton(enabled = !loading && photo == null, onClick = { gallery.launch(IMAGE_TYPES.toTypedArray()) }) { Text("Elegir imagen") }
    if (error.isNotBlank()) InlineMessage(error, true)
    photo?.let { PhotoCropRotateDialog(it, { photo = null }) { bytes -> selected(bytes, "image/jpeg"); photo = null } }
}

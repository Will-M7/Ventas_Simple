package com.example.sistema_tienda.ui

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.core.content.FileProvider
import com.example.sistema_tienda.erp.BarcodeLabel
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal suspend fun androidBarcodePng(label: BarcodeLabel): ByteArray = withContext(Dispatchers.Default) {
    val module = 4
    val width = maxOf(320, label.modules.size * module + 32)
    val bitmap = Bitmap.createBitmap(width, 208, Bitmap.Config.ARGB_8888)
    try {
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        val black = Paint().apply { color = Color.BLACK }
        val type = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 24f; textAlign = Paint.Align.CENTER }
        val origin = (width - label.modules.size * module) / 2
        canvas.drawText(label.name.take(type.breakText(label.name, true, width - 20f, null)), width / 2f, 30f, type)
        label.bars().forEach { bar ->
            canvas.drawRect((origin + bar.first * module).toFloat(), 45f,
                (origin + (bar.last + 1) * module).toFloat(), 162f, black)
        }
        canvas.drawText(label.value, width / 2f, 191f, type)
        ByteArrayOutputStream().use { output ->
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
            output.toByteArray()
        }
    } finally { bitmap.recycle() }
}

@Composable
internal fun rememberAndroidLabelSaver(context: Context): suspend (ByteArray, String, String) -> Boolean {
    val pending = remember { arrayOfNulls<CompletableDeferred<Uri?>>(1) }
    val png = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("image/png")) { pending[0]?.complete(it) }
    val pdf = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) { pending[0]?.complete(it) }
    return { bytes, mime, filename ->
        val target = withContext(Dispatchers.Main) {
            check(pending[0] == null) { "Ya hay una exportación en curso" }
            val result = CompletableDeferred<Uri?>().also { pending[0] = it }
            try {
                if (mime == "image/png") png.launch(filename) else pdf.launch(filename)
                result.await()
            } finally { pending[0] = null }
        }
        if (target == null) false else withContext(Dispatchers.IO) {
            requireNotNull(context.contentResolver.openOutputStream(target, "wt")) { "No se pudo abrir el archivo de destino" }
                .use { it.write(bytes) }
            true
        }
    }
}

internal suspend fun shareAndroidLabel(context: Context, bytes: ByteArray, mime: String, filename: String) {
    val file = withContext(Dispatchers.IO) {
        val directory = File(context.cacheDir, "etiquetas")
        check(directory.isDirectory || directory.mkdirs())
        File.createTempFile("etiqueta-", filename.substringAfterLast('.').let { ".$it" }, directory).apply { writeBytes(bytes) }
    }
    withContext(Dispatchers.Main) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.comprobantes", file, filename)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newUri(context.contentResolver, filename, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "Compartir código de barras"))
    }
}

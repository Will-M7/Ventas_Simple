package com.example.sistema_tienda.ui

import android.Manifest
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.view.InputDevice
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.example.sistema_tienda.erp.*
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class CameraFiles : FileProvider()
class ReceiptFiles : FileProvider()

private fun readAttachment(context: Context, uri: android.net.Uri): ByteArray =
    requireNotNull(context.contentResolver.openInputStream(uri)) { "No se pudo abrir el archivo" }
        .use { it.readAttachmentBytes() }

private fun java.io.InputStream.readAttachmentBytes(): ByteArray {
    val output = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val count = read(buffer)
        if (count < 0) break
        require(output.size() + count <= MAX_ATTACHMENT_BYTES) { "El archivo debe pesar como máximo 5 MB" }
        output.write(buffer, 0, count)
    }
    return output.toByteArray()
}

@Composable
fun AndroidAttachmentPicker(receipts: Boolean, selected: (ByteArray, String) -> Unit) {
    val context = LocalContext.current
    var message by remember { mutableStateOf("") }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) try {
            val mime = context.contentResolver.getType(uri).orEmpty()
            val file = Attachment(readAttachment(context, uri), mime).validated(receipts)
            selected(file.bytes, file.mime); message = ""
        } catch (e: Exception) { message = e.message ?: "No se pudo leer el archivo" }
    }
    OutlinedButton(onClick = { picker.launch((IMAGE_TYPES + if (receipts) setOf("application/pdf") else emptySet()).toTypedArray()) }) {
        Text(if (receipts) "Adjuntar PDF o imagen" else "Elegir imagen")
    }
    if (message.isNotBlank()) Text(message, color = MaterialTheme.colorScheme.error)
}

@Composable
fun AndroidPhotoCapture(selected: (ByteArray, String) -> Unit) {
    AndroidCameraButton { file ->
        val bytes = withContext(Dispatchers.IO) { file.inputStream().use { it.readAttachmentBytes() } }
        Attachment(bytes, "image/jpeg").validated()
        selected(bytes, "image/jpeg")
    }
}

@Composable
internal fun AndroidCameraButton(enabled: Boolean = true, process: suspend (File) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var path by rememberSaveable { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf("") }
    val contract = remember {
        object : ActivityResultContracts.TakePicture() {
            override fun createIntent(context: Context, input: android.net.Uri): Intent =
                super.createIntent(context, input).apply {
                    clipData = ClipData.newRawUri("Foto", input)
                    addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
        }
    }
    val camera = rememberLauncherForActivityResult(contract) { success ->
        val file = path?.let(::File)
        if (file != null) scope.launch {
            try {
                if (success) process(file)
            } catch (e: CancellationException) { throw e }
            catch (_: OutOfMemoryError) { message = "No hay memoria suficiente para abrir la foto." }
            catch (e: Exception) { message = e.message ?: "No se pudo abrir la foto." }
            finally { file.delete(); path = null }
        }
        else path = null
    }
    fun capture() {
        try {
            val directory = File(context.cacheDir, "product_photos")
            check(directory.isDirectory || directory.mkdirs())
            val file = File.createTempFile("foto-", ".jpg", directory)
            path = file.absolutePath
            message = ""
            camera.launch(FileProvider.getUriForFile(context, "${context.packageName}.productphotos", file))
        } catch (_: Exception) {
            path?.let { File(it).delete() }; path = null
            message = "No se pudo abrir la cámara. Puedes elegir una imagen."
        }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) capture() else message = "Permite el acceso a la cámara o elige una imagen."
    }
    OutlinedButton(enabled = enabled && path == null, onClick = {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) capture()
        else permission.launch(Manifest.permission.CAMERA)
    }) { Text("Tomar foto") }
    if (message.isNotBlank()) Text(message, color = MaterialTheme.colorScheme.error)
}

internal fun attachedPhysicalScanner() = InputDevice.getDeviceIds().any { id ->
    val device = InputDevice.getDevice(id)
    device != null && !device.isVirtual && device.sources and InputDevice.SOURCE_KEYBOARD == InputDevice.SOURCE_KEYBOARD
}

@Composable
internal fun AndroidContinuousCamera(notice: String, failed: Boolean, onCode: (String) -> Unit, stop: () -> Unit) {
    androidx.compose.ui.window.Dialog(
        onDismissRequest = stop, properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
    ) {
        BarcodeScanner(onCode = onCode, onClose = stop, mode = ScannerMode.CONTINUOUS_SALE,
            beepOnDecode = false, bottomContent = {
                if (notice.isNotBlank()) Surface(
                    color = if (failed) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surface,
                ) { Text(notice) }
                Button(onClick = stop) { Text("Detener escaneo") }
            })
    }
}

suspend fun openAndroidExpenseDocument(context: Context, bytes: ByteArray, mime: String, filename: String) {
    require(Regex("[0-9a-fA-F-]{36}\\.(png|pdf)").matches(filename))
    val file = withContext(Dispatchers.IO) {
        val directory = File(context.cacheDir, "comprobantes").apply { mkdirs() }
        File(directory, "gasto-$filename").apply { writeBytes(bytes) }
    }
    withContext(Dispatchers.Main) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.comprobantes", file)
        context.startActivity(Intent.createChooser(Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Ver comprobante"))
    }
}

internal fun androidScanners(): List<String> = InputDevice.getDeviceIds().toList().mapNotNull { id ->
    val device = InputDevice.getDevice(id) ?: return@mapNotNull null
    if (device.isVirtual || !device.supportsSource(InputDevice.SOURCE_KEYBOARD) ||
        device.supportsSource(InputDevice.SOURCE_TOUCHSCREEN) ||
        (android.os.Build.VERSION.SDK_INT >= 29 && !device.isExternal)) null
    else device.name + " · HID / teclado externo (USB o Bluetooth)"
}

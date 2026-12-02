package com.example.sistema_tienda
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.unit.dp
import com.example.sistema_tienda.erp.*
import kotlinx.coroutines.CancellationException
import java.awt.FileDialog
import java.io.File
@Composable fun DesktopApp() {
    val api = AppContainer.api
    ErpApp(api, PlatformUi(
        image = { product ->
            var bitmap by remember(product.id, product.image_path) { mutableStateOf<ImageBitmap?>(null) }
            LaunchedEffect(product.id, product.image_path) {
                try { bitmap = org.jetbrains.skia.Image.makeFromEncoded(api.imageBytes(product.id)).toComposeImageBitmap() }
                catch (e: CancellationException) { throw e } catch (_: Exception) { bitmap = null }
            }
            bitmap?.let { Image(it, product.name, Modifier.size(72.dp)) }
        }, imagePicker = { selected ->
            var message by remember { mutableStateOf<String?>(null) }
            OutlinedButton(onClick = {
                val dialog = FileDialog(null as java.awt.Frame?, "Elegir imagen", FileDialog.LOAD)
                try {
                    dialog.isVisible = true
                    dialog.file?.let { filename ->
                        val file = File(dialog.directory, filename)
                        val bytes = file.inputStream().use { it.readNBytes(5 * 1024 * 1024 + 1) }
                        require(bytes.size <= 5 * 1024 * 1024) { "Máximo 5 MiB" }
                        val mime = when (file.extension.lowercase()) { "jpg", "jpeg" -> "image/jpeg"; "png" -> "image/png"; "webp" -> "image/webp"; else -> error("Usa JPEG, PNG o WebP") }
                        selected(bytes, mime); message = null
                    }
                } catch (e: Exception) { message = e.message } finally { dialog.dispose() }
            }) { Text("Elegir imagen") }
            message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }, scanner = { onCode ->
            var entry by remember { mutableStateOf(false) }; var code by remember { mutableStateOf("") }
            OutlinedButton(onClick = { entry = true }) { Text("Lector USB / código") }
            if (entry) AlertDialog(onDismissRequest = { entry = false }, title = { Text("Código del lector") },
                text = { OutlinedTextField(code, { code = it }, label = { Text("Escanea con el lector USB o escribe el código") }, singleLine = true) },
                confirmButton = { Button(enabled = code.isNotBlank(), onClick = { onCode(code.trim()); code = ""; entry = false }) { Text("Agregar") } },
                dismissButton = { TextButton(onClick = { entry = false }) { Text("Cancelar") } })
        }
    ))
}

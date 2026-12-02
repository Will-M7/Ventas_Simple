package com.example.sistema_tienda.ui
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.size
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.CachePolicy
import coil.request.ImageRequest
import com.example.sistema_tienda.data.AppContainer
import com.example.sistema_tienda.erp.*
@Composable fun StoreApp() {
    val context = LocalContext.current
    val container = remember { AppContainer.get(context) }
    ErpApp(container.api, PlatformUi(
        image = { product ->
            AsyncImage(model = ImageRequest.Builder(context).data(container.api.imageUrl(product.id))
                .memoryCachePolicy(CachePolicy.DISABLED).diskCachePolicy(CachePolicy.DISABLED).build(),
                imageLoader = container.images, contentDescription = product.name, modifier = Modifier.size(72.dp))
        }, imagePicker = { selected ->
            var message by remember { mutableStateOf<String?>(null) }
            val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
                if (uri != null) try {
                    val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
                        val output = java.io.ByteArrayOutputStream()
                        val buffer = ByteArray(8192)
                        while (true) {
                            val count = input.read(buffer); if (count < 0) break
                            require(output.size() + count <= 5 * 1024 * 1024) { "Máximo 5 MiB" }
                            output.write(buffer, 0, count)
                        }
                        output.toByteArray()
                    } ?: error("No se pudo abrir la imagen")
                    selected(bytes, context.contentResolver.getType(uri).orEmpty()); message = null
                } catch (e: Exception) { message = e.message }
            }
            OutlinedButton(onClick = { picker.launch("image/*") }) { Text("Elegir imagen") }
            message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }, scanner = { onCode ->
            var scanning by remember { mutableStateOf(false) }
            OutlinedButton(onClick = { scanning = true }) { Text("Escanear código") }
            if (scanning) androidx.compose.ui.window.Dialog(onDismissRequest = { scanning = false }, properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
                BarcodeScanner(onCode = { scanning = false; onCode(it) }, onClose = { scanning = false })
            }
        }
    ))
}

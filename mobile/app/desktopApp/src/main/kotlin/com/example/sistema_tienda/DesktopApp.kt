package com.example.sistema_tienda

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.unit.dp
import com.example.sistema_tienda.erp.*
import java.awt.FileDialog
import java.io.File
import kotlinx.coroutines.CancellationException

@Composable
fun DesktopApp() {
    val api = AppContainer.api
    ErpApp(
        api,
        PlatformUi(
            isDesktop = true,
            reduceMotion = desktopReducedMotion(),
            decodeLogo = { org.jetbrains.skia.Image.makeFromEncoded(it).toComposeImageBitmap() },
            saveInventory = ::saveDesktopInventory,
            scannerDevices = ::desktopScanners,
            googleSignIn = remember { DesktopGoogleSignIn() },
            receiptOutput = remember { DesktopReceiptOutput() },
            scanFeedback = { runCatching { java.awt.Toolkit.getDefaultToolkit().beep() } },
            image = { product ->
                var bitmap by
                    remember(product.id, product.image_path) { mutableStateOf<ImageBitmap?>(null) }
                LaunchedEffect(product.id, product.image_path) {
                    try {
                        bitmap =
                            org.jetbrains.skia.Image.makeFromEncoded(api.imageBytes(product.id))
                                .toComposeImageBitmap()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        bitmap = null
                    }
                }
                bitmap?.let { Image(it, product.name, Modifier.size(72.dp)) }
            },
            imagePicker = { selected -> DesktopAttachmentPicker(false, selected) },
            productPhotoPicker = { selected -> DesktopProductPhotoPicker(selected) },
            labelPng = ::desktopBarcodePng,
            saveLabel = ::saveDesktopLabel,
            receiptPicker = { selected -> DesktopAttachmentPicker(true, selected) },
            openDocument = { bytes, mime, filename ->
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    require(Regex("[0-9a-fA-F-]{36}\\.(png|pdf)").matches(filename))
                    val file = java.nio.file.Files.createTempFile("comprobante-", if (mime == "application/pdf") ".pdf" else ".png").toFile()
                    file.writeBytes(bytes); file.deleteOnExit()
                    java.awt.Desktop.getDesktop().open(file)
                }
            },
            scanner = { onCode, modalChanged ->
                var entry by remember { mutableStateOf(false) }
                var code by remember { mutableStateOf("") }
                FilledTonalButton(
                    onClick = { modalChanged(true); entry = true },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text("Ingresar código")
                }
                if (entry)
                    StoreDialog(
                        onDismissRequest = { entry = false; modalChanged(false) },
                        title = { Text("Código del lector") },
                        text = {
                            OutlinedTextField(
                                code,
                                { code = it },
                                label = { Text("Escanea con el lector USB o escribe el código") },
                                singleLine = true,
                            )
                        },
                        confirmButton = {
                            StoreButton(
                                enabled = code.isNotBlank(),
                                onClick = {
                                    onCode(code.trim())
                                    code = ""
                                    entry = false
                                    modalChanged(false)
                                },
                            ) {
                                Text("Agregar")
                            }
                        },
                        dismissButton = {
                            TextButton(onClick = { entry = false; modalChanged(false) }) { Text("Cancelar") }
                        },
                    )
            },
        ),
    )
}


@Composable
private fun DesktopAttachmentPicker(receipts: Boolean, selected: (ByteArray, String) -> Unit) {
    var message by remember { mutableStateOf("") }
    OutlinedButton(onClick = {
        val dialog = FileDialog(null as java.awt.Frame?, if (receipts) "Adjuntar comprobante" else "Elegir imagen", FileDialog.LOAD)
        try {
            dialog.isVisible = true
            dialog.file?.let { filename ->
                val file = File(dialog.directory, filename)
                val mime = when (file.extension.lowercase()) {
                    "jpg", "jpeg" -> "image/jpeg"; "png" -> "image/png"; "webp" -> "image/webp"
                    "pdf" -> if (receipts) "application/pdf" else error("Elige una imagen JPG, PNG o WebP")
                    else -> error(if (receipts) "Elige una imagen o PDF" else "Elige una imagen JPG, PNG o WebP")
                }
                val attachment = Attachment(file.inputStream().use { it.readNBytes(MAX_ATTACHMENT_BYTES + 1) }, mime).validated(receipts)
                selected(attachment.bytes, attachment.mime); message = ""
            }
        } catch (e: Exception) { message = e.message ?: "No se pudo abrir el archivo" }
        finally { dialog.dispose() }
    }) { Text(if (receipts) "Adjuntar PDF o imagen" else "Elegir imagen") }
    if (message.isNotBlank()) Text(message, color = MaterialTheme.colorScheme.error)
}

package com.example.sistema_tienda.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.asImageBitmap
import coil.compose.AsyncImage
import coil.request.CachePolicy
import coil.request.ImageRequest
import com.example.sistema_tienda.data.AppContainer
import com.example.sistema_tienda.erp.*

@Composable
fun StoreApp() {
    val context = LocalContext.current
    val container = remember { AppContainer.get(context) }
    val activity = context as? androidx.fragment.app.FragmentActivity
    val biometrics = remember(activity) { activity?.let { com.example.sistema_tienda.data.local.AndroidBiometricCredentials(it, container.preferences) } }
    DisposableEffect(biometrics) {
        container.api.onCredentialsCleared = { biometrics?.clear() }
        onDispose { container.api.onCredentialsCleared = {} }
    }
    val permission = remember(context) { com.example.sistema_tienda.printing.PrintPermissionGate(context) }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { permission.complete(it) }
    SideEffect { permission.launch = { permissionLauncher.launch(it) } }
    DisposableEffect(permission) { onDispose { permission.cancel() } }
    val output = remember(activity) { activity?.let { com.example.sistema_tienda.printing.AndroidReceiptOutput(it, container.preferences, permission) } }
    val view = androidx.compose.ui.platform.LocalView.current
    val tone = remember { runCatching { android.media.ToneGenerator(android.media.AudioManager.STREAM_NOTIFICATION, 65) }.getOrNull() }
    DisposableEffect(tone) { onDispose { tone?.release() } }
    ErpApp(
        container.api,
        PlatformUi(
            biometrics = biometrics,
            googleSignIn = remember(activity) { activity?.let { com.example.sistema_tienda.data.local.AndroidGoogleSignIn(it) } },
            receiptOutput = output,
            scanFeedback = { success ->
                runCatching { tone?.startTone(if (success) android.media.ToneGenerator.TONE_PROP_BEEP else android.media.ToneGenerator.TONE_PROP_NACK, 70) }
                view.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
            },
            image = { product ->
                key(container.api.host, product.id, product.image_path) {
                    AsyncImage(
                        model =
                            ImageRequest.Builder(context)
                                .data(container.api.imageUrl(product.id))
                                .memoryCachePolicy(CachePolicy.DISABLED)
                                .diskCachePolicy(CachePolicy.DISABLED)
                                .build(),
                        imageLoader = container.images,
                        contentDescription = product.name,
                        modifier = Modifier.size(72.dp),
                    )
                }
            },
            imagePicker = { selected -> AndroidAttachmentPicker(false, selected) },
            receiptPicker = { selected -> AndroidAttachmentPicker(true, selected) },
            photoCapture = { selected -> AndroidPhotoCapture(selected) },
            productPhotoPicker = { selected -> AndroidProductPhotoPicker(selected) },
            continuousCamera = { notice, failed, code, stop -> AndroidContinuousCamera(notice, failed, code, stop) },
            productScanner = { code, close, generate ->
                androidx.compose.ui.window.Dialog(onDismissRequest = close,
                    properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
                    BarcodeScanner(onCode = code, onClose = close, onManualCode = code, bottomContent = {
                        if (generate != null) Button(onClick = generate) { Text("Generar código automático") }
                    })
                }
            },
            downloadLabel = if (android.os.Build.VERSION.SDK_INT >= 29) {
                { bytes, name -> saveBarcodeToPictures(context, bytes, name) }
            } else null,
            decodeLogo = { android.graphics.BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() },
            cameraSupported = context.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_CAMERA_ANY),
            scannerDevices = ::androidScanners,
            saveInventory = rememberInventorySaver(context),
            hasPhysicalScanner = ::attachedPhysicalScanner,
            labelPng = ::androidBarcodePng,
            saveLabel = rememberAndroidLabelSaver(context),
            shareLabel = { bytes, mime, filename -> shareAndroidLabel(context, bytes, mime, filename) },
            openDocument = { bytes, mime, filename -> openAndroidExpenseDocument(context, bytes, mime, filename) },
            scanner = { onCode, modalChanged ->
                var scanning by remember { mutableStateOf(false) }
                FilledTonalButton(
                    onClick = { modalChanged(true); scanning = true },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text("Escanear con cámara")
                }
                if (scanning)
                    androidx.compose.ui.window.Dialog(
                        onDismissRequest = { scanning = false; modalChanged(false) },
                        properties =
                            androidx.compose.ui.window.DialogProperties(
                                usePlatformDefaultWidth = false
                            ),
                    ) {
                        BarcodeScanner(
                            onCode = {
                                scanning = false
                                modalChanged(false)
                                onCode(it)
                            },
                            onClose = { scanning = false; modalChanged(false) },
                        )
                    }
            },
        ),
    )
}

package com.example.sistema_tienda

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.graphics.toComposeImageBitmap
import com.example.sistema_tienda.erp.*
import java.io.File
import com.google.gson.Gson
import java.util.UUID
import javax.imageio.ImageIO
import org.jetbrains.skia.Image
import org.junit.Assert.*
import org.junit.Test

class StoreMotionTest {
    @Test fun exactAmountsEvenAfterInterruption() {
        val amounts = listOf(Long.MIN_VALUE, -1299L, 0L, 19L, 9007199254740993L, Long.MAX_VALUE)
        for (from in amounts) for (to in amounts) {
            assertEquals(from, displayStep(from, to, 0f))
            val midway = displayStep(from, to, .44f)
            assertTrue(midway in minOf(from, to)..maxOf(from, to))
            assertEquals(to, displayStep(midway, to, 1f))
        }
        assertEquals(1550L, displayStep(0, 3100, .5f))
        assertEquals(0, StoreMotion.stagger(0))
        assertEquals(40, StoreMotion.stagger(1))
        assertEquals(200, StoreMotion.stagger(Int.MAX_VALUE))
    }

    @Test fun renderLoginWithBundledBrand() {
        val logo = requireNotNull(Mayis::class.java.getResource("/Mayis_Logo.jpeg"))
        assertTrue(ImageIO.read(logo).width > 0)
        val api = ErpClient(object : LocalStore {
            override fun read(key: String): String? = null
            override fun write(key: String, value: String?) = error("Login preview must be read-only")
        })
        render(api, "login", 960, 760)
    }

    @Test fun renderRegisterWithoutChangingTheSavedCart() {
        val values = mutableMapOf<String, String>()
        val local = object : LocalStore {
            override fun read(key: String) = values[key]
            override fun write(key: String, value: String?) {
                if (value == null) values.remove(key) else values[key] = value
            }
        }
        val origin = "https://shop.example.invalid/"
        val store = AccessibleStore(UUID.randomUUID().toString(), "CENTRO", "Sucursal Centro",
            permissions = listOf("pos.vender", "productos.ver", "pos.anular_venta", "pos.ver_pedidos_web", "inventario.ver"))
        val login = LoginResponse("test", 3600, ErpUser(UUID.randomUUID().toString(), "test", "Prueba", "NONE"), listOf(store))
        values["server_v2"] = origin
        values["session_v2"] = Gson().toJson(Session(origin, login, store.id, System.currentTimeMillis() / 1000 + 3600))
        val api = ErpClient(local)
        val product = Product(UUID.randomUUID().toString(), "TEST", "CAFÉ DE ORIGEN 250 G",
            is_configured = true, sale_price_cents = 1550, stock = 8)
        val draft = SaleDraft().add(product).add(product)
        api.drafts.save(api.scope(), draft)
        render(api, "pos", 1080, 920)
        render(api, "pos-compact", 390, 844)
        assertEquals(draft, api.drafts.load(api.scope()))
    }

    @Test fun renderMovingIndicatorsAndAmountsInDarkMode() {
        val selection = mutableStateOf(0)
        val scene = ImageComposeScene(width = 420, height = 420) {
            MaterialTheme(colorScheme = Mayis.Dark, typography = StoreType) {
                Surface(Modifier.fillMaxSize(), color = Mayis.Dark.background) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        StoreTabs(listOf(0 to "Centro", 1 to "Miraflores"), selection.value) { selection.value = it }
                        Metric("Ventas netas", if (selection.value == 0) 1550L else 3100L)
                        StateLabel("Turno abierto", success = true)
                        StateLabel("Stock bajo", warning = true)
                        StateLabel("Error de conexión", error = true)
                    }
                }
            }
        }
        try {
            fun frame(index: Int) = scene.render(index * 16_666_667L)
            repeat(32) { frame(it).close() }
            selection.value = 1
            for (i in 32..69) frame(i).close()
            val file = File("build/reports/mayis-dark.png")
            file.parentFile.mkdirs()
            frame(70).use {
                file.writeBytes(requireNotNull(it.encodeToData()).bytes)
            }
            assertEquals(0x111114, ImageIO.read(file).getRGB(0, 0) and 0xffffff)
        } finally {
            scene.close()
        }
    }

    private fun render(api: ErpClient, name: String, width: Int, height: Int) {
        val platform = PlatformUi({}, {}, { _, _ -> }, isDesktop = true, reduceMotion = true,
            decodeLogo = { Image.makeFromEncoded(it).toComposeImageBitmap() })
        val scene = ImageComposeScene(width = width, height = height) { ErpApp(api, platform) }
        try {
            val capture = File("build/reports/mayis-$name.png")
            capture.parentFile.mkdirs()
            scene.render().close()
            scene.render().use { image ->
                capture.writeBytes(requireNotNull(image.encodeToData()).bytes)
            }
            assertEquals(width, ImageIO.read(capture).width)
        } finally {
            scene.close()
        }
    }
}

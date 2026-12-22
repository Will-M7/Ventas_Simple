package com.example.sistema_tienda

import com.example.sistema_tienda.erp.*
import javax.imageio.ImageIO
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class DesktopInventoryTest {
    @Test fun pngFooterDependsOnlyOnThePrice() = runBlocking {
        suspend fun footer(code: String, cents: Long): IntArray {
            val label = barcodeLabel("CAFÉ", code, LabelFormat.EAN13, cents)
            val png = desktopBarcodePng(label)
            val image = ImageIO.read(png.inputStream())
            return image.getRGB(0, 164, image.width, 44, null, 0, image.width)
        }
        val price = footer("5901234123457", 1250)
        assertArrayEquals(price, footer("4006381333931", 1250))
        assertFalse(price.contentEquals(footer("5901234123457", 1300)))
        assertFalse(PlatformUi({}, {}, { _, _ -> }, isDesktop = true).cameraSupported)
        desktopScanners()
        Unit
    }
}

package com.example.sistema_tienda

import android.graphics.BitmapFactory
import androidx.core.content.FileProvider
import com.example.sistema_tienda.erp.LabelFormat
import com.example.sistema_tienda.erp.barcodeLabel
import com.example.sistema_tienda.ui.androidBarcodePng
import com.example.sistema_tienda.ui.saveBarcodeToPictures
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BarcodeFileTest {
    @Test fun labelFooterShowsOnlyCurrentPriceAndNotBarcodeDigits() = runBlocking {
        fun label(code: String, price: Long) = barcodeLabel("CAFÉ", code, LabelFormat.EAN13, price)
        suspend fun footer(code: String, price: Long): IntArray {
            val bytes = androidBarcodePng(label(code, price))
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            return IntArray(bitmap.width * 44).also {
                bitmap.getPixels(it, 0, bitmap.width, 0, 164, bitmap.width, 44)
                bitmap.recycle()
            }
        }
        assertEquals("S/ 12.50", label("5901234123457", 1250).priceText)
        val first = footer("5901234123457", 1250)
        assertTrue(first.any { it != android.graphics.Color.WHITE })
        assertArrayEquals(first, footer("4006381333931", 1250))
        assertFalse(first.contentEquals(footer("5901234123457", 1251)))
    }

    @Test fun pngIsReadableAndOnlyTheSharedCacheCanBePublished() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val label = barcodeLabel("Café", "5901234123457", LabelFormat.EAN13)
        val png = androidBarcodePng(label)
        assertArrayEquals(byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10), png.copyOf(8))
        val bitmap = BitmapFactory.decodeByteArray(png, 0, png.size)
        assertTrue(bitmap.width >= 900)
        val start = (bitmap.width - label.modules.size * 8) / 2
        label.modules.forEachIndexed { index, black ->
            assertEquals(black, bitmap.getPixel(start + index * 8 + 4, 90) == android.graphics.Color.BLACK)
        }
        bitmap.recycle()
        val file = File(context.cacheDir, "etiquetas/ejemplo.png")
        file.parentFile!!.mkdirs()
        file.writeBytes(png)
        val authority = "${context.packageName}.comprobantes"
        val uri = FileProvider.getUriForFile(context, authority, file)
        assertEquals("content", uri.scheme)
        assertEquals(authority, uri.authority)
        assertArrayEquals(png, context.contentResolver.openInputStream(uri)!!.use { it.readBytes() })
        assertThrows(IllegalArgumentException::class.java) {
            FileProvider.getUriForFile(context, authority, File(context.cacheDir, "privado.png"))
        }
        saveBarcodeToPictures(context, png, "ejemplo.png")
    }
}

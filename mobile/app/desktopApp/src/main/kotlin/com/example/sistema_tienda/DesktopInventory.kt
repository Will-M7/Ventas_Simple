package com.example.sistema_tienda

import com.example.sistema_tienda.erp.SavedInventory
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal suspend fun saveDesktopInventory(bytes: ByteArray, mime: String, name: String): SavedInventory =
    withContext(Dispatchers.IO) {
        require(name.matches(Regex("Inventario-[0-9]+[.](xlsx|pdf)")) && mime.startsWith("application/"))
        val home = File(System.getProperty("user.home"))
        val downloads = File(home, "Descargas").takeIf { it.isDirectory } ?: File(home, "Downloads")
        val directory = File(downloads, "SistemaTienda").apply { mkdirs() }
        val file = File(directory, name)
        check(file.createNewFile())
        try { file.writeBytes(bytes) } catch (e: Exception) { file.delete(); throw e }
        SavedInventory(file.absolutePath) {
            withContext(Dispatchers.IO) {
                val desktop = java.awt.Desktop.getDesktop()
                runCatching { desktop.open(file) }.getOrElse { desktop.open(directory) }
            }
        }
    }

internal fun desktopScanners(): List<String> = runCatching {
    File("/dev/input/by-id").listFiles().orEmpty().filter { it.name.endsWith("-event-kbd") }.map {
        it.name.removeSuffix("-event-kbd").replace('_',' ') + " · HID"
    }.ifEmpty {
        File("/sys/class/input").listFiles().orEmpty().filter { it.name.startsWith("event") }.mapNotNull {
            val device = File(it, "device")
            runCatching {
                val bus = File(device, "id/bustype").readText().trim()
                val keys = File(device, "capabilities/key").readText().trim().substringAfterLast(' ').toULong(16)
                if (bus !in setOf("0003","0005") || keys and (1uL shl 28) == 0uL) null
                else File(device, "name").readText().trim() + if (bus == "0003") " · USB" else " · Bluetooth"
            }.getOrNull()
        }
    }.distinct()
}.getOrDefault(emptyList())

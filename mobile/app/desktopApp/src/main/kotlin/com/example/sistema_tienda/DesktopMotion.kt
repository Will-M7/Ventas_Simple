package com.example.sistema_tienda

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalWindowInfo
import java.awt.Toolkit
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Re-read the OS preference on return from system settings, off the UI thread. */
@Composable
internal fun desktopReducedMotion(): Boolean {
    val focused = LocalWindowInfo.current.isWindowFocused
    val reduced by produceState(true, focused) {
        if (focused) value = withContext(Dispatchers.IO) {
            when {
                System.getProperty("os.name").startsWith("Windows") ->
                    Toolkit.getDefaultToolkit().getDesktopProperty("win.menu.animation") == false
                System.getProperty("os.name").startsWith("Mac") ->
                    setting("defaults", "read", "com.apple.universalaccess", "reduceMotion") == "1"
                else -> setting("gsettings", "get", "org.gnome.desktop.interface", "enable-animations") == "false"
            }
        }
    }
    return reduced
}

private fun setting(vararg args: String): String? = runCatching {
    val command = ProcessBuilder(*args).redirectError(ProcessBuilder.Redirect.DISCARD).start()
    try {
        if (command.waitFor(1, TimeUnit.SECONDS) && command.exitValue() == 0)
            command.inputStream.bufferedReader().use { it.readLine()?.trim() }
        else null
    } finally {
        command.destroy()
    }
}.getOrNull()

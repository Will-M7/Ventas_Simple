package com.example.sistema_tienda.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import com.example.sistema_tienda.erp.Mayis
import com.example.sistema_tienda.erp.StoreType

@Composable
fun SistematiendaTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) Mayis.Dark else Mayis.Light,
        typography = StoreType, content = content)
}

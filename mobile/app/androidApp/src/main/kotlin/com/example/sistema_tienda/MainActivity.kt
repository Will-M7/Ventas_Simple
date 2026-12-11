package com.example.sistema_tienda

import android.os.Bundle
import androidx.fragment.app.FragmentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import com.example.sistema_tienda.ui.StoreApp

class MainActivity : FragmentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        if (savedInstanceState == null) com.example.sistema_tienda.data.AppContainer.get(this).prepareEntry()
        setContent {
            StoreApp()
        }
    }
}

@Preview
@Composable
fun AppAndroidPreview() {
    StoreApp()
}

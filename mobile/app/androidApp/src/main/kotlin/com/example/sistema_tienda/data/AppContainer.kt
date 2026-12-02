package com.example.sistema_tienda.data
import android.content.Context
import coil.ImageLoader
import com.example.sistema_tienda.data.local.UserPreferencesManager
import com.example.sistema_tienda.data.remote.ApiFactory
class AppContainer private constructor(context: Context) {
    val api = ApiFactory.create(UserPreferencesManager(context.applicationContext))
    val images = ImageLoader.Builder(context.applicationContext).okHttpClient(api.http).build()
    companion object {
        @Volatile private var instance: AppContainer? = null
        fun get(context: Context): AppContainer = instance ?: synchronized(this) {
            instance ?: AppContainer(context.applicationContext).also { instance = it }
        }
    }
}

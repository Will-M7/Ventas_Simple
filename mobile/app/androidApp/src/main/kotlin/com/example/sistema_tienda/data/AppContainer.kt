package com.example.sistema_tienda.data
import android.content.Context
import coil.ImageLoader
import com.example.sistema_tienda.data.local.UserPreferencesManager
import com.example.sistema_tienda.data.remote.ApiFactory
class AppContainer private constructor(context: Context) {
    val preferences = UserPreferencesManager(context.applicationContext)
    val api = ApiFactory.create(preferences)
    val images = ImageLoader.Builder(context.applicationContext).okHttpClient(api.http).build()
    /** Session and server were read synchronously by ErpClient before Compose starts. */
    fun prepareEntry() = api.lockForEntry()
    companion object {
        @Volatile private var instance: AppContainer? = null
        fun get(context: Context): AppContainer = instance ?: synchronized(this) {
            instance ?: AppContainer(context.applicationContext).also { instance = it }
        }
    }
}

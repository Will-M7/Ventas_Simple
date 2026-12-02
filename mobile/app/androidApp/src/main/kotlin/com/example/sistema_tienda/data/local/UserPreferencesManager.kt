package com.example.sistema_tienda.data.local
import android.content.Context
import com.example.sistema_tienda.erp.LocalStore
/** Excluded from cloud backup and device transfer in both Android XML rule files. */
class UserPreferencesManager(context: Context) : LocalStore {
    private val preferences = context.getSharedPreferences("store_session", Context.MODE_PRIVATE)
    override fun read(key: String): String? = preferences.getString(key, null)
    @Synchronized override fun write(key: String, value: String?) {
        check(preferences.edit().apply { if (value == null) remove(key) else putString(key, value) }.commit()) {
            "No se pudo guardar localmente. No repitas la operación con otro identificador."
        }
    }
}

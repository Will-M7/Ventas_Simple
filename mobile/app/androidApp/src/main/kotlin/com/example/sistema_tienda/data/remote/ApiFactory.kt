package com.example.sistema_tienda.data.remote
import com.example.sistema_tienda.erp.LocalStore
/** Shared process-wide OkHttp pool, also used by private Coil image downloads. */
object ApiFactory { fun create(local: LocalStore): StoreApi = StoreApi(local) }

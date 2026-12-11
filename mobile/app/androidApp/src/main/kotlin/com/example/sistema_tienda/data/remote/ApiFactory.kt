package com.example.sistema_tienda.data.remote

import com.example.sistema_tienda.erp.LocalStore

/** Uses ErpClient.HttpPool: 5 idle sockets, 30s keep-alive, recovery enabled; shared with Coil. */
object ApiFactory {
    fun create(local: LocalStore): StoreApi = StoreApi(local, uploadTimeoutSeconds = 60)
}

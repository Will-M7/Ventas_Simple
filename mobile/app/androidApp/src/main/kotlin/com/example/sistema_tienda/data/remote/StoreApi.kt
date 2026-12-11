package com.example.sistema_tienda.data.remote
import com.example.sistema_tienda.erp.ErpClient
import com.example.sistema_tienda.erp.LocalStore
/** Android binding of the shared /api/v2 contract and authenticated store context. */
class StoreApi internal constructor(local: LocalStore, uploadTimeoutSeconds: Long) : ErpClient(local, uploadTimeoutSeconds)

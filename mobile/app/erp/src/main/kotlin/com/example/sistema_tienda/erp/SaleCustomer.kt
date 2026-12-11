package com.example.sistema_tienda.erp

import com.google.gson.JsonObject

internal enum class CustomerType(val label: String) {
    RAPIDA("Rápida"), PERSONA("Persona"), EMPRESA("Empresa")
}

data class SaleCustomer(
    val type: String = "RAPIDA",
    val name: String = "",
    val document: String = "",
    val address: String = "",
) {
    internal fun writeTo(body: JsonObject) {
        val kind = CustomerType.valueOf(type)
        if (kind == CustomerType.RAPIDA) return
        val cleanName = name.trim()
        val cleanDoc = document.trim()
        require(cleanName.isNotEmpty() && cleanName.length <= 200) {
            if (kind == CustomerType.EMPRESA) "Ingresa la razón social" else "Ingresa el nombre completo"
        }
        require(cleanDoc.length <= 64) { "El documento supera los 64 caracteres" }
        if (kind == CustomerType.EMPRESA)
            require(cleanDoc.matches(Regex("[0-9]{11}"))) { "El RUC debe tener 11 dígitos" }
        require(address.trim().length <= 500) { "La dirección supera los 500 caracteres" }
        body.addProperty("customer_type", kind.name)
        body.addProperty("customer_name", cleanName)
        if (cleanDoc.isNotBlank()) body.addProperty("customer_doc", cleanDoc)
        if (kind == CustomerType.EMPRESA && address.isNotBlank()) body.addProperty("customer_address", address.trim())
    }

    companion object {
        internal fun fromBody(body: JsonObject) = SaleCustomer(
            body.string("customer_type").ifBlank { "RAPIDA" },
            body.string("customer_name"), body.string("customer_doc"), body.string("customer_address"),
        )
    }
}

internal fun cashBalance(received: String, total: Long): Long? =
    parseAmountToCents(received)?.takeIf { it >= 0 }?.let { cashChange(it, total) }

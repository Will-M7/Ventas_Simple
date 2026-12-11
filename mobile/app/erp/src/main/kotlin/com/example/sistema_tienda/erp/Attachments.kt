package com.example.sistema_tienda.erp

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.util.Base64
import java.util.UUID
import okhttp3.MultipartBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

const val MAX_ATTACHMENT_BYTES = 5 * 1024 * 1024
val IMAGE_TYPES = setOf("image/jpeg", "image/png", "image/webp")

data class Attachment(val bytes: ByteArray, val mime: String) {
    fun validated(pdfAllowed: Boolean = false): Attachment {
        require(bytes.isNotEmpty() && bytes.size <= MAX_ATTACHMENT_BYTES) { "El archivo debe tener contenido y pesar como máximo 5 MB" }
        require(mime in IMAGE_TYPES || pdfAllowed && mime == "application/pdf") { if (pdfAllowed) "Elige una imagen JPG, PNG, WebP o un PDF" else "Elige una imagen JPG, PNG o WebP" }
        val signature = when (mime) {
            "image/png" -> bytes.take(8).toByteArray().contentEquals(byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10))
            "image/jpeg" -> bytes.size >= 3 && bytes[0].toInt() == -1 && bytes[1].toInt() == -40 && bytes[2].toInt() == -1
            "image/webp" -> bytes.size >= 12 && String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" && String(bytes, 8, 4, Charsets.US_ASCII) == "WEBP"
            "application/pdf" -> bytes.size >= 5 && String(bytes, 0, 5, Charsets.US_ASCII) == "%PDF-"
            else -> false
        }
        require(signature) { "El contenido no corresponde al tipo de archivo seleccionado" }
        return this
    }
    val extension get() = when (mime) { "application/pdf" -> "pdf"; "image/jpeg" -> "jpg"; "image/webp" -> "webp"; else -> "png" }
}

/** A single durable record binds the receipt bytes and MIME to the exact operation UUID. */
data class PendingExpense(val body: String, val receipt: String?, val mime: String?) {
    fun optionalAttachment(): Attachment? {
        if (receipt == null && mime == null) return null
        return Attachment(Base64.getDecoder().decode(requireNotNull(receipt)), requireNotNull(mime)).validated(true)
    }

    fun attachment() = requireNotNull(optionalAttachment())
}
class ExpenseDraftStore(private val local: LocalStore) {
    private val gson = com.google.gson.Gson()
    fun load(scope: DraftScope): PendingExpense? = local.read(scope.key("expense_"))?.let { text ->
        try { gson.fromJson(text, PendingExpense::class.java).also { UUID.fromString(JsonParser.parseString(it.body).asJsonObject.string("operation_id")); it.optionalAttachment() } }
        catch (e: Exception) { throw IllegalStateException("No se pudo recuperar el gasto pendiente. Revisa el historial antes de registrar otro.", e) }
    }
    fun save(scope: DraftScope, body: JsonObject, file: Attachment?): PendingExpense {
        load(scope)?.let { return it }
        file?.validated(true)
        val payload = body.deepCopy().apply { addProperty("operation_id", UUID.randomUUID().toString()) }
        return PendingExpense(payload.toString(), file?.let { Base64.getEncoder().encodeToString(it.bytes) }, file?.mime)
            .also { local.write(scope.key("expense_"), gson.toJson(it)) }
    }
    fun clear(scope: DraftScope) = local.write(scope.key("expense_"), null)
}

suspend fun ErpClient.sendExpense(pending: PendingExpense): JsonObject {
    val body = JsonParser.parseString(pending.body).asJsonObject
    UUID.fromString(body.string("operation_id"))
    val file = pending.optionalAttachment() ?: return request(storePath("expenses"), "POST", body).asJsonObject
    val multipart = MultipartBody.Builder().setType(MultipartBody.FORM)
    body.entrySet().forEach { (key, value) -> multipart.addFormDataPart(key, if (value.isJsonPrimitive) value.asString else value.toString()) }
    multipart.addFormDataPart("receipt", "comprobante.${file.extension}", file.bytes.toRequestBody(file.mime.toMediaType()))
    return JsonParser.parseString(execute(storePath("expenses"), "POST", multipart.build(), snapshot()).toString(Charsets.UTF_8)).asJsonObject
}

suspend fun ErpClient.openExpenseReceipt(path: String, platform: PlatformUi) {
    require(Regex("^/api/v2/receipts/[0-9a-fA-F-]{36}\\.(png|pdf)$").matches(path)) { "El enlace del comprobante no es válido" }
    val filename = path.substringAfterLast('/')
    val bytes = execute(path.removePrefix("/api/v2/"), "GET", null, snapshot())
    require(bytes.size <= MAX_ATTACHMENT_BYTES) { "El comprobante supera los 5 MB" }
    platform.openDocument(bytes, if (filename.endsWith(".pdf")) "application/pdf" else "image/png", filename)
}

internal fun cashChange(received: Long, cashPortion: Long) = Math.subtractExact(received, cashPortion)

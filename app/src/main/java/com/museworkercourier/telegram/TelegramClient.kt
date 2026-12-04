package com.museworkercourier.telegram

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

data class TelegramUpdate(
    val updateId: Long,
    val updateType: String,
    val messageId: Long,
    val chatId: String,
    val senderName: String,
    val isBotSender: Boolean,
    val text: String,
    val documentFileId: String? = null,
    val documentFileName: String? = null,
    val documentFileSize: Long = 0L
)

class TelegramClient {

    private val pollClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    private val sendClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    @Throws(IOException::class)
    fun getUpdates(token: String, offset: Long): List<TelegramUpdate> {
        val url = buildString {
            append("https://api.telegram.org/bot")
            append(token)
            append("/getUpdates?timeout=30")
            if (offset > 0L) {
                append("&offset=")
                append(offset)
            }
        }

        val request = Request.Builder()
            .url(url)
            .get()
            .build()

        pollClient.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IOException("Telegram getUpdates HTTP ${response.code}: $body")
            }

            val json = JSONObject(body)
            if (!json.optBoolean("ok", false)) {
                throw IOException("Telegram getUpdates error: $body")
            }

            val results = json.optJSONArray("result") ?: return emptyList()
            val updates = ArrayList<TelegramUpdate>(results.length())
            for (i in 0 until results.length()) {
                val item = results.optJSONObject(i) ?: continue
                val updateId = item.optLong("update_id", -1L)
                if (updateId < 0L) continue

                val (updateType, msg) = extractMessagePayload(item)
                if (msg == null) {
                    updates.add(
                        TelegramUpdate(
                            updateId = updateId,
                            updateType = updateType,
                            messageId = -1L,
                            chatId = "",
                            senderName = "",
                            isBotSender = false,
                            text = ""
                        )
                    )
                    continue
                }

                val messageId = msg.optLong("message_id", -1L)
                val chatObj = msg.optJSONObject("chat")
                val chatId = chatObj?.optLong("id", 0L)?.toString().orEmpty()
                val fromObj = msg.optJSONObject("from")
                val senderName = fromObj?.optString("username", "").orEmpty()
                    .ifBlank { fromObj?.optString("first_name", "").orEmpty() }
                val isBotSender = fromObj?.optBoolean("is_bot", false) ?: false
                val text = msg.optString("text", "").ifEmpty {
                    msg.optString("caption", "")
                }

                val docObj = msg.optJSONObject("document")
                val docFileId = docObj?.optString("file_id", "")?.ifBlank { null }
                val docFileName = docObj?.optString("file_name", "")?.ifBlank { null }
                val docFileSize = docObj?.optLong("file_size", 0L) ?: 0L

                updates.add(
                    TelegramUpdate(
                        updateId = updateId,
                        updateType = updateType,
                        messageId = messageId,
                        chatId = chatId,
                        senderName = senderName,
                        isBotSender = isBotSender,
                        text = text,
                        documentFileId = docFileId,
                        documentFileName = docFileName,
                        documentFileSize = docFileSize
                    )
                )
            }
            return updates
        }
    }

    @Throws(IOException::class)
    fun downloadFile(
        token: String,
        fileId: String,
        destDir: File,
        fallbackName: String = "input_file"
    ): File {
        val metaReq = Request.Builder()
            .url("https://api.telegram.org/bot$token/getFile?file_id=$fileId")
            .get()
            .build()

        val filePath = sendClient.newCall(metaReq).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IOException("Telegram getFile HTTP ${response.code}: $body")
            }
            val json = JSONObject(body)
            if (!json.optBoolean("ok", false)) {
                throw IOException("Telegram getFile error: $body")
            }
            json.optJSONObject("result")?.optString("file_path", "").orEmpty()
        }

        if (filePath.isBlank()) {
            throw IOException("Telegram getFile tidak mengembalikan file_path")
        }

        if (!destDir.exists()) {
            destDir.mkdirs()
        }

        val rawName = fallbackName.ifBlank {
            filePath.substringAfterLast('/', "input_file")
        }
        val safeName = rawName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val destFile = File(destDir, safeName)

        val dlReq = Request.Builder()
            .url("https://api.telegram.org/file/bot$token/$filePath")
            .get()
            .build()

        sendClient.newCall(dlReq).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("Gagal unduh file Telegram HTTP ${response.code}")
            }
            val bodyStream = response.body?.byteStream()
                ?: throw IOException("Body file Telegram kosong")
            destFile.outputStream().use { out ->
                bodyStream.copyTo(out)
            }
        }

        return destFile
    }

    @Throws(IOException::class)
    fun sendDocument(
        token: String,
        chatId: String,
        replyToMessageId: Long,
        file: File,
        caption: String
    ) {
        val builder = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("chat_id", chatId)
            .addFormDataPart("caption", caption)
            .addFormDataPart(
                "document",
                file.name,
                file.asRequestBody("application/octet-stream".toMediaType())
            )

        if (replyToMessageId > 0L) {
            builder.addFormDataPart("reply_to_message_id", replyToMessageId.toString())
            builder.addFormDataPart("allow_sending_without_reply", "true")
        }

        val request = Request.Builder()
            .url("https://api.telegram.org/bot$token/sendDocument")
            .post(builder.build())
            .build()

        sendClient.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IOException("Telegram sendDocument HTTP ${response.code}: $body")
            }
        }
    }

    private fun extractMessagePayload(item: JSONObject): Pair<String, JSONObject?> {
        val candidateKeys = listOf(
            "message",
            "edited_message",
            "channel_post",
            "edited_channel_post"
        )
        for (key in candidateKeys) {
            val obj = item.optJSONObject(key)
            if (obj != null) return key to obj
        }
        val otherKey = item.keys().asSequence().firstOrNull { it != "update_id" } ?: "unknown"
        return otherKey to null
    }

    @Throws(IOException::class)
    fun sendMessage(
        token: String,
        chatId: String,
        replyToMessageId: Long,
        text: String
    ) {
        val chunks = splitForTelegram(text)
        for (chunk in chunks) {
            val payload = JSONObject().apply {
                put("chat_id", chatId)
                put("text", chunk)
                if (replyToMessageId > 0L) {
                    put("reply_to_message_id", replyToMessageId)
                    put("allow_sending_without_reply", true)
                }
            }

            val request = Request.Builder()
                .url("https://api.telegram.org/bot$token/sendMessage")
                .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
                .build()

            sendClient.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw IOException("Telegram sendMessage HTTP ${response.code}: $body")
                }
            }
        }
    }

    private fun splitForTelegram(text: String): List<String> {
        if (text.length <= MAX_TELEGRAM_LENGTH) return listOf(text)
        val chunks = mutableListOf<String>()
        var index = 0
        while (index < text.length) {
            val end = minOf(index + MAX_TELEGRAM_LENGTH, text.length)
            chunks.add(text.substring(index, end))
            index = end
        }
        return chunks
    }

    companion object {
        private const val MAX_TELEGRAM_LENGTH = 4096
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}

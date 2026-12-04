package com.museworkercourier.courier

data class CourierTask(
    val taskId: String,
    val accountId: String,
    val prompt: String,
    val messageId: Long,
    val chatId: String,
    val isFileTask: Boolean = false,
    val fileId: String? = null,
    val fileName: String? = null,
    val fileSize: Long = 0L
)

sealed class DelegationDirective {
    data class Kerjakan(
        val targetAccount: String,
        val instruction: String
    ) : DelegationDirective()

    data class Lanjut(
        val firstAccount: String,
        val secondAccount: String,
        val initialInstruction: String
    ) : DelegationDirective()
}

object TaskParser {

    private val TASK_HEADER_REGEX = Regex("""^(TASK|FILETASK)\s+(\S+)\s+(\S+)$""")

    private val KERJAKAN_REGEX = Regex(
        """\[\[KERJAKAN:([a-zA-Z0-9_\-]+)\|(.*?)]]""",
        setOf(RegexOption.DOT_MATCHES_ALL)
    )

    private val LANJUT_REGEX = Regex(
        """\[\[LANJUT:([a-zA-Z0-9_\-]+)->([a-zA-Z0-9_\-]+)\|(.*?)]]""",
        setOf(RegexOption.DOT_MATCHES_ALL)
    )

    fun parseTask(
        text: String,
        messageId: Long,
        chatId: String,
        fileId: String? = null,
        fileName: String? = null,
        fileSize: Long = 0L
    ): CourierTask? {
        val normalized = text.replace("\r\n", "\n").trim()
        if (normalized.isEmpty()) return null

        val firstNewline = normalized.indexOf('\n')
        val headerLine = if (firstNewline > 0) {
            normalized.substring(0, firstNewline).trim()
        } else {
            normalized
        }
        val match = TASK_HEADER_REGEX.matchEntire(headerLine) ?: return null

        val command = match.groupValues[1].trim()
        val taskId = match.groupValues[2].trim()
        val accountId = normalizeAccountId(match.groupValues[3].trim())
        val prompt = if (firstNewline > 0) {
            normalized.substring(firstNewline + 1).trim()
        } else {
            ""
        }

        val isFileTask = command == "FILETASK"
        if (!isFileTask && prompt.isEmpty()) return null
        if (isFileTask && fileId.isNullOrBlank()) return null

        val effectivePrompt = prompt.ifEmpty { "Tolong proses file terlampir." }

        return CourierTask(
            taskId = taskId,
            accountId = accountId,
            prompt = effectivePrompt,
            messageId = messageId,
            chatId = chatId,
            isFileTask = isFileTask,
            fileId = fileId,
            fileName = fileName,
            fileSize = fileSize
        )
    }

    fun parseDelegation(responseText: String): DelegationDirective? {
        LANJUT_REGEX.find(responseText)?.let { match ->
            val first = normalizeAccountId(match.groupValues[1].trim())
            val second = normalizeAccountId(match.groupValues[2].trim())
            val instruction = match.groupValues[3].trim()
            if (instruction.isNotEmpty()) {
                return DelegationDirective.Lanjut(first, second, instruction)
            }
        }

        KERJAKAN_REGEX.find(responseText)?.let { match ->
            val target = normalizeAccountId(match.groupValues[1].trim())
            val instruction = match.groupValues[2].trim()
            if (instruction.isNotEmpty()) {
                return DelegationDirective.Kerjakan(target, instruction)
            }
        }

        return null
    }

    fun formatResult(taskId: String, resultBody: String): String {
        return "RESULT $taskId\n${resultBody.trim()}"
    }

    fun formatFileResultCaption(taskId: String, resultBody: String): String {
        val body = resultBody.trim()
        val full = if (body.isNotEmpty()) {
            "RESULT_FILE $taskId\n$body"
        } else {
            "RESULT_FILE $taskId"
        }
        return if (full.length <= 1024) full else full.substring(0, 1021) + "..."
    }

    fun normalizeAccountId(raw: String): String {
        val trimmed = raw.trim()
        return when (trimmed.lowercase()) {
            "1", "akun1", "akun_1" -> "akun_1"
            "2", "akun2", "akun_2" -> "akun_2"
            "3", "akun3", "akun_3" -> "akun_3"
            else -> trimmed.lowercase()
        }
    }
}

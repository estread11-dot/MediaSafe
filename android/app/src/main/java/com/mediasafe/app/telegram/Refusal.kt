package com.mediasafe.app.telegram

/** Почему Telegram отказал и сколько просит подождать. */
data class Refusal(val reason: Reason, val text: String = "", val retryAfterSeconds: Double = 0.0) {

    enum class Reason {
        /** Нет связи с Telegram. */
        NETWORK,

        /** Telegram просит подождать. */
        BUSY,

        /** Вход в аккаунт завершён. */
        SIGNED_OUT,

        /** Группы больше нет или пользователь из неё вышел. */
        NO_GROUP,

        /** В этой группе такие файлы отправлять нельзя. */
        NO_RIGHTS,

        /** Telegram отказался принять именно этот файл. */
        REJECTED,
    }

    companion object {
        private val noRights = listOf(
            "write access", "not enough rights", "have no rights", "administrator rights", "forbidden", "chat_restricted", "chat_admin_required",
            "user_banned_in_channel", "chat_guest_send",
        )
        private val noGroup = listOf("chat not found", "chat_id_invalid", "channel_private", "channel_invalid", "peer_id_invalid", "deactivated", "can't access the chat")
        private val waiting = Regex("(?:retry after |_WAIT_)(\\d+)", RegexOption.IGNORE_CASE)

        fun of(error: TdError, retryAfter: Double = 0.0): Refusal {
            val text = error.message.orEmpty()
            val lower = text.lowercase()
            val wait = waiting.find(text)?.groupValues?.get(1)?.toDoubleOrNull() ?: retryAfter
            val reason = when {
                error.code == 429 || wait > 0 -> Reason.BUSY
                error.code == 401 || "unauthorized" in lower -> Reason.SIGNED_OUT
                noGroup.any { it in lower } -> Reason.NO_GROUP
                error.code == 403 || noRights.any { it in lower } -> Reason.NO_RIGHTS
                isConnection(error) -> Reason.NETWORK
                else -> Reason.REJECTED
            }
            return Refusal(reason, text, wait)
        }

        /** Сбой связи или самого сервера: ответа по существу Telegram не дал. */
        fun isConnection(error: TdError) = error.code >= 500 || error.code <= 0
    }
}

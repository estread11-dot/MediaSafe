package com.mediasafe.app.vault

/**
 * Адрес сайта внутри текста.
 *
 * @param start где начинается.
 * @param end где кончается.
 * @param url что открывать в браузере.
 */
data class Address(val start: Int, val end: Int, val url: String) {
    /** Сайт без www. */
    val host: String get() = Addresses.hostOf(url).removePrefix("www.")
}

/** Находит в тексте ссылки. Как и Telegram, узнаёт и такие, у которых нет «https://» в начале: vk.com/example. */
object Addresses {
    private const val ENDINGS = "com|ru|рф|su|org|net|info|me|io|be|tv|ua|by|kz|cc|gg|ai|co|uk|de|fr|eu|dev|app|online|site|store|shop|club|pro|xyz|link|news|media|video|cloud"

    // Перед адресом не должно быть буквы или @: почта и хвост слова ссылками не считаются.
    private val shape = Regex(
        """(?<![\p{L}\p{N}_@.\-/])(?:https?://[^\s<>«»"]+|(?:[\p{L}\d](?:[\p{L}\d-]*[\p{L}\d])?\.)+(?:$ENDINGS)(?![\p{L}\d@-])(?:[/?#][^\s<>«»"]*)?)""",
        setOf(RegexOption.IGNORE_CASE),
    )

    fun find(text: String): List<Address> {
        // В большинстве подписей точки посреди слова нет, и искать там нечего.
        if ('.' !in text) return emptyList()
        return shape.findAll(text).mapNotNull { match ->
            val own = trim(match.value)
            val url = if (own.startsWith("http://", true) || own.startsWith("https://", true)) own else "https://$own"
            Address(match.range.first, match.range.first + own.length, url).takeIf { '.' in hostOf(url) }
        }.toList()
    }

    /** Точка и скобка в конце относятся к предложению, а не к ссылке. Но скобка бывает и частью адреса, если открылась в нём же. */
    private fun trim(address: String): String {
        var end = address.length
        while (end > 0) {
            val last = address[end - 1]
            val own = address.substring(0, end)
            if (last !in ".,;:!?'\"»…" && !(last == ')' && own.count { it == '(' } < own.count { it == ')' })) break
            end--
        }
        return address.substring(0, end)
    }

    /** URI не принимает русских букв, поэтому сайт берётся прямо из текста. */
    fun hostOf(url: String): String = url.substringAfter("://").takeWhile { it != '/' && it != '?' && it != '#' }.substringAfterLast('@').substringBefore(':')
}

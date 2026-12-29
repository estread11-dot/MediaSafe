package com.mediasafe.app.crypto

/**
 * Главный ключ, завёрнутый паролем: для другого устройства и на случай поломки этого. Он лежит в файле .mskey. Без
 * пароля файл бесполезен.
 */
object RecoveryKey {
    private const val MARK = "MSKEY1"

    fun wrap(key: ArchiveKey, password: String, cost: PasswordCost = PasswordCost.USUAL): String = key.expose { PasswordSeal.seal(MARK, it, password, cost) }

    /** Похожа ли строка на ключ восстановления. Пароль для этого не нужен. */
    fun looks(text: String) = PasswordSeal.sizeOf(MARK, text) == ArchiveKey.SIZE

    /** Null, если пароль неверный или запись испорчена. */
    fun unwrap(text: String, password: String): ArchiveKey? {
        if (!looks(text)) return null
        val master = PasswordSeal.open(MARK, text, password) ?: return null
        return ArchiveKey(master).also { master.fill(0) }
    }
}

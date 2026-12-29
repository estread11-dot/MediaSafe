package com.mediasafe.app.ui

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.mediasafe.app.App
import com.mediasafe.app.crypto.LinkCode
import com.mediasafe.app.crypto.RecoveryKey
import com.mediasafe.app.storage.ArchiveLock
import com.mediasafe.app.telegram.ChatInfo
import com.mediasafe.app.telegram.CodeSentTo
import com.mediasafe.app.telegram.SignIn
import com.mediasafe.app.telegram.TdError
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class SetupStep(val stage: Int) { LOADING(1), START(1), LINK_SCAN(1), LINK_PASSWORD(1), KEYS(1), PHONE(2), CODE(2), EMAIL(2), EMAIL_CODE(2), PASSWORD(2), OFFICIAL_APP(2), ARCHIVE(3), NEW_ARCHIVE(3), OLD_ARCHIVE(3), SAVE_KEY(3), GROUP(4) }

/**
 * Первый запуск. С кодом с компьютера почти всё подставляется само, а без него шаги такие: ключи Telegram, вход, пароль
 * архива, группа. Каждый шаг нужен один раз.
 */
class SetupModel(application: Application) : AndroidViewModel(application) {
    private val engine = (application as App).engine

    var step by mutableStateOf(SetupStep.LOADING)
        private set
    var busy by mutableStateOf(false)
        private set
    var error by mutableStateOf("")
    var hint by mutableStateOf("")
        private set

    /** Код для входа пришёл в приложение Telegram, и туда можно сразу перейти. */
    var isCodeInTelegram by mutableStateOf(false)
        private set

    /** Код с компьютера, который прочитала камера. Без пароля он бесполезен. */
    private var code = ""

    /** Телефон подключается по коду с компьютера: шагов меньше, и группа уже известна. */
    var isLinking by mutableStateOf(false)
        private set

    /** Ключ восстановления, который только что создан или прочитан. Без пароля он бесполезен. */
    var recovery by mutableStateOf("")
        private set

    init {
        viewModelScope.launch { engine.account.state.collect(::show) }
    }

    private fun show(state: SignIn) {
        error = ""
        when (state) {
            SignIn.Loading -> step = SetupStep.LOADING
            is SignIn.NeedKeys -> {
                step = if (state.refusal == null) SetupStep.START else SetupStep.KEYS
                error = state.refusal?.let(Messages::signIn).orEmpty()
            }
            is SignIn.NeedPhone -> {
                step = SetupStep.PHONE
                error = state.refusal?.let(Messages::signIn).orEmpty()
            }
            is SignIn.NeedCode -> {
                hint = when (state.sentTo) {
                    CodeSentTo.TELEGRAM_APP -> "Telegram прислал код в само приложение Telegram, в чат «Telegram». Посмотрите его там и вернитесь сюда."
                    CodeSentTo.SMS -> "Код придёт по SMS."
                    CodeSentTo.CALL -> "Telegram позвонит вам. Код продиктуют, или им будут последние цифры номера, с которого звонят."
                    CodeSentTo.OTHER -> "Telegram отправил вам код."
                }
                isCodeInTelegram = state.sentTo == CodeSentTo.TELEGRAM_APP
                step = SetupStep.CODE
            }
            SignIn.NeedEmail -> step = SetupStep.EMAIL
            is SignIn.NeedEmailCode -> {
                hint = "Код отправлен на почту ${state.email}."
                isCodeInTelegram = false
                step = SetupStep.EMAIL_CODE
            }
            is SignIn.NeedPassword -> {
                hint = if (state.hint.isEmpty()) "" else "Ваша подсказка: ${state.hint}"
                step = SetupStep.PASSWORD
            }
            is SignIn.NeedOfficialApp -> {
                hint = if (state.notRegistered) "На этот номер ещё нет аккаунта Telegram. Сначала зарегистрируйтесь в приложении Telegram, а потом войдите здесь."
                else "Для этого номера Telegram просит оформить подписку в своём приложении. Сделайте это там, а потом войдите здесь."
                step = SetupStep.OFFICIAL_APP
            }
            // Пока пользователь занят паролем или группой, перемены связи его не касаются.
            is SignIn.Ready -> if (step.stage < 3) afterSignIn()
        }
    }

    private fun afterSignIn() {
        isLinking = false
        step = if (engine.lock.state.value == com.mediasafe.app.storage.LockState.EMPTY) SetupStep.ARCHIVE else SetupStep.GROUP
    }

    fun go(next: SetupStep) {
        error = ""
        step = next
    }

    /** Архив отвязали или из приложения вышли: начинаем с того места, где это имеет смысл. */
    fun again() = show(engine.account.state.value).also { if (engine.account.state.value is SignIn.Ready) afterSignIn() }

    /** Берёт код, который прочитала камера. Null, если он подошёл, а иначе — что с ним не так. */
    fun takeCode(text: String): String? = when {
        LinkCode.looks(text) -> {
            code = text.trim()
            go(SetupStep.LINK_PASSWORD)
            null
        }
        // Если в Telegram уже вошли, хватит и одного ключа.
        RecoveryKey.looks(text) && engine.account.state.value is SignIn.Ready -> {
            takeKey(text)
            null
        }
        RecoveryKey.looks(text) -> "Это ключ восстановления. Обновите МедиаСейф на компьютере до версии 1.5: в меню появится «Подключить телефон»."
        else -> "Это другой код. Нужен тот, что показывает МедиаСейф на компьютере: меню, «Подключить телефон»."
    }

    /** От чтения кода возвращаются туда, откуда за ним пришли. */
    fun leaveCode() = go(
        when (engine.account.state.value) {
            is SignIn.Ready -> SetupStep.OLD_ARCHIVE
            is SignIn.NeedPhone -> SetupStep.PHONE
            else -> SetupStep.START
        },
    )

    /** Пароль от кода становится и паролем архива на этом телефоне. Потом его можно сменить. */
    fun join(password: String) = if (password.isEmpty()) error = "Введите пароль архива." else attempt {
        val link = withContext(Dispatchers.Default) { LinkCode.unwrap(code, password) } ?: return@attempt run { error = "Пароль не подошёл. Нужен тот, которым архив открывается на компьютере." }
        // Архив откроется раньше, чем закончится вход, а показывать его ещё рано.
        isLinking = true
        var joined = false
        try {
            joined = withContext(Dispatchers.Default) { engine.join(link, password) }
            if (joined) code = "" else error = "На этом телефоне уже есть другой архив."
        } finally {
            link.key.erase()
            if (!joined || engine.account.state.value is SignIn.Ready) isLinking = false
        }
    }

    fun useKeys(id: String, hash: String) {
        val number = id.filter { it in '0'..'9' }.toIntOrNull() ?: 0
        when {
            number <= 0 -> error = "api_id — это несколько цифр. Проверьте его."
            hash.length != Messages.HASH_LENGTH -> error = "В api_hash должно быть ${Messages.HASH_LENGTH} знака, а набрано ${hash.length}."
            else -> attempt { engine.account.useKeys(number, hash) }
        }
    }

    fun sendPhone(typed: String) {
        val number = "+" + typed.filter { it in '0'..'9' }
        if (number.length < 8) error = "Напишите номер целиком, с кодом страны." else attempt { engine.account.sendPhone(number) }
    }

    fun sendCode(code: String) = when {
        code.isBlank() -> error = "Введите код."
        step == SetupStep.EMAIL_CODE -> attempt { engine.account.sendEmailCode(code.trim()) }
        else -> attempt { engine.account.sendCode(code.trim()) }
    }

    fun resend() = attempt { engine.account.resendCode() }
    fun sendEmail(email: String) = attempt { engine.account.sendEmail(email.trim()) }
    fun sendPassword(password: String) = if (password.isEmpty()) error = "Введите пароль." else attempt { engine.account.sendPassword(password) }
    fun otherNumber() = attempt { engine.account.signOut() }

    fun createArchive(password: String, again: String, started: () -> Unit) {
        when {
            password.length < ArchiveLock.SHORTEST_PASSWORD -> error = "Нужно не меньше ${ArchiveLock.SHORTEST_PASSWORD} знаков. Лучше всего фраза из нескольких слов."
            password != again -> error = "Пароли не совпадают. Наберите второй ещё раз."
            else -> attempt {
                started()
                withContext(Dispatchers.Default) {
                    engine.lock.create(password)
                    recovery = engine.lock.export(password)
                }
                step = SetupStep.SAVE_KEY
            }
        }
    }

    fun takeKey(text: String) {
        if (RecoveryKey.looks(text)) {
            recovery = text.trim()
            go(SetupStep.OLD_ARCHIVE)
        } else {
            error = "Это не ключ восстановления МедиаСейфа."
        }
    }

    fun forgetKey() {
        recovery = ""
    }

    /** Пароль от ключа становится и паролем архива на этом телефоне. Потом его можно сменить. */
    fun openArchive(password: String) = when {
        recovery.isEmpty() -> error = "Сначала прочитайте код или выберите файл с ключом."
        password.isEmpty() -> error = "Введите пароль архива."
        else -> attempt {
            if (withContext(Dispatchers.Default) { engine.lock.import(recovery, password, password) }) {
                engine.options.update { it.copy(keySaved = true) }
                step = SetupStep.GROUP
            } else {
                error = "Пароль к этому ключу не подошёл."
            }
        }
    }

    private fun attempt(work: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = ""
        viewModelScope.launch {
            try {
                work()
            } catch (e: TdError) {
                error = Messages.signIn(e)
            } catch (e: java.io.IOException) {
                error = Messages.of(e)
            } finally {
                busy = false
            }
        }
    }
}

/** Выбор группы: и при первом запуске, и потом. */
class PickerModel(application: Application) : AndroidViewModel(application) {
    private val engine = (application as App).engine
    var all by mutableStateOf<List<ChatInfo>?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    var error by mutableStateOf("")
        private set

    /** Список чатов читается только здесь, когда пользователь сам пришёл выбирать. */
    fun load() = attempt {
        all = null
        val connected = engine.catalog.all.map { it.chatId }.toSet()
        all = engine.chats.list().filter { it.id !in connected }
    }

    fun create(title: String, channel: Boolean, done: (ChatInfo) -> Unit) {
        if (title.isBlank()) error = "Напишите название." else attempt { done(engine.chats.create(title.trim(), channel)) }
    }

    /** Пока список был на экране, в группе могли включить автоудаление, поэтому смотрим ещё раз. */
    fun pick(chat: ChatInfo, done: (ChatInfo) -> Unit) = attempt {
        val fresh = engine.chats.find(chat.id) ?: throw TdError(400, "Chat not found")
        if (fresh.autoDelete > 0) throw TdError(400, Messages.SELF_DELETING)
        done(fresh)
    }

    private fun attempt(work: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = ""
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { work() }
            } catch (e: TdError) {
                error = Messages.of(e)
                if (all == null) all = emptyList()
            } finally {
                busy = false
            }
        }
    }
}

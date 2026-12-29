package com.mediasafe.app.ui

import android.content.Intent
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.LifecycleEventEffect
import com.mediasafe.app.R
import com.mediasafe.app.telegram.ChatInfo

const val KEY_FILE = "Ключ МедиаСейфа.mskey"

@Composable
fun SetupScreen(model: AppModel, setup: SetupModel) {
    val context = LocalContext.current
    val step = setup.step
    BackHandler(step in setOf(SetupStep.LINK_SCAN, SetupStep.LINK_PASSWORD, SetupStep.KEYS, SetupStep.NEW_ARCHIVE, SetupStep.OLD_ARCHIVE)) {
        when (step) {
            SetupStep.LINK_SCAN, SetupStep.LINK_PASSWORD -> setup.leaveCode()
            SetupStep.KEYS -> setup.go(SetupStep.START)
            else -> setup.go(SetupStep.ARCHIVE)
        }
    }
    if (step == SetupStep.LINK_SCAN) return ScanScreen(model, setup::takeCode, setup::leaveCode)

    val openFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let { readSmall(context, it) }?.let(setup::takeKey) }
    val saveFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null) if (saveRecovery(context, uri, setup.recovery)) {
            model.engine.options.update { it.copy(keySaved = true) }
            model.savingKey = false
            setup.go(SetupStep.GROUP)
        } else {
            setup.error = if (setup.recovery.isEmpty()) "Ключ не сохранился: телефон успел закрыть приложение. Сохраните его потом: меню, «Ключ восстановления»." else "Файл с ключом не записался. Выберите другую папку."
        }
    }

    Backdrop {
        Logo(84.dp)
        Text("МедиаСейф", color = skin.ink, fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
        Note(
            when {
                step == SetupStep.LOADING -> "Соединяюсь с Telegram"
                step == SetupStep.START -> "Фото, видео и файлы под замком"
                step == SetupStep.LINK_PASSWORD || setup.isLinking -> "Подключение к компьютеру"
                step.stage == 1 -> "Шаг 1 из 4. Ключи Telegram"
                step.stage == 2 -> "Шаг 2 из 4. Вход в аккаунт"
                step.stage == 3 -> "Шаг 3 из 4. Архив и пароль"
                else -> "Шаг 4 из 4. Группа"
            },
        )
        if (step != SetupStep.START && step != SetupStep.LINK_PASSWORD && !setup.isLinking) Row(Modifier.padding(horizontal = 40.dp), Arrangement.spacedBy(6.dp)) {
            for (i in 1..4) Box(Modifier.weight(1f).heightIn(3.dp).background(if (i < step.stage) skin.accent else if (i == step.stage) skin.accent.copy(alpha = 0.5f) else skin.line, RoundedCornerShape(2.dp)))
        }
        when (step) {
            SetupStep.LOADING -> {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Note("Обычно это занимает несколько секунд. Если долго ничего не происходит, проверьте интернет. Если Telegram у вас работает только через VPN, включите VPN.", align = TextAlign.Center)
                TextAction("Ввести ключи заново") { setup.go(SetupStep.KEYS) }
            }
            SetupStep.START -> {
                Step("С чего начнём?", "Если МедиаСейф уже есть на компьютере, телефон подключится к нему почти сам.")
                Choice("Подключить к компьютеру", "Наведите камеру на код с его экрана. Ключи и номер набирать не придётся", R.drawable.ic_qr) { setup.go(SetupStep.LINK_SCAN) }
                Choice("Начать без компьютера", "Понадобятся ключи Telegram: api_id и api_hash", R.drawable.ic_key) { setup.go(SetupStep.KEYS) }
                TextAction("Что увидит Telegram?") { model.ask(Dialog.Privacy) }
            }
            SetupStep.LINK_PASSWORD -> {
                var password by remember { mutableStateOf("") }
                Read("Код прочитан.")
                Step("Введите пароль архива", "Тот же, которым архив открывается на компьютере.")
                SecretField(password, "Пароль архива", onDone = { setup.join(password) }) { password = it }
                Next(setup, "Подключить") { setup.join(password) }
                TextAction("Назад", onClick = setup::leaveCode)
            }
            SetupStep.LINK_SCAN -> Unit
            SetupStep.KEYS -> Keys(setup) { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://my.telegram.org/apps"))) }
            SetupStep.PHONE -> {
                var phone by remember { mutableStateOf("+") }
                Step("Ваш номер телефона", "Тот, на который зарегистрирован Telegram. Приложение войдёт в ваш аккаунт как ещё одно устройство. Читать оно будет только те группы, которые вы сами выберете.")
                Field(phone, "Номер с кодом страны", type = KeyboardType.Phone, onDone = { setup.sendPhone(phone) }) { phone = it }
                Next(setup, "Получить код") { setup.sendPhone(phone) }
                TextAction("Подключить к компьютеру") { setup.go(SetupStep.LINK_SCAN) }
                TextAction("Изменить ключи") { setup.go(SetupStep.KEYS) }
            }
            SetupStep.CODE, SetupStep.EMAIL_CODE -> {
                var code by remember(step) { mutableStateOf("") }
                Step("Введите код", setup.hint)
                Field(code, "Код", type = KeyboardType.Number, onDone = { setup.sendCode(code) }) { code = it }
                Note("Никому не сообщайте этот код, даже поддержке.")
                // За кодом уходят в Telegram. Запирать архив на это время незачем.
                LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { model.app.goingAway() }
                Next(setup, "Войти") { setup.sendCode(code) }
                if (setup.isCodeInTelegram) TextAction("Открыть Telegram") { if (!Telegram.openCodes(context)) setup.error = "На этом телефоне приложения Telegram нет. Код придёт туда, где вы уже вошли в Telegram." }
                Row {
                    TextAction("Прислать ещё раз", onClick = setup::resend)
                    TextAction("Другой номер", onClick = setup::otherNumber)
                }
            }
            SetupStep.EMAIL -> {
                var email by remember { mutableStateOf("") }
                Step("Почта для входа", "Telegram просит указать адрес почты, на который он будет присылать коды.")
                Field(email, "Адрес почты", type = KeyboardType.Email, onDone = { setup.sendEmail(email) }) { email = it }
                Next(setup, "Дальше") { setup.sendEmail(email) }
            }
            SetupStep.PASSWORD -> {
                var password by remember { mutableStateOf("") }
                Step("Облачный пароль", "Это пароль, который вы сами придумали в настройках Telegram. Приложение его не запоминает.")
                SecretField(password, "Пароль", onDone = { setup.sendPassword(password) }) { password = it }
                if (setup.hint.isNotEmpty()) Note(setup.hint)
                Next(setup, "Войти") { setup.sendPassword(password) }
                TextAction("Другой номер", onClick = setup::otherNumber)
            }
            SetupStep.OFFICIAL_APP -> {
                Step("Нужно приложение Telegram", setup.hint)
                Next(setup, "Войти с другим номером", setup::otherNumber)
            }
            SetupStep.ARCHIVE -> {
                Step("У вас уже есть архив?", "Архив — это ваши зашифрованные материалы в Telegram. Ключ от него есть только у вас.")
                Choice("Нет, создать новый", "Если вы пользуетесь МедиаСейфом впервые") { setup.go(SetupStep.NEW_ARCHIVE) }
                Choice("Да, на компьютере или другом телефоне", "Понадобятся ключ восстановления и пароль от архива") {
                    setup.forgetKey()
                    setup.go(SetupStep.OLD_ARCHIVE)
                }
                TextAction("Что увидит Telegram?") { model.ask(Dialog.Privacy) }
            }
            SetupStep.NEW_ARCHIVE -> {
                var password by remember { mutableStateOf("") }
                var again by remember { mutableStateOf("") }
                val create = { setup.createArchive(password, again) { model.savingKey = true } }
                Step("Придумайте пароль", "Им архив открывается на каждом устройстве. Лучше всего фраза из нескольких слов, которую легко запомнить и трудно угадать.")
                SecretField(password, "Пароль") { password = it }
                SecretField(again, "Ещё раз", onDone = create) { again = it }
                Warning("Забытый пароль не восстановит никто: ни приложение, ни Telegram. Без него материалы не откроются. Запишите его на бумаге и храните отдельно от телефона.")
                Next(setup, "Создать архив", create)
                TextAction("Назад") { setup.go(SetupStep.ARCHIVE) }
            }
            SetupStep.OLD_ARCHIVE -> {
                var password by remember { mutableStateOf("") }
                Step("Откройте свой архив", "На компьютере или другом телефоне откройте «Подключить телефон»: там появится код.")
                if (setup.recovery.isEmpty()) {
                    Choice("Навести камеру на код", "Быстрее всего", R.drawable.ic_qr) { setup.go(SetupStep.LINK_SCAN) }
                    Choice("Выбрать файл с ключом", "Если вы перенесли его на телефон по кабелю", R.drawable.ic_key) {
                        model.app.goingAway()
                        openFile.launch(arrayOf("*/*"))
                    }
                } else {
                    Read("Ключ прочитан. Теперь введите пароль архива.")
                    SecretField(password, "Пароль архива", onDone = { setup.openArchive(password) }) { password = it }
                    Next(setup, "Открыть архив") { setup.openArchive(password) }
                }
                TextAction("Назад") { setup.go(SetupStep.ARCHIVE) }
            }
            SetupStep.SAVE_KEY -> {
                Step("Сохраните ключ восстановления", "Если телефон потеряется или сломается, открыть архив можно будет только с ключом. Он же нужен, чтобы открыть архив на компьютере.")
                Note("Файл с ключом зашифрован вашим паролем: сам по себе он бесполезен. Храните его в надёжном месте, но не рядом с паролем.")
                Next(setup, "Сохранить файл с ключом") {
                    model.app.goingAway()
                    saveFile.launch(KEY_FILE)
                }
                TextAction("Сделаю это позже") {
                    model.savingKey = false
                    setup.go(SetupStep.GROUP)
                }
            }
            SetupStep.GROUP -> {
                Step("Где хранить архив?", "Выберите закрытую группу или канал. Потом можно добавить и другие. То, что в группе уже лежит, приложение не тронет.")
                Picker(model::connect)
            }
        }
        // У этих шагов главной кнопки нет.
        if (step == SetupStep.LOADING || step == SetupStep.START || step == SetupStep.ARCHIVE || step == SetupStep.OLD_ARCHIVE && setup.recovery.isEmpty()) ErrorText(setup.error)
    }
}

@Composable
private fun Step(title: String, text: String) = Column(Modifier.fillMaxWidth().padding(top = 8.dp), Arrangement.spacedBy(8.dp)) {
    Text(title, color = skin.ink, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
    if (text.isNotEmpty()) Note(text)
}

@Composable
private fun Read(text: String) = Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
    Icon(painterResource(R.drawable.ic_check), null, Modifier.size(24.dp), skin.green)
    Note(text, color = skin.green)
}

/** Главная кнопка шага. Отказ стоит над ней: под кнопкой его закрыла бы клавиатура. */
@Composable
private fun Next(setup: SetupModel, text: String, onClick: () -> Unit) {
    ErrorText(setup.error)
    MainButton(text, busy = setup.busy, onClick = onClick)
}

@Composable
private fun Choice(title: String, note: String, icon: Int? = null, onClick: () -> Unit) = Row(
    Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).border(1.dp, skin.line, RoundedCornerShape(14.dp)).clickable(role = Role.Button, onClick = onClick).padding(18.dp, 14.dp),
    Arrangement.spacedBy(16.dp),
    Alignment.CenterVertically,
) {
    if (icon != null) Icon(painterResource(icon), null, Modifier.size(26.dp), skin.accent)
    Column {
        Text(title, color = skin.ink, fontSize = 16.sp, fontWeight = FontWeight.Medium)
        Note(note)
    }
}

@Composable
private fun ColumnScope.Keys(setup: SetupModel, openSite: () -> Unit) {
    var id by remember { mutableStateOf("") }
    var hash by remember { mutableStateOf("") }
    Step("Ключи Telegram", "Это api_id и api_hash, которые Telegram выдал вам на сайте my.telegram.org в разделе «API development tools». Они такие же, как в «Рабочей камере».")
    Note("Это как пин-код от карты: вводите их только здесь и никому не показывайте. Набрать нужно один раз, приложение запомнит их в зашифрованном виде.")
    Field(id, "api_id", type = KeyboardType.Number) { id = it.filter(Char::isDigit).take(12) }
    SecretField(hash, "api_hash", onDone = { setup.useKeys(id, hash) }) { hash = Messages.cleanHash(it) }
    Note(if (hash.length == Messages.HASH_LENGTH) "Набраны все 32 знака. Сверьте их ещё раз." else "Набрано ${hash.length} из 32. Бывают только цифры и буквы a, b, c, d, e, f.", Modifier.fillMaxWidth())
    Next(setup, "Дальше") { setup.useKeys(id, hash) }
    TextAction("Ключей ещё нет? Открыть сайт", Modifier.align(Alignment.CenterHorizontally), onClick = openSite)
}

/** Создать новую закрытую группу или выбрать из готовых. */
@Composable
fun Picker(done: (ChatInfo) -> Unit) {
    val activity = LocalActivity.current as ComponentActivity
    val picker = remember { ViewModelProvider(activity)[PickerModel::class.java] }
    var title by remember { mutableStateOf("") }
    var channel by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { picker.load() }
    val pick = { chat: ChatInfo -> picker.pick(chat, done) }
    Field(title, "Новая закрытая группа", hint = "Например, Мой архив", onDone = { picker.create(title, channel, done) }) { title = it.take(128) }
    Row(Modifier.fillMaxWidth().clickable(role = Role.Checkbox) { channel = !channel }, verticalAlignment = Alignment.CenterVertically) {
        Checkbox(channel, { channel = it })
        Text("Создать канал вместо группы", color = skin.ink, fontSize = 15.sp)
    }
    MainButton("Создать", busy = picker.busy && picker.all != null) { picker.create(title, channel, done) }
    Note("В ней будете только вы. Название увидит Telegram, поэтому не пишите в нём ничего личного.")
    Text("Или выберите готовую", Modifier.fillMaxWidth(), color = skin.link, fontSize = 15.sp, fontWeight = FontWeight.Medium)
    val all = picker.all
    when {
        all == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
        all.isEmpty() && picker.error.isEmpty() -> Note("Других закрытых групп и каналов, куда вам можно отправлять файлы, нет.")
        else -> LazyColumn(Modifier.fillMaxWidth().heightIn(max = 260.dp)) {
            items(all, key = { it.id }) { chat ->
                Row(Modifier.fillMaxWidth().clickable(role = Role.Button) { pick(chat) }.padding(vertical = 7.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                    Avatar(chat.title, circleOf(chat.id), 44.dp)
                    Column {
                        Text(chat.title, color = skin.ink, fontSize = 16.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Note((if (chat.isChannel) "канал" else "группа") + ", " + (if (chat.members <= 1) "только вы" else Words.members(chat.members)) + if (chat.autoDelete > 0) ", автоудаление ${Words.after(chat.autoDelete)}" else "")
                    }
                }
            }
        }
    }
    ErrorText(picker.error)
}


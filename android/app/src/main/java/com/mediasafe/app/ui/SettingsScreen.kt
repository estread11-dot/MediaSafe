package com.mediasafe.app.ui

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mediasafe.app.BuildConfig
import com.mediasafe.app.R
import com.mediasafe.app.storage.FeedVideo
import com.mediasafe.app.storage.Options
import com.mediasafe.app.storage.Section
import com.mediasafe.app.storage.Theme
import com.mediasafe.app.telegram.SignIn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/** Страницы настроек. Называются так же, как в Telegram, а внутри то, что есть в этом приложении. */
enum class OptionsPage(val title: String, val note: String) {
    CHATS("Настройки чатов", "Обои, ночной режим, размер текста"),
    PRIVACY("Конфиденциальность", "Замок, отпечаток, пароль"),
    DATA("Данные и память", "Видео в ленте, копии на телефоне"),
    FOLDERS("Папки с чатами", "Какие вкладки показывать"),
    DEVICES("Устройства", "Подключить другой телефон"),
    UPDATES("Обновления", "Новые версии приложения"),
}

/** Настройки: вкладка внизу, как в Telegram. */
@Composable
fun SettingsScreen(model: AppModel) {
    val signIn by model.engine.account.state.collectAsStateWithLifecycle()
    val activity = LocalActivity.current
    StatusIcons(!skin.dark, !skin.dark)
    Box(Modifier.fillMaxSize().background(skin.ground)) {
        Column(Modifier.fillMaxSize().verticalScroll(model.settingsPlace).windowInsetsPadding(WindowInsets.navigationBars).padding(bottom = 96.dp)) {
            val ready = signIn as? SignIn.Ready
            val name = ready?.name?.ifBlank { null } ?: "Telegram"
            Column(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.statusBars).padding(24.dp, 26.dp, 24.dp, 14.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Avatar(name, circleOf(name), 96.dp)
                Text(name, Modifier.padding(top = 13.dp).semantics { heading() }, color = skin.ink, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                Text(ready?.phone?.ifEmpty { null }?.let(Words::phone) ?: "Аккаунт Telegram", Modifier.padding(top = 2.dp), color = skin.sub, fontSize = 15.sp)
            }
            Card {
                for ((page, icon, tint) in listOf(
                    Triple(OptionsPage.CHATS, R.drawable.ic_note, Tints.Orange), Triple(OptionsPage.PRIVACY, R.drawable.ic_lock, Tints.Green), Triple(OptionsPage.DATA, R.drawable.ic_storage, Tints.Sky),
                    Triple(OptionsPage.FOLDERS, R.drawable.ic_folder, Tints.Teal), Triple(OptionsPage.DEVICES, R.drawable.ic_devices, Tints.Red),
                    Triple(OptionsPage.UPDATES, R.drawable.ic_save, Tints.Grey),
                )) CardRow(icon, tint, page.title, page.note) { model.open(Screen.Options(page)) }
            }
            Card {
                CardRow(R.drawable.ic_key, Tints.Orange, "Ключ восстановления", "Файл на случай поломки телефона") { model.ask(Dialog.Recovery) }
                CardRow(R.drawable.ic_shield, Tints.Teal, "Страховка от удаления", "Копия каждого файла во второй группе") { model.ask(Dialog.Insurance) }
                CardRow(R.drawable.ic_eye, Tints.Sky, "Что видит Telegram") { model.ask(Dialog.Privacy) }
            }
            Card {
                CardRow(R.drawable.ic_file, Tints.Grey, "Библиотеки и лицензии") {
                    val text = activity?.assets?.open("licenses/README.txt")?.use { String(it.readBytes()) }.orEmpty()
                    model.ask(Dialog.Info("Библиотеки и лицензии", text.lines().drop(2).joinToString("\n") { it.replace(Regex(" {2,}"), ": ") }.trim()))
                }
                CardRow(R.drawable.ic_exit, Tints.Red, "Выйти из Telegram", ink = skin.red) {
                    model.ask(Dialog.Question("Выйти из Telegram?", "Архив и ключ останутся на этом телефоне, но отправлять и скачивать файлы нельзя будет, пока вы не войдёте снова.", "Выйти", danger = true) { model.engine.account.signOut() })
                }
            }
            Note("МедиаСейф ${BuildConfig.VERSION_NAME}. Приложение неофициальное и с компанией Telegram не связано. Работает через официальную библиотеку TDLib.", Modifier.padding(28.dp, 10.dp))
        }
        BottomBar(model, Screen.Settings, Modifier.align(Alignment.BottomCenter))
    }
}

/** Одна страница настроек. Всё применяется сразу. */
@Composable
fun OptionsScreen(model: AppModel, page: OptionsPage) {
    StatusIcons(!skin.dark, !skin.dark)
    Column(Modifier.fillMaxSize().background(skin.ground)) {
        TopBar {
            IconAction(R.drawable.ic_back, "Назад") { model.back() }
            BarTitle(page.title, modifier = Modifier.padding(start = 10.dp))
        }
        Column(Modifier.verticalScroll(rememberScrollState()).windowInsetsPadding(WindowInsets.navigationBars).padding(top = 6.dp, bottom = 20.dp)) {
            val options by model.engine.options.state.collectAsStateWithLifecycle()
            when (page) {
                OptionsPage.CHATS -> ChatsPage(model, options)
                OptionsPage.PRIVACY -> PrivacyPage(model, options)
                OptionsPage.DATA -> DataPage(model, options)
                OptionsPage.FOLDERS -> FoldersPage(model, options)
                OptionsPage.DEVICES -> DevicesPage(model)
                OptionsPage.UPDATES -> UpdatesPage(model, options)
            }
        }
    }
}

@Composable
private fun ChatsPage(model: AppModel, options: Options) {
    val store = model.engine.options
    Caption("Размер текста сообщений")
    Card {
        // Сами буквы в примере меняются сразу, а запоминается размер, когда ползунок отпустили.
        val room = (Options.LARGEST_TEXT - Options.SMALLEST_TEXT).toFloat()
        var place by remember(options.textSize) { mutableFloatStateOf((options.textSize - Options.SMALLEST_TEXT) / room) }
        val size = Options.SMALLEST_TEXT + (place * room).roundToInt()
        Row(Modifier.padding(16.dp, 2.dp), verticalAlignment = Alignment.CenterVertically) {
            ThinSlider(place, "Размер текста", Modifier.weight(1f), onChange = { place = it }) { store.update { it.copy(textSize = size) } }
            Text("$size", Modifier.padding(start = 14.dp), color = skin.link, fontSize = 16.sp)
        }
        Box(Modifier.padding(12.dp, 0.dp, 12.dp, 8.dp).fillMaxWidth().clip(RoundedCornerShape(12.dp))) { SampleChat(model, size) }
    }
    Card {
        CardRow(R.drawable.ic_palette, Tints.Sky, "Обои", "Обои Telegram или своя картинка") { model.open(Screen.Papers) }
        Choices(R.drawable.ic_moon, "Тема", Theme.entries, options.theme, { listOf("Светлая", "Тёмная", "Как в телефоне")[it.ordinal] }) { theme -> store.update { it.copy(theme = theme) } }
    }
    Card { Toggle("Группировать картинки и видео", "Добавленные вместе соберутся в альбом. Иначе каждое идёт отдельным сообщением, как в каналах.", options.groupPictures) { on -> store.update { it.copy(groupPictures = on) } } }
}

@Composable
private fun PrivacyPage(model: AppModel, options: Options) {
    val engine = model.engine
    val activity = LocalActivity.current as? FragmentActivity
    var finger by remember { mutableStateOf(engine.lock.hasFinger) }
    Caption("Замок")
    Card {
        Choices(R.drawable.ic_clock, "Запирать архив", listOf(0, 1, 5, 15, 60), options.lockAfterMinutes, { if (it == 0) "Сразу" else "Через ${Words.minutes(it)}" }) { minutes -> engine.options.update { it.copy(lockAfterMinutes = minutes) } }
        if (activity != null && Finger.available(activity)) Toggle("Открывать отпечатком или лицом", "Пароль всё равно понадобится, если в телефон добавят новый отпечаток.", finger) { on ->
            if (on) Finger.enable(activity, engine.lock) { problem ->
                finger = engine.lock.hasFinger
                if (problem != null) model.ask(Dialog.Info("Не получилось", problem))
            } else {
                engine.lock.forgetFinger()
                finger = false
            }
        }
        CardRow(R.drawable.ic_lock, Tints.Green, "Сменить пароль архива") { model.ask(Dialog.Password) }
    }
    Hint("Время до замка считается с той минуты, когда вы вышли из приложения или погасили экран.")
    Caption("От посторонних глаз")
    Card {
        Toggle("Прятать на снимках экрана", "И в списке недавних приложений.", options.hideOnShots) { on -> engine.options.update { it.copy(hideOnShots = on) } }
        Toggle("Прятать картинки видео", "Вместо них будет заглушка, и в ленте видео сами не заиграют.", options.hideVideos) { on -> engine.options.update { it.copy(hideVideos = on) } }
    }
}

@Composable
private fun DataPage(model: AppModel, options: Options) {
    val engine = model.engine
    var turn by remember { mutableIntStateOf(0) }
    val used by produceState("", turn, options.cacheLimit) { value = "Сейчас занято " + Words.size(withContext(Dispatchers.IO) { engine.cache.size() }) }
    Card { Choices(R.drawable.ic_video, "Видео в ленте", FeedVideo.entries, options.feedVideo, { listOf("Играют по Wi-Fi", "Играют всегда", "Только картинка")[it.ordinal] }) { video -> engine.options.update { it.copy(feedVideo = video) } } }
    Hint("Сами играют видео не больше 50 МБ, без звука. Те, что уже есть на телефоне, играют и без интернета.")
    Card {
        Toggle("Поворачивать горизонтальные видео", "На стоящем экране они сразу лягут и займут его целиком: останется повернуть само устройство.", options.turnVideos) { on -> engine.options.update { it.copy(turnVideos = on) } }
        Toggle("Скачивать следующее видео заранее", "Пока вы смотрите одно, следующее уже скачивается, и листать можно без ожидания.", options.nextAhead) { on -> engine.options.update { it.copy(nextAhead = on) } }
        if (options.nextAhead) Toggle("И по мобильной сети", "Если выключено, заранее скачивается только по Wi-Fi. Видео, которым вы доверяете, тоже его подождут.", options.nextAheadMobile) { on -> engine.options.update { it.copy(nextAheadMobile = on) } }
    }
    val trusted by engine.trusted.state.collectAsStateWithLifecycle()
    if (trusted.isNotEmpty()) {
        val opened by produceState("", trusted) { value = withContext(Dispatchers.IO) { engine.trusted.onDisk() }.let { (count, size) -> "${Words.videos(count)}, ${Words.size(size)}" } }
        Caption("Открытые видео")
        Card { CardRow(R.drawable.ic_lock_open, Tints.Green, "Удалить открытые видео", opened) { model.eraseOpened() } }
        Hint("Это видео, которым вы доверяете. Они лежат внутри приложения без шифрования, в галерее и файловых менеджерах их не видно.")
    }
    Caption("Копии на этом телефоне")
    Card {
        Choices(R.drawable.ic_storage, "Отвести под них", listOf(200L shl 20, 500L shl 20, 1L shl 30, 2L shl 30, 5L shl 30, 10L shl 30), options.cacheLimit, Words::size) { limit -> engine.options.update { it.copy(cacheLimit = limit) } }
        CardRow(R.drawable.ic_delete, Tints.Red, "Очистить", used) {
            model.ask(Dialog.Question("Очистить копии?", "С этого телефона сотрутся зашифрованные копии. В Telegram всё останется, и материалы скачаются снова, когда понадобятся.", "Очистить") {
                withContext(Dispatchers.IO) { engine.cache.clear() }
                turn++
            })
        }
    }
    Hint("Скачанное остаётся здесь зашифрованным, чтобы не скачивать его снова. Когда места не хватает, первым стирается то, что вы дольше не открывали.")
}

@Composable
private fun FoldersPage(model: AppModel, options: Options) {
    Caption("Вкладки над списком чатов")
    Card {
        for (section in Section.entries) if (section != Section.ALL) Toggle(section.title, "", section !in options.hiddenSections) { on ->
            model.engine.options.update { it.copy(hiddenSections = if (on) it.hiddenSections - section else it.hiddenSections + section) }
        }
    }
    Hint("На каждой вкладке видны только материалы этого вида. Сами материалы никуда не денутся.")
}

@Composable
private fun DevicesPage(model: AppModel) {
    Card { CardRow(R.drawable.ic_qr, Tints.Sky, "Подключить другой телефон", "Он прочитает код с этого экрана, и набирать ничего не придётся") { model.ask(Dialog.Link) } }
    Hint("На втором телефоне откройте МедиаСейф, нажмите «Подключить к компьютеру» и наведите камеру на код.")
    Card { CardRow(R.drawable.ic_key, Tints.Orange, "Файл с ключом для компьютера", "Компьютер откроет архив этим файлом и паролем") { model.ask(Dialog.Recovery) } }
}

@Composable
private fun UpdatesPage(model: AppModel, options: Options) {
    val found by model.app.updates.found.collectAsStateWithLifecycle()
    val release = found
    Card {
        if (release != null) CardRow(R.drawable.ic_save, Tints.Sky, "Обновить до ${release.number}", ink = skin.link) { model.ask(Dialog.Update(release)) }
        CardRow(R.drawable.ic_search, Tints.Green, "Проверить обновления", model.updateState) { model.checkUpdates() }
    }
    Card { Toggle("Проверять самому", "Дважды в день приложение спрашивает у GitHub, не вышла ли новая версия.", options.checkUpdates) { on -> model.engine.options.update { it.copy(checkUpdates = on) } } }
    Hint("О вас и об архиве при этом ничего не передаётся. Новая версия ставится, только когда вы нажмёте «Обновить» и согласитесь ещё раз в окошке Android.")
}

@Composable
private fun Caption(text: String) = Text(text, Modifier.padding(start = 28.dp, end = 28.dp, top = 12.dp, bottom = 2.dp).semantics { heading() }, color = skin.link, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold)

@Composable
private fun Hint(text: String) = Text(text, Modifier.padding(28.dp, 2.dp, 28.dp, 6.dp), color = skin.sub, fontSize = 13.5.sp, lineHeight = 18.sp)

@Composable
private fun ColumnScope.Toggle(text: String, note: String, on: Boolean, change: (Boolean) -> Unit) = Row(
    Modifier.fillMaxWidth().clickable(role = Role.Switch) { change(!on) }.heightIn(min = 54.dp).padding(16.dp, 7.dp), verticalAlignment = Alignment.CenterVertically,
) {
    Column(Modifier.weight(1f).padding(end = 16.dp)) {
        Text(text, color = skin.ink, fontSize = 16.sp, lineHeight = 21.sp)
        if (note.isNotEmpty()) Text(note, color = skin.sub, fontSize = 13.5.sp, lineHeight = 18.sp)
    }
    Switch(on, change)
}

@Composable
private fun <T> ColumnScope.Choices(icon: Int, text: String, choices: List<T>, chosen: T, title: (T) -> String, choose: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        CardRow(icon, Tints.Sky, text, value = title(chosen)) { open = true }
        DropdownMenu(open, { open = false }) {
            for (choice in choices) DropdownMenuItem({ Text(title(choice), color = if (choice == chosen) skin.link else skin.ink) }, {
                open = false
                choose(choice)
            })
        }
    }
}

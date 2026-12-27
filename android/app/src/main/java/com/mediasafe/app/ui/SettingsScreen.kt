package com.mediasafe.app.ui

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mediasafe.app.BuildConfig
import com.mediasafe.app.R
import com.mediasafe.app.storage.FeedVideo
import com.mediasafe.app.storage.Theme
import com.mediasafe.app.telegram.SignIn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun SettingsScreen(model: AppModel) {
    val engine = model.engine
    val options by engine.options.state.collectAsStateWithLifecycle()
    val signIn by engine.account.state.collectAsStateWithLifecycle()
    val activity = LocalActivity.current as? FragmentActivity
    var turn by remember { mutableIntStateOf(0) }
    val used by produceState("", turn, options.cacheLimit) { value = "Сейчас занято " + Words.size(withContext(Dispatchers.IO) { engine.cache.size() }) }
    var finger by remember { mutableStateOf(engine.lock.hasFinger) }

    StatusIcons(false, !skin.dark)
    Column(Modifier.fillMaxSize().background(skin.back)) {
        TopBar {
            IconAction(R.drawable.ic_back, "Назад") { model.back() }
            BarTitle("Настройки", modifier = Modifier.padding(start = 8.dp))
        }
        Column(Modifier.verticalScroll(rememberScrollState()).windowInsetsPadding(WindowInsets.navigationBars)) {
            val name = (signIn as? SignIn.Ready)?.name?.ifBlank { null } ?: "Telegram"
            Row(Modifier.padding(20.dp, 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Avatar(name, circleOf(name), 56.dp)
                Column(Modifier.padding(start = 16.dp)) {
                    Text(name, color = skin.ink, fontSize = 17.sp)
                    Note("Аккаунт Telegram")
                }
            }
            Gap()
            SectionTitle("Замок")
            Choices(R.drawable.ic_clock, "Запирать архив", listOf(0, 1, 5, 15, 60), options.lockAfterMinutes, { if (it == 0) "Сразу" else "Через ${Words.minutes(it)}" }) { minutes -> engine.options.update { it.copy(lockAfterMinutes = minutes) } }
            Note("Время считается с той минуты, когда вы вышли из приложения или погасили экран.", Modifier.padding(horizontal = 20.dp, vertical = 4.dp))
            if (activity != null && Finger.available(activity)) Toggle(R.drawable.ic_finger, "Открывать отпечатком или лицом", "Пароль всё равно понадобится, если в телефон добавят новый отпечаток.", finger) { on ->
                if (on) Finger.enable(activity, engine.lock) { problem ->
                    finger = engine.lock.hasFinger
                    if (problem != null) model.ask(Dialog.Info("Не получилось", problem))
                } else {
                    engine.lock.forgetFinger()
                    finger = false
                }
            }
            Toggle(R.drawable.ic_eye, "Прятать на снимках экрана", "И в списке недавних приложений.", options.hideOnShots) { on -> engine.options.update { it.copy(hideOnShots = on) } }
            Toggle(R.drawable.ic_video, "Прятать картинки видео", "Вместо них будет заглушка, и в ленте видео сами не заиграют. Посторонний не увидит, что в них.", options.hideVideos) { on -> engine.options.update { it.copy(hideVideos = on) } }
            RowAction(R.drawable.ic_lock, "Сменить пароль архива") { model.ask(Dialog.Password) }
            RowAction(R.drawable.ic_key, "Ключ восстановления") { model.ask(Dialog.Recovery) }
            RowAction(R.drawable.ic_shield, "Страховка от удаления") { model.ask(Dialog.Insurance) }
            RowAction(R.drawable.ic_eye, "Что видит Telegram") { model.ask(Dialog.Privacy) }
            Gap()
            SectionTitle("Копии на этом телефоне")
            Note("Скачанное остаётся здесь зашифрованным, чтобы не скачивать его снова. Когда места не хватает, первым стирается то, что вы дольше не открывали.", Modifier.padding(horizontal = 20.dp, vertical = 4.dp))
            Choices(R.drawable.ic_storage, "Отвести под них", listOf(200L shl 20, 500L shl 20, 1L shl 30, 2L shl 30, 5L shl 30, 10L shl 30), options.cacheLimit, Words::size) { limit -> engine.options.update { it.copy(cacheLimit = limit) } }
            RowAction(R.drawable.ic_delete, "Очистить", used) {
                model.ask(Dialog.Question("Очистить копии?", "С этого телефона сотрутся зашифрованные копии. В Telegram всё останется, и материалы скачаются снова, когда понадобятся.", "Очистить") {
                    withContext(Dispatchers.IO) { engine.cache.clear() }
                    turn++
                })
            }
            Gap()
            SectionTitle("Оформление")
            Choices(R.drawable.ic_video, "Видео в ленте", FeedVideo.entries, options.feedVideo, { listOf("Играют по Wi-Fi", "Играют всегда", "Только картинка")[it.ordinal] }) { video -> engine.options.update { it.copy(feedVideo = video) } }
            Note("Сами играют видео не больше 50 МБ, без звука. Те, что уже есть на телефоне, играют и без интернета.", Modifier.padding(horizontal = 20.dp, vertical = 4.dp))
            RowAction(R.drawable.ic_palette, "Фон ленты", "Обои Telegram или своя картинка") { model.open(Screen.Papers) }
            Choices(R.drawable.ic_moon, "Тема", Theme.entries, options.theme, { listOf("Светлая", "Тёмная", "Как в телефоне")[it.ordinal] }) { theme -> engine.options.update { it.copy(theme = theme) } }
            Gap()
            RowAction(R.drawable.ic_exit, "Выйти из Telegram", color = skin.red, tint = skin.red) {
                model.ask(Dialog.Question("Выйти из Telegram?", "Архив и ключ останутся на этом телефоне, но отправлять и скачивать файлы нельзя будет, пока вы не войдёте снова.", "Выйти", danger = true) { engine.account.signOut() })
            }
            RowAction(R.drawable.ic_file, "Библиотеки и лицензии") {
                val text = activity?.assets?.open("licenses/README.txt")?.use { String(it.readBytes()) }.orEmpty()
                model.ask(Dialog.Info("Библиотеки и лицензии", text.lines().drop(2).joinToString("\n") { it.replace(Regex(" {2,}"), ": ") }.trim()))
            }
            Note("МедиаСейф ${BuildConfig.VERSION_NAME}. Приложение неофициальное и с компанией Telegram не связано. Работает через официальную библиотеку TDLib.", Modifier.padding(20.dp, 14.dp))
        }
    }
}

@Composable
private fun Gap() = Spacer(Modifier.padding(vertical = 6.dp).fillMaxWidth().height(8.dp).background(skin.over))

@Composable
private fun Toggle(icon: Int, text: String, note: String, on: Boolean, change: (Boolean) -> Unit) = Row(
    Modifier.fillMaxWidth().clickable(role = Role.Switch) { change(!on) }.heightIn(min = 54.dp).padding(20.dp, 6.dp), verticalAlignment = Alignment.CenterVertically,
) {
    Icon(painterResource(icon), null, Modifier.size(24.dp), skin.sub)
    Column(Modifier.weight(1f).padding(horizontal = 24.dp)) {
        Text(text, color = skin.ink, fontSize = 16.sp)
        Note(note)
    }
    Switch(on, change)
}

@Composable
private fun <T> Choices(icon: Int, text: String, choices: List<T>, chosen: T, title: (T) -> String, choose: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        RowAction(icon, text, badge = title(chosen)) { open = true }
        DropdownMenu(open, { open = false }) {
            for (choice in choices) DropdownMenuItem({ Text(title(choice), color = if (choice == chosen) skin.link else skin.ink) }, {
                open = false
                choose(choice)
            })
        }
    }
}

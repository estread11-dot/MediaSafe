package com.mediasafe.app.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mediasafe.app.BuildConfig
import com.mediasafe.app.R
import com.mediasafe.app.telegram.ChatInfo
import com.mediasafe.app.telegram.SignIn
import com.mediasafe.app.vault.Archive
import com.mediasafe.app.vault.CategoryCard
import com.mediasafe.app.vault.DocName
import com.mediasafe.app.vault.Held
import com.mediasafe.app.work.UploadView
import kotlinx.coroutines.launch

/** Список групп, как список чатов в Telegram. Под каждой группой раскрываются её категории. */
@Composable
fun HomeScreen(model: AppModel, archives: List<Archive>) {
    val engine = model.engine
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val options by engine.options.state.collectAsStateWithLifecycle()
    val signIn by engine.account.state.collectAsStateWithLifecycle()
    val online by engine.account.online.collectAsStateWithLifecycle()
    val places by engine.places.collectAsStateWithLifecycle()
    val outbox by engine.outbox.state.collectAsStateWithLifecycle()
    val reserves by engine.reserve.views.collectAsStateWithLifecycle()
    fun closing(work: () -> Unit): () -> Unit = {
        scope.launch { drawer.close() }
        work()
    }

    androidx.activity.compose.BackHandler(drawer.isOpen) { scope.launch { drawer.close() } }
    ModalNavigationDrawer(
        drawerState = drawer,
        drawerContent = {
            ModalDrawerSheet(Modifier.width(300.dp), drawerContainerColor = skin.back, windowInsets = WindowInsets(0)) {
                Column(Modifier.verticalScroll(rememberScrollState()).windowInsetsPadding(WindowInsets.navigationBars)) {
                    val name = (signIn as? SignIn.Ready)?.name?.ifBlank { null } ?: "Telegram"
                    Column(Modifier.fillMaxWidth().background(skin.bar).windowInsetsPadding(WindowInsets.statusBars).padding(20.dp, 18.dp)) {
                        Avatar(name, circleOf(name), 60.dp)
                        Spacer(Modifier.height(14.dp))
                        Text(name, color = skin.onBar, fontSize = 16.sp, fontWeight = FontWeight.Medium)
                        Text("Аккаунт Telegram", color = skin.onBar.copy(alpha = 0.8f), fontSize = 13.5.sp)
                    }
                    Spacer(Modifier.height(8.dp))
                    RowAction(R.drawable.ic_group, "Добавить группу", onClick = closing { model.ask(Dialog.Picker) })
                    RowAction(R.drawable.ic_shield, "Страховка от удаления", onClick = closing { model.ask(Dialog.Insurance) })
                    RowAction(R.drawable.ic_key, "Ключ восстановления", onClick = closing { model.ask(Dialog.Recovery) })
                    RowAction(R.drawable.ic_eye, "Что видит Telegram", onClick = closing { model.ask(Dialog.Privacy) })
                    RowAction(R.drawable.ic_settings, "Настройки", onClick = closing { model.open(Screen.Settings) })
                    RowAction(R.drawable.ic_lock, "Запереть архив", onClick = closing(model::lock))
                    val dark = skin.dark
                    Row(Modifier.fillMaxWidth().clickable(role = Role.Switch) { model.setDark(!dark) }.padding(20.dp, 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(painterResource(R.drawable.ic_moon), null, Modifier.size(24.dp), skin.sub)
                        Text("Ночной режим", Modifier.weight(1f).padding(start = 24.dp), color = skin.ink, fontSize = 16.sp)
                        Switch(dark, { model.setDark(it) })
                    }
                    Note("МедиаСейф ${BuildConfig.VERSION_NAME}", Modifier.padding(20.dp, 16.dp))
                }
            }
        },
    ) {
        StatusIcons(false, !skin.dark)
        Column(Modifier.fillMaxSize().background(skin.back)) {
            TopBar {
                if (model.search == null) {
                    IconAction(R.drawable.ic_menu, "Меню") { scope.launch { drawer.open() } }
                    // Там же, где это показывает Telegram.
                    BarTitle(if (signIn is SignIn.Loading || !online) "Соединение…" else "МедиаСейф", modifier = Modifier.weight(1f).padding(start = 8.dp))
                    IconAction(R.drawable.ic_lock, "Запереть архив", onClick = model::lock)
                    IconAction(R.drawable.ic_search, "Поиск") { model.search = "" }
                } else SearchLine(model)
            }
            StatusStrip(model)
            MusicStrip(model)
            if (!model.search.isNullOrBlank()) {
                ShelfItems(model, archives, null, null)
                return@Column
            }
            Box(Modifier.weight(1f)) {
                LazyColumn(Modifier.fillMaxSize()) {
                    if (!options.keySaved) item {
                        Row(Modifier.fillMaxWidth().background(skin.warnSoft).padding(start = 18.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Note("Ключ восстановления ещё не сохранён", Modifier.weight(1f), color = skin.warnText)
                            TextAction("Сохранить") { model.ask(Dialog.Recovery) }
                        }
                    }
                    val risky = archives.any { it.isComplete && (it.reserveId == 0L || reserves[it.chatId]?.isLost == true) && !(places.containsKey(it.chatId) && places[it.chatId] == null) }
                    if (options.keySaved && !options.noInsurance && risky) item {
                        Row(Modifier.fillMaxWidth().background(skin.warnSoft).padding(start = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                            Note("Архив можно случайно удалить в самом Telegram", Modifier.weight(1f), color = skin.warnText)
                            TextAction("Застраховать") { model.ask(Dialog.Insurance) }
                            IconAction(R.drawable.ic_close, "Не предлагать", skin.warnText) { engine.options.update { it.copy(noInsurance = true) } }
                        }
                    }
                    for (archive in archives) {
                        val open = model.collapsed[archive.chatId] != true
                        item(archive.chatId) {
                            GroupRow(model, archive, places.containsKey(archive.chatId), places[archive.chatId], outbox.count { it.chatId == archive.chatId }, open)
                        }
                        if (!open) continue
                        val counts = archive.items.values.groupingBy { archive.categoryOf(it.card) }.eachCount()
                        items(archive.liveCategories, key = { "${archive.chatId}/${it.id}" }) { category -> CategoryRow(model, archive.chatId, archive.categories[category.id], counts[category.id] ?: 0) }
                        if (archive.liveCategories.isNotEmpty() && "" in counts) item("${archive.chatId}/") { CategoryRow(model, archive.chatId, null, counts.getValue("")) }
                        item("${archive.chatId}/+") {
                            Row(Modifier.fillMaxWidth().clickable(role = Role.Button) { model.askForCategory(archive.chatId) }.heightIn(min = 46.dp).padding(start = 34.dp, end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(painterResource(R.drawable.ic_add), null, Modifier.size(22.dp), skin.link)
                                Text("Новая категория", Modifier.padding(start = 26.dp), color = skin.link, fontSize = 15.5.sp)
                            }
                        }
                    }
                    item { Spacer(Modifier.height(96.dp).windowInsetsPadding(WindowInsets.navigationBars)) }
                }
                CameraButton(Modifier.align(Alignment.BottomEnd)) { model.open(Screen.Camera) }
            }
        }
    }
}

@Composable
fun CameraButton(modifier: Modifier, onClick: () -> Unit) = Box(
    modifier.windowInsetsPadding(WindowInsets.navigationBars).padding(18.dp).shadow(6.dp, CircleShape).size(60.dp).background(skin.accent, CircleShape).clip(CircleShape).clickable(role = Role.Button, onClick = onClick),
    Alignment.Center,
) { Icon(painterResource(R.drawable.ic_camera), "Камера", Modifier.size(28.dp), Color.White) }

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun GroupRow(model: AppModel, archive: Archive, known: Boolean, info: ChatInfo?, waiting: Int, open: Boolean) {
    var menu by remember { mutableStateOf(false) }
    val trouble = when {
        known && info == null -> "группа недоступна"
        info != null && info.autoDelete > 0 -> "включено автоудаление!"
        info?.isOpen == true -> "группа стала открытой!"
        info?.canSend == false -> "отправлять нельзя"
        else -> null
    }
    Box {
        Row(
            Modifier.fillMaxWidth().combinedClickable(onLongClick = { menu = true }) { model.open(Screen.Shelf(archive.chatId, null)) }.heightIn(min = 72.dp).padding(start = 12.dp, end = 4.dp),
            Arrangement.spacedBy(12.dp),
            Alignment.CenterVertically,
        ) {
            GroupFace(model, archive, 54.dp)
            Column(Modifier.weight(1f)) {
                Text(archive.title, color = skin.ink, fontSize = 17.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    trouble ?: if (archive.items.isNotEmpty()) Words.items(archive.items.size) else if (archive.isComplete) "пусто" else "читаю каталог…",
                    color = if (trouble != null) skin.red else skin.sub, fontSize = 15.sp, maxLines = 1,
                )
            }
            if (waiting > 0) Box(Modifier.background(skin.accent, CircleShape).padding(8.dp, 2.dp)) { Text("$waiting", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium) }
            IconAction(if (open) R.drawable.ic_up else R.drawable.ic_down, if (open) "Скрыть категории" else "Показать категории", skin.sub) { model.collapsed[archive.chatId] = open }
        }
        DropdownMenu(menu, { menu = false }) {
            DropdownMenuItem({ Text("Новая категория") }, { menu = false; model.askForCategory(archive.chatId) })
            DropdownMenuItem({ Text("Убрать из приложения") }, { menu = false; model.askToRemoveGroup(archive.chatId, archive.title) })
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CategoryRow(model: AppModel, chatId: Long, held: Held<CategoryCard>?, count: Int) {
    val id = held?.card?.id.orEmpty()
    val name = held?.card?.name ?: "Без категории"
    var menu by remember { mutableStateOf(false) }
    Box {
        Row(
            Modifier.fillMaxWidth().combinedClickable(onLongClick = { menu = id.isNotEmpty() }) { model.open(Screen.Shelf(chatId, id)) }.heightIn(min = 50.dp).padding(start = 28.dp, end = 18.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CategoryFace(model, chatId, held, 34.dp)
            Text(name, Modifier.weight(1f).padding(start = 20.dp), color = skin.ink, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (count > 0) Text("$count", color = skin.sub, fontSize = 14.sp)
        }
        DropdownMenu(menu, { menu = false }) {
            DropdownMenuItem({ Text("Название и значок") }, { menu = false; model.askToChange(chatId, id) })
            DropdownMenuItem({ Text("Убрать категорию") }, { menu = false; model.askToRemoveCategory(chatId, id, name) })
        }
    }
}

/** Что приложение делает сейчас: на месте музыкального проигрывателя Telegram. */
@Composable
fun StatusStrip(model: AppModel) {
    val engine = model.engine
    val import by engine.importer.view.collectAsStateWithLifecycle()
    val view by engine.uploader.view.collectAsStateWithLifecycle()
    val outbox by engine.outbox.state.collectAsStateWithLifecycle()
    val refused by engine.uploader.refused.collectAsStateWithLifecycle()
    val sync by engine.synchronizer.view.collectAsStateWithLifecycle()
    val drafts by engine.drafts.state.collectAsStateWithLifecycle()
    val recordings by model.app.recordings.left.collectAsStateWithLifecycle()
    val encrypting by model.app.encrypting.collectAsStateWithLifecycle()
    val places by engine.places.collectAsStateWithLifecycle()
    val archives by engine.catalog.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    fun nameOf(id: String): String {
        val shipment = outbox.firstOrNull { it.id == id } ?: return ""
        val content = shipment.files.mapNotNull { DocName.parse(it.name) }.firstOrNull { !it.isCard }?.id ?: return ""
        return archives?.firstOrNull { it.chatId == shipment.chatId }?.items?.get(content)?.card?.name?.let { "«$it», " }.orEmpty()
    }
    val current = outbox.firstOrNull { it.id == view.current }
    val doing = import
    val fading = archives.orEmpty().firstOrNull { (places[it.chatId]?.autoDelete ?: 0) > 0 }
    // Группу удалили в самом Telegram, но у неё есть запасная.
    val gone = archives.orEmpty().firstOrNull { it.reserveId != 0L && places.containsKey(it.chatId) && places[it.chatId] == null }
    // Записанное видео не переехало в архив: не хватило места.
    val stuck = recordings > 0 && encrypting == 0
    val (title, text, share) = when {
        gone != null -> Triple("Группу «${gone.title}» удалили!", engine.notCopied(gone.chatId).let { if (it.isEmpty()) "Материалы целы: они лежат в запасной группе" else "Почти всё цело в запасной группе, не хватает: ${it.size}" }, 0f)
        fading != null -> Triple("Архив сотрётся сам!", "Выключите в Telegram автоудаление в группе «${fading.title}»: сообщения исчезнут ${Words.after(places[fading.chatId]?.autoDelete ?: 0)}.", 0f)
        doing?.waiting == true -> Triple("Жду места в памяти телефона", "Освободится, когда уйдёт зашифрованное. Осталось: ${Words.files(doing.total - doing.number + 1)}", 0f)
        stuck -> Triple("Не поместилось в архив: $recordings видео", "Оно не пропало. Освободите место в телефоне", 0f)
        doing != null -> Triple(if (doing.total == 1) "Шифрую" else "Шифрую ${doing.number} из ${doing.total}", "«${doing.name}»", (doing.number - 1 + doing.fraction) / doing.total)
        view.phase == UploadView.Phase.WORKING && current != null ->
            Triple(if (outbox.size == 1) "Отправляю" else "Отправляю, осталось ${Words.files(outbox.size)}", "${nameOf(view.current)}${Words.size(view.done)} из ${Words.size(current.size)}", view.done.toFloat() / maxOf(1, current.size))
        refused.isNotEmpty() && view.phase == UploadView.Phase.IDLE -> Triple("Telegram не принял: ${Words.files(refused.size)}", Messages.of(refused.values.first()), 0f)
        outbox.isNotEmpty() -> Triple(
            "Ждёт отправки: ${Words.files(outbox.size)}",
            when (view.phase) {
                UploadView.Phase.OFFLINE -> "Уйдёт, когда появится связь"
                UploadView.Phase.BUSY -> "Telegram просит подождать"
                UploadView.Phase.BROKEN -> "Не получается записать в память телефона"
                UploadView.Phase.SIGNED_OUT -> "Нужно войти в Telegram"
                else -> ""
            }, 0f,
        )
        sync.busy && sync.left > 3 -> Triple("Читаю каталог", "осталось ${sync.left}", 0f)
        // Снял и вышел из камеры, не нажав «Отправить»: без напоминания человек думает, что всё ушло.
        drafts.isNotEmpty() -> Triple("Снято, но не отправлено: ${drafts.size}", "Лежит в камере", 0f)
        else -> return
    }
    val alarm = gone != null || fading != null || stuck || refused.isNotEmpty() && import == null
    Column(Modifier.fillMaxWidth().background(skin.over)) {
        Row(Modifier.padding(start = 18.dp, end = 4.dp).heightIn(min = 46.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(vertical = 5.dp)) {
                Text(title, color = if (alarm) skin.red else skin.ink, fontSize = 14.5.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (text.isNotEmpty()) Text(text, color = skin.sub, fontSize = 13.sp, maxLines = if (fading != null) 4 else 1, overflow = TextOverflow.Ellipsis)
            }
            when {
                gone != null -> TextAction("Восстановить") { model.askToRescue(gone.chatId, gone.title) }
                fading != null -> Unit
                stuck && doing?.waiting != true -> TextAction("Ещё раз") { scope.launch { model.app.settleRecordings() } }
                doing != null -> TextAction("Отменить") { engine.importer.cancel() }
                refused.isNotEmpty() -> TextAction("Ещё раз") { engine.uploader.retry() }
                outbox.isEmpty() && drafts.isNotEmpty() -> TextAction("Открыть") { model.open(Screen.Camera) }
            }
        }
        if (share > 0) LinearProgressIndicator({ share }, Modifier.fillMaxWidth().height(2.dp), color = skin.accent, trackColor = skin.line, gapSize = 0.dp, drawStopIndicator = {})
    }
}

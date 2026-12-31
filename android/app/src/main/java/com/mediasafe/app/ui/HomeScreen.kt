package com.mediasafe.app.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mediasafe.app.R
import com.mediasafe.app.storage.Section
import com.mediasafe.app.telegram.ChatInfo
import com.mediasafe.app.telegram.SignIn
import com.mediasafe.app.vault.Archive
import com.mediasafe.app.vault.DocName
import com.mediasafe.app.work.UploadView
import com.mediasafe.app.work.WaitsWifiException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Список чатов, как в Telegram: группы, а под каждой её категории. Вкладки наверху оставляют материалы одного вида. */
@Composable
fun HomeScreen(model: AppModel, archives: List<Archive>) {
    val engine = model.engine
    val options by engine.options.state.collectAsStateWithLifecycle()
    val places by engine.places.collectAsStateWithLifecycle()
    val reserves by engine.reserve.views.collectAsStateWithLifecycle()
    val waiting = rememberWaiting(model)
    val found by model.app.updates.found.collectAsStateWithLifecycle()
    val release = found
    val section = if (model.section in options.hiddenSections) Section.ALL else model.section
    val rows by produceState<List<PlaceRow>?>(null, archives, section, waiting) { value = withContext(Dispatchers.Default) { Places.lay(archives, section, waiting) } }
    val totals by produceState(emptyMap<Section, Int>(), archives) { value = withContext(Dispatchers.Default) { Places.totals(archives) } }

    StatusIcons(!skin.dark, !skin.dark)
    Box(Modifier.fillMaxSize().background(skin.back)) {
        Column(Modifier.fillMaxSize()) {
            Column(Modifier.windowInsetsPadding(WindowInsets.statusBars).padding(top = 2.dp)) {
                if (model.search == null) HomeBar(model, archives)
                SearchPill(model, Modifier.padding(horizontal = 12.dp))
                if (model.search == null) SectionTabs(model, section, options.hiddenSections, totals)
            }
            StatusStrip(model, Modifier.padding(horizontal = 12.dp, vertical = 5.dp))
            MusicStrip(model, Modifier.padding(horizontal = 12.dp, vertical = 5.dp))
            if (!model.search.isNullOrBlank()) return@Column FeedList(model, archives, null, null, Section.ALL, PaddingValues(bottom = lowEdge()), Modifier.weight(1f))
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), model.chatsPlace, PaddingValues(bottom = 110.dp)) {
                if (release != null) item { Tip("Вышла версия ${release.number}", "Нажмите, чтобы посмотреть, что нового, и обновить") { model.ask(Dialog.Update(release)) } }
                if (!options.keySaved) item { Tip("Сохраните ключ восстановления", "Без него и без пароля архив не открыть") { model.ask(Dialog.Recovery) } }
                val risky = archives.any { it.isComplete && (it.reserveId == 0L || reserves[it.chatId]?.isLost == true) && !(places.containsKey(it.chatId) && places[it.chatId] == null) }
                if (options.keySaved && !options.noInsurance && risky) item {
                    Tip("Застрахуйте архив от удаления", "Случайно удалённое в самом Telegram вернётся само", { engine.options.update { it.copy(noInsurance = true) } }) { model.ask(Dialog.Insurance) }
                }
                items(rows.orEmpty(), key = { it.key }) { row -> archives.firstOrNull { it.chatId == row.chatId }?.let { PlaceLine(model, it, row, section, troubleOf(places.containsKey(row.chatId), places[row.chatId])) } }
            }
        }
        if (model.search == null) BottomBar(model, Screen.Home, Modifier.align(Alignment.BottomCenter))
    }
}

/** Номера материалов, которые ещё не отправлены. */
@Composable
fun rememberWaiting(model: AppModel): Set<String> {
    val outbox by model.engine.outbox.state.collectAsStateWithLifecycle()
    return remember(outbox) { outbox.mapTo(HashSet()) { it.about } }
}

@Composable
private fun HomeBar(model: AppModel, archives: List<Archive>) {
    val signIn by model.engine.account.state.collectAsStateWithLifecycle()
    val online by model.engine.account.online.collectAsStateWithLifecycle()
    // Там же, где это показывает Telegram.
    val connecting = signIn is SignIn.Loading || !online
    var menu by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().heightIn(min = 54.dp).padding(start = 18.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Logo(30.dp)
        Text(if (connecting) "Соединение…" else "МедиаСейф", Modifier.weight(1f).padding(start = 11.dp).semantics { heading() }, color = if (connecting) skin.sub else skin.link, fontSize = 21.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        IconAction(R.drawable.ic_lock, "Запереть архив", onClick = model::lock)
        Box {
            IconAction(R.drawable.ic_more, "Меню") { menu = true }
            DropdownMenu(menu, { menu = false }) {
                @Composable
                fun line(icon: Int, text: String, work: () -> Unit) = DropdownMenuItem({ Text(text) }, { menu = false; work() }, leadingIcon = { Icon(painterResource(icon), null, Modifier.size(22.dp), skin.sub) })
                line(R.drawable.ic_group, "Добавить группу") { model.ask(Dialog.Picker) }
                for (archive in archives) line(R.drawable.ic_add, if (archives.size == 1) "Новая категория" else "Категория в «${archive.title}»") { model.askForCategory(archive.chatId) }
                line(R.drawable.ic_shield, "Страховка от удаления") { model.ask(Dialog.Insurance) }
                line(R.drawable.ic_devices, "Подключить другой телефон") { model.ask(Dialog.Link) }
                val dark = skin.dark
                line(R.drawable.ic_moon, if (dark) "Дневной режим" else "Ночной режим") { model.setDark(!dark) }
            }
        }
    }
}

/** Поле поиска: на главном экране видно всегда, а в чате появляется вместо названия. */
@Composable
fun SearchPill(model: AppModel, modifier: Modifier = Modifier) {
    val search = model.search
    Row(
        modifier.fillMaxWidth().heightIn(min = 44.dp).clip(CircleShape).background(skin.over).then(if (search == null) Modifier.clickable(role = Role.Button) { model.search = "" } else Modifier),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (search == null) {
            Icon(painterResource(R.drawable.ic_search), null, Modifier.padding(start = 15.dp).size(21.dp), skin.sub)
            Text("Поиск", Modifier.padding(start = 13.dp), color = skin.sub, fontSize = 16.sp)
        } else {
            val focus = remember { FocusRequester() }
            LaunchedEffect(Unit) { focus.requestFocus() }
            IconAction(R.drawable.ic_back, "Закрыть поиск", skin.sub) { model.search = null }
            Box(Modifier.weight(1f)) {
                if (search.isEmpty()) Text("Название, дата, комментарий", color = skin.sub, fontSize = 16.sp, maxLines = 1)
                BasicTextField(
                    search, { model.search = it }, Modifier.fillMaxWidth().focusRequester(focus).semantics { contentDescription = "Поиск" },
                    textStyle = TextStyle(color = skin.ink, fontSize = 16.sp), singleLine = true, cursorBrush = SolidColor(skin.accent),
                )
            }
            if (search.isNotEmpty()) IconAction(R.drawable.ic_close, "Очистить", skin.sub) { model.search = "" }
        }
    }
}

/** Вкладки в плавающей плашке, как папки с чатами в Telegram. */
@Composable
private fun SectionTabs(model: AppModel, chosen: Section, hidden: Set<Section>, totals: Map<Section, Int>) {
    if (hidden.size >= Section.entries.size - 1) return
    Row(Modifier.padding(horizontal = 12.dp, vertical = 9.dp).floating().horizontalScroll(rememberScrollState()).padding(4.dp)) {
        for (tab in Section.entries) if (tab !in hidden) PillTab(tab.title, chosen == tab, count = totals[tab] ?: 0) { model.section = tab }
    }
}

@Composable
fun PillTab(text: String, chosen: Boolean, label: String = text, count: Int = 0, face: (@Composable () -> Unit)? = null, onClick: () -> Unit) {
    // Выбранная вкладка видна целиком, даже если плашка длиннее экрана.
    val view = remember { BringIntoViewRequester() }
    LaunchedEffect(chosen) { if (chosen) view.bringIntoView() }
    Row(
        Modifier.bringIntoViewRequester(view).clip(CircleShape).background(if (chosen) skin.accent.copy(alpha = 0.16f) else Color.Transparent).clickable(role = Role.Tab, onClick = onClick).semantics {
            selected = chosen
            contentDescription = label
        }.heightIn(min = 36.dp).padding(horizontal = 13.dp),
        Arrangement.spacedBy(6.dp), Alignment.CenterVertically,
    ) {
        face?.invoke()
        Text(text, color = if (chosen) skin.link else skin.sub, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
        if (count > 0) Badge(count, if (chosen) skin.accent else skin.lift.copy(alpha = 0.55f))
    }
}

/** Число в кружке. */
@Composable
fun Badge(number: Int, fill: Color) = Box(Modifier.background(fill, CircleShape).heightIn(min = 20.dp).widthIn(min = 20.dp).padding(horizontal = 6.dp), Alignment.Center) {
    Text(Words.badge(number), color = Color.White, fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
}

/** Напоминание над чатами. */
@Composable
private fun Tip(title: String, text: String, hide: (() -> Unit)? = null, onClick: () -> Unit) = Row(
    Modifier.padding(12.dp, 4.dp).fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(skin.warnSoft).clickable(role = Role.Button, onClick = onClick).padding(start = 16.dp, top = 9.dp, bottom = 9.dp, end = if (hide == null) 16.dp else 2.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    Column(Modifier.weight(1f)) {
        Text(title, color = skin.warnText, fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold)
        Text(text, color = skin.warnText, fontSize = 13.5.sp, lineHeight = 18.sp)
    }
    if (hide != null) IconAction(R.drawable.ic_close, "Не предлагать", skin.warnText, onClick = hide)
}

private fun troubleOf(known: Boolean, info: ChatInfo?) = when {
    known && info == null -> "Группа недоступна"
    info != null && info.autoDelete > 0 -> "Включено автоудаление!"
    info?.isOpen == true -> "Группа стала открытой!"
    info?.canSend == false -> "Отправлять нельзя"
    else -> ""
}

/** Группа или категория: логотип, название, последнее сообщение, время и сколько всего. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PlaceLine(model: AppModel, archive: Archive, row: PlaceRow, section: Section, trouble: String) {
    var menu by remember { mutableStateOf(false) }
    val held = row.category?.let(archive.categories::get)
    val last = row.last
    Box {
        Row(
            Modifier.fillMaxWidth().combinedClickable(onLongClick = { menu = row.category != "" }) { model.open(Screen.Shelf(row.chatId, row.category, section)) }.heightIn(min = 74.dp).padding(start = 14.dp, end = 16.dp),
            Arrangement.spacedBy(13.dp), Alignment.CenterVertically,
        ) {
            if (row.isGroup) GroupFace(model, archive, 54.dp) else CategoryFace(model, row.chatId, held, 54.dp)
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (row.isGroup) Icon(painterResource(R.drawable.ic_lock), "Закрытая группа", Modifier.padding(end = 4.dp).size(14.dp), skin.green)
                    Text(row.title, Modifier.weight(1f), color = skin.ink, fontSize = 16.5.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (last != null) Text(Words.recent(last.added), Modifier.padding(start = 8.dp), color = skin.sub, fontSize = 13.sp)
                }
                Row(Modifier.padding(top = 2.dp).heightIn(min = 22.dp), verticalAlignment = Alignment.CenterVertically) {
                    val hurt = row.isGroup && trouble.isNotEmpty()
                    if (!hurt && last?.isVisual == true) MiniPicture(model, last)
                    val text = if (hurt) trouble else last?.preview ?: if (archive.isComplete) "Пусто" else "Читаю каталог…"
                    Text(
                        buildAnnotatedString {
                            if (row.isGroup && !hurt && !last?.category.isNullOrEmpty()) withStyle(SpanStyle(color = skin.ink)) { append(last!!.category + ": ") }
                            append(text)
                        },
                        Modifier.weight(1f), color = if (hurt) skin.red else skin.sub, fontSize = 15.sp, lineHeight = 20.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    // Голубым видно, сколько ещё не отправлено, а серым, сколько всего.
                    if (row.waiting > 0) Badge(row.waiting, skin.accent) else if (row.count > 0) Badge(row.count, skin.lift.copy(alpha = 0.55f))
                }
            }
        }
        DropdownMenu(menu, { menu = false }) {
            DropdownMenuItem({ Text("Сведения") }, { menu = false; model.open(Screen.Info(row.chatId, row.category)) })
            val opened by model.engine.trusted.state.collectAsStateWithLifecycle()
            val trust = remember(archive, row.category, opened) { TrustCount.of(archive, row.category, opened) }
            if (trust.fresh > 0) DropdownMenuItem({ Text("Доверять всем видео") }, { menu = false; model.trustAll(row.chatId, row.category) })
            if (trust.opened > 0) DropdownMenuItem({ Text("Удалить открытые видео (${trust.opened})") }, { menu = false; model.eraseOpened(row.chatId, row.category) })
            if (row.category == null) {
                DropdownMenuItem({ Text("Новая категория") }, { menu = false; model.askForCategory(row.chatId) })
                DropdownMenuItem({ Text("Убрать из приложения") }, { menu = false; model.askToRemoveGroup(row.chatId, row.title) })
            } else {
                DropdownMenuItem({ Text("Название и значок") }, { menu = false; model.askToChange(row.chatId, row.category) })
                DropdownMenuItem({ Text("Убрать категорию") }, { menu = false; model.askToRemoveCategory(row.chatId, row.category, row.title) })
            }
        }
    }
}

/** Крошечная картинка перед последним сообщением. */
@Composable
private fun MiniPicture(model: AppModel, tile: Tile) {
    val picture = rememberThumb(model, tile)
    Box(Modifier.padding(end = 6.dp).size(20.dp).clip(RoundedCornerShape(5.dp)).background(skin.tile), Alignment.Center) {
        if (picture != null) Image(picture, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        if (isVeiled(model, tile)) Veil()
    }
}

/** Полоса внизу, как в Telegram: чаты, камера и настройки. */
@Composable
fun BottomBar(model: AppModel, current: Screen, modifier: Modifier = Modifier) = Box(modifier.fillMaxWidth(), Alignment.BottomCenter) {
    val waiting = rememberWaiting(model).size
    val ground = if (current == Screen.Home) skin.back else skin.ground
    // Список под полосой плавно гаснет.
    Box(Modifier.fillMaxWidth().height(118.dp).background(Brush.verticalGradient(listOf(ground.copy(alpha = 0f), ground))))
    Row(Modifier.windowInsetsPadding(WindowInsets.navigationBars).padding(bottom = 10.dp).floating(RoundedCornerShape(32.dp)).padding(5.dp)) {
        BottomTab(R.drawable.ic_chats, "Чаты", current == Screen.Home, waiting, model::home)
        BottomTab(R.drawable.ic_camera, "Камера", false) { model.open(Screen.Camera) }
        BottomTab(R.drawable.ic_settings, "Настройки", current == Screen.Settings) { model.open(Screen.Settings) }
    }
}

@Composable
private fun BottomTab(icon: Int, text: String, chosen: Boolean, badge: Int = 0, onClick: () -> Unit) = Box(
    Modifier.clip(RoundedCornerShape(27.dp)).background(if (chosen) skin.accent.copy(alpha = 0.16f) else Color.Transparent).clickable(role = Role.Tab, onClick = onClick).semantics { selected = chosen }.width(98.dp).heightIn(min = 52.dp),
    Alignment.Center,
) {
    val ink = if (chosen) skin.link else skin.onBar
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(painterResource(icon), null, Modifier.size(25.dp), ink)
        Text(text, color = ink, fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium, maxLines = 1)
    }
    if (badge > 0) Box(Modifier.align(Alignment.TopCenter).padding(start = 34.dp, top = 1.dp)) { Badge(badge, skin.accent) }
}

/** Что приложение делает сейчас: на месте музыкального проигрывателя Telegram. */
@Composable
fun StatusStrip(model: AppModel, modifier: Modifier = Modifier) {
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
    val trust by engine.trusted.view.collectAsStateWithLifecycle()

    fun nameOf(id: String): String {
        val shipment = outbox.firstOrNull { it.id == id } ?: return ""
        val content = shipment.files.mapNotNull { DocName.parse(it.name) }.firstOrNull { !it.isCard }?.id ?: return ""
        return archives?.firstOrNull { it.chatId == shipment.chatId }?.items?.get(content)?.card?.let { if (it.isNote) "сообщение, " else "«${it.name}», " }.orEmpty()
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
        trust.trouble is WaitsWifiException -> Triple("Открытые видео ждут Wi-Fi", "Осталось ${trust.left}", 0f)
        trust.trouble != null -> Triple("Видео пока не открыть", Messages.of(trust.trouble!!), 0f)
        trust.left > 0 -> Triple(
            if (trust.left == 1) "Сохраняю открытое видео" else "Сохраняю открытые видео",
            listOfNotNull(engine.trusted.state.value[trust.id]?.let { Words.size(it.size) }, "осталось ${trust.left}".takeIf { trust.left > 1 }).joinToString(", "), trust.fraction,
        )
        sync.busy && sync.left > 3 -> Triple("Читаю каталог", "осталось ${sync.left}", 0f)
        // Снял и вышел из камеры, не нажав «Отправить»: без напоминания человек думает, что всё ушло.
        drafts.isNotEmpty() -> Triple("Снято, но не отправлено: ${drafts.size}", "Лежит в камере", 0f)
        else -> return
    }
    val alarm = gone != null || fading != null || stuck || refused.isNotEmpty() && import == null
    Column(modifier.fillMaxWidth().floating(RoundedCornerShape(16.dp))) {
        Row(Modifier.padding(start = 16.dp, end = 4.dp).heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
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
                outbox.isEmpty() && trust.trouble is WaitsWifiException -> TextAction("Скачать сейчас") { engine.trusted.goMobile() }
                outbox.isEmpty() && trust.trouble != null -> TextAction("Ещё раз") { engine.trusted.retry() }
                outbox.isEmpty() && trust.left > 0 -> TextAction("Отменить") { scope.launch { engine.trusted.forget { !it.ready } } }
                outbox.isEmpty() && drafts.isNotEmpty() -> TextAction("Открыть") { model.open(Screen.Camera) }
            }
        }
        if (share > 0) LinearProgressIndicator({ share }, Modifier.fillMaxWidth().height(2.dp), color = skin.accent, trackColor = skin.line, gapSize = 0.dp, drawStopIndicator = {})
    }
}

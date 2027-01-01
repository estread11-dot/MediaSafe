package com.mediasafe.app.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mediasafe.app.R
import com.mediasafe.app.media.PhotoUnreadableException
import com.mediasafe.app.media.Photos
import com.mediasafe.app.papers.Paper
import com.mediasafe.app.papers.PaperKind
import com.mediasafe.app.papers.PaperPainter
import com.mediasafe.app.papers.PaperView
import com.mediasafe.app.papers.Painted
import com.mediasafe.app.storage.Options
import com.mediasafe.app.telegram.SignIn
import com.mediasafe.app.telegram.TdError
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import kotlin.math.abs

/** Фон, который стоит сейчас: выбранный, а если ничего не выбирали, классический узор Telegram. */
@Composable
private fun currentPaper(model: AppModel): PaperView {
    val options by model.engine.options.state.collectAsStateWithLifecycle()
    val version by model.engine.papers.version.collectAsStateWithLifecycle()
    val dark = skin.dark
    return remember(options.lightPaper, options.darkPaper, version, dark) { model.engine.papers.current(dark) }
}

/**
 * Фон ленты. Картинка нарисована сразу на весь экран и держится за его низ, поэтому при прокрутке и смене
 * полосок сверху он стоит на месте.
 */
@Composable
fun FeedBack(model: AppModel) {
    val view = currentPaper(model)
    val size = LocalWindowInfo.current.containerSize
    LaunchedEffect(view, size) {
        val known = model.painted
        if (view.paper.kind == PaperKind.OWN) model.painted = null
        else if (known?.view != view || known.size != size) model.painted = PaperPainter.paint(view, size.width, size.height)?.let { AppModel.Backdrop(view, size, it) }
    }
    Drawn(model, view)
}

/** Сам фон, уже нарисованный. Первые доли секунды видна одна заливка. */
@Composable
private fun Drawn(model: AppModel, view: PaperView) {
    val painted = model.painted
    if (view.paper.kind == PaperKind.OWN) Sky()
    else if (painted == null) Box(Modifier.fillMaxSize().background(plain(view.paper)))
    else Image(painted.painted.picture, null, Modifier.fillMaxSize().clipToBounds(), Alignment.BottomCenter, ContentScale.None)
}

/**
 * Ещё раз тот же фон, но только у краёв: сообщения под шапкой и под строкой ввода плавно в него уходят. Иначе за
 * плашками и за часами телефона ничего не разобрать.
 */
@Composable
fun FeedEdges(model: AppModel, above: Dp, below: Dp) = Box(
    Modifier.fillMaxSize().graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithCache {
        val (top, bottom) = above.toPx() / size.height to 1 - below.toPx() / size.height
        val veil = Brush.verticalGradient(0f to Color.Black, top * 0.5f to Color.Black.copy(alpha = 0.92f), top to Color.Transparent, bottom to Color.Transparent, (1 + bottom * 2) / 3 to Color.Black.copy(alpha = 0.92f), 1f to Color.Black)
        onDrawWithContent {
            drawContent()
            drawRect(veil, blendMode = BlendMode.DstIn)
        }
    },
) { Drawn(model, currentPaper(model)) }

private fun plain(paper: Paper): Brush {
    val colors = paper.palette.map { Color(it.toLong() or 0xFF000000) }
    return if (colors.size > 1) Brush.linearGradient(colors) else SolidColor(colors.firstOrNull() ?: if (paper.isDark) Color(0xFF202427) else Color(0xFFE4E9EC))
}

/** Плашка с датой того же оттенка, что и фон, только темнее: белые буквы на ней видны на любых обоях. */
@Composable
fun pillColor(model: AppModel): Color {
    val tone = model.painted?.painted?.tone ?: return skin.pill
    return remember(tone) {
        val parts = listOf(tone.red, tone.green, tone.blue)
        val (most, least) = parts.max() to parts.min()
        val light = (most + least) / 2
        val target = (light * 0.48f).coerceIn(0.07f, 0.40f)
        val saturation = if (most - least < 0.01f) 0f else (most - least) / (1 - abs(2 * light - 1))
        // Растягиваем разброс цветов до нужной насыщенности, а потом опускаем до нужной яркости.
        val spread = if (saturation < 0.01f) 0f else saturation.coerceIn(0.1f, 0.36f) * (1 - abs(2 * target - 1)) / (most - least)
        val (red, green, blue) = parts.map { (target + (it - light) * spread).coerceIn(0f, 1f) }
        Color(red, green, blue, 0.55f)
    }
}

/** Выбор фона: сверху видно, как он смотрится, а ниже все, какие есть. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun PapersScreen(model: AppModel) {
    val papers = model.engine.papers
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val dark = skin.dark
    val signIn by model.engine.account.state.collectAsStateWithLifecycle()
    val online by model.engine.account.online.collectAsStateWithLifecycle()
    val version by papers.version.collectAsStateWithLifecycle()
    val current = currentPaper(model).paper
    var loading by remember { mutableStateOf<Paper?>(null) }
    LaunchedEffect(signIn is SignIn.Ready, online) {
        if (signIn is SignIn.Ready && online) try {
            withContext(Dispatchers.IO) { papers.refresh() }
        } catch (_: TdError) {
            // Видны те фоны, которые уже есть на телефоне.
        }
    }
    val shown = remember(version, dark, current) { withCurrent(papers.gallery(dark), current) }
    fun choose(paper: Paper) = scope.launch {
        loading = paper
        try {
            val ready = withContext(Dispatchers.IO) { papers.load(paper) }
            if (ready == null) model.notice = "Эти обои не открылись. Попробуйте другие." else papers.choose(paper, dark)
        } catch (e: TdError) {
            model.notice = Messages.of(e)
        } finally {
            loading = null
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) scope.launch {
            try {
                val paper = withContext(Dispatchers.IO) { papers.add(Photos.toJpeg(Photos.open(context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: throw IOException(), 2560), 90)) }
                papers.choose(paper, dark)
            } catch (_: PhotoUnreadableException) {
                model.notice = "Эту картинку открыть не получилось. Попробуйте другую, лучше JPG или PNG."
            } catch (e: IOException) {
                model.notice = Messages.of(e)
            }
        }
    }

    StatusIcons(!dark, !dark)
    Column(Modifier.fillMaxSize().background(skin.back)) {
        TopBar {
            IconAction(R.drawable.ic_back, "Назад") { model.back() }
            BarTitle("Обои", if (dark) "для тёмной темы" else "для светлой темы", Modifier.padding(start = 8.dp))
        }
        LazyVerticalGrid(GridCells.Fixed(columnsOfWindow()), Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.navigationBars), contentPadding = PaddingValues(8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            item(span = { GridItemSpan(maxLineSpan) }) { Preview(model, current) { papers.choose(it, dark) } }
            item {
                Column(
                    Modifier.aspectRatio(0.62f).clip(RoundedCornerShape(12.dp)).background(skin.over).clickable(role = Role.Button) {
                        model.app.goingAway()
                        picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    },
                    Arrangement.spacedBy(8.dp, Alignment.CenterVertically), Alignment.CenterHorizontally,
                ) {
                    Icon(painterResource(R.drawable.ic_photo), null, Modifier.size(30.dp), skin.accent)
                    Text("Своя картинка", color = skin.link, fontSize = 13.sp)
                }
            }
            items(shown, key = { "${it.id}/${it.isDark}" }) { paper ->
                val chosen = paper.isLike(current)
                Box(
                    Modifier.aspectRatio(0.62f).clip(RoundedCornerShape(12.dp)).combinedClickable(onLongClick = if (!paper.mine) null else ({
                        model.ask(Dialog.Question("Убрать эту картинку?", "Она исчезнет только из списка фонов. Исходный снимок останется на месте.", "Убрать") { withContext(Dispatchers.IO) { papers.remove(paper) } })
                    })) { if (!chosen) choose(paper) }.semantics {
                        selected = chosen
                        contentDescription = if (paper.mine) "Моя картинка" else if (paper.kind == PaperKind.OWN) "Фон приложения" else "Обои Telegram"
                    },
                    Alignment.Center,
                ) {
                    Sample(model, paper)
                    if (chosen) Box(Modifier.fillMaxSize().border(3.dp, skin.accent, RoundedCornerShape(12.dp)))
                    if (chosen || loading == paper) Box(Modifier.size(38.dp).background(if (chosen) skin.accent else Color(0x99000000), CircleShape), Alignment.Center) {
                        if (chosen) Icon(painterResource(R.drawable.ic_check), null, Modifier.size(22.dp), Color.White) else Ring(null, 30.dp)
                    }
                }
            }
            if (signIn !is SignIn.Ready || !online) item(span = { GridItemSpan(maxLineSpan) }) { Note("Нет связи с Telegram. Видны только фоны, которые уже есть на телефоне.", Modifier.padding(8.dp)) }
        }
    }
}

/** Telegram мог убрать выбранные обои из списка. На телефоне они остались. */
private fun withCurrent(papers: List<Paper>, current: Paper) = if (papers.any { it.isLike(current) }) papers else papers.take(1) + current + papers.drop(1)

@Composable
private fun Sample(model: AppModel, paper: Paper) = BoxWithConstraints(Modifier.fillMaxSize().background(plain(paper))) {
    if (paper.kind == PaperKind.OWN) return@BoxWithConstraints Sky()
    val size = IntSize(constraints.maxWidth, constraints.maxHeight)
    val painted by produceState<Painted?>(null, paper, size) {
        value = try {
            PaperPainter.paint(withContext(Dispatchers.IO) { model.engine.papers.sample(paper) }, size.width, size.height)
        } catch (_: TdError) {
            null
        }
    }
    painted?.let { Image(it.picture, null, Modifier.fillMaxSize()) }
}

/** Кусочек ленты на выбранном фоне и его настройки. */
@Composable
private fun Preview(model: AppModel, paper: Paper, change: (Paper) -> Unit) = Column(Modifier.padding(bottom = 6.dp)) {
    Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))) { SampleChat(model, Options.USUAL_TEXT) }
    when (paper.kind) {
        PaperKind.PATTERN -> {
            var strength by remember(paper) { mutableFloatStateOf(paper.intensity / 100f) }
            Row(Modifier.padding(horizontal = 8.dp), Arrangement.spacedBy(14.dp), Alignment.CenterVertically) {
                Note("Узор")
                ThinSlider(strength, "Насыщенность узора", Modifier.weight(1f), onChange = { strength = it }) { change(paper.copy(intensity = (strength * 100).toInt())) }
            }
        }
        PaperKind.IMAGE -> Row(Modifier.fillMaxWidth().clickable(role = Role.Switch) { change(paper.copy(blur = !paper.blur)) }.padding(horizontal = 8.dp), Arrangement.SpaceBetween, Alignment.CenterVertically) {
            Note("Размыть картинку", color = skin.ink)
            Switch(paper.blur, { change(paper.copy(blur = it)) })
        }
        else -> Unit
    }
}

/** Кусочек ленты: на нём видно, как смотрятся обои и размер букв. */
@Composable
fun SampleChat(model: AppModel, textSize: Int) = Box(Modifier.fillMaxWidth().height(190.dp).clipToBounds()) {
    FeedBack(model)
    Column(Modifier.fillMaxSize().padding(10.dp), Arrangement.Bottom) {
        Text("26 декабря", Modifier.align(Alignment.CenterHorizontally).padding(bottom = 8.dp).background(pillColor(model), CircleShape).padding(12.dp, 4.dp), color = Color.White, fontSize = 13.sp)
        for ((text, time) in listOf("Так будет выглядеть лента" to "22:07", "на этом фоне" to "22:09"))
            TimedText(text, textSize, time, Fate.Stored, Modifier.padding(vertical = 2.dp).background(skin.bubble, RoundedCornerShape(15.dp, 15.dp, 15.dp, 3.dp)).padding(11.dp, 6.dp))
    }
}

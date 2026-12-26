package com.mediasafe.app.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Size
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.view.CameraController
import androidx.camera.view.LifecycleCameraController
import androidx.camera.view.PreviewView
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.mediasafe.app.R
import com.mediasafe.app.vault.Archive
import com.mediasafe.app.work.SealedItem
import java.util.concurrent.Executors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val Glass = Color(0x99101214)

private fun Context.has(permission: String) = ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

/** Спрашивает доступ к камере и показывает содержимое, только когда он есть. */
@Composable
private fun WithCamera(model: AppModel, content: @Composable () -> Unit) {
    val context = LocalContext.current
    val activity = LocalActivity.current
    var allowed by remember { mutableStateOf(context.has(Manifest.permission.CAMERA)) }
    val ask = rememberLauncherForActivityResult(RequestPermission()) { allowed = it }
    val request = {
        model.app.goingAway()
        ask.launch(Manifest.permission.CAMERA)
    }
    LaunchedEffect(Unit) { if (!allowed) request() }
    LifecycleResumeEffect(Unit) {
        allowed = context.has(Manifest.permission.CAMERA)
        onPauseOrDispose { }
    }
    // Как в обычных камерах: кнопки стоят на месте, а повёрнутый телефон даёт лежачий снимок.
    DisposableEffect(activity) {
        activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        onDispose { activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED }
    }
    if (allowed) return content()
    Column(Modifier.fillMaxSize().background(Color.Black).windowInsetsPadding(WindowInsets.safeDrawing).padding(32.dp), Arrangement.spacedBy(20.dp, Alignment.CenterVertically), Alignment.CenterHorizontally) {
        Icon(painterResource(R.drawable.ic_camera), null, Modifier.size(72.dp), Color(0xFF7FD9FF))
        Text("Чтобы снимать, приложению нужен доступ к камере.", color = Color.White, fontSize = 18.sp, textAlign = TextAlign.Center)
        MainButton("Разрешить") { if (activity != null) askOrOpenSettings(activity, request) }
    }
}

/** После отказа Android больше не показывает вопрос, остаётся открыть настройки приложения. */
private fun askOrOpenSettings(activity: Activity, ask: () -> Unit) {
    if (ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.CAMERA)) ask()
    else activity.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", activity.packageName, null)))
}

@Composable
fun CameraScreen(model: AppModel, archives: List<Archive>) {
    StatusIcons(false, false)
    WithCamera(model) { Camera(model, archives) }
}

@Composable
private fun Camera(model: AppModel, archives: List<Archive>) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val camera = remember { CameraBox(model.app) }
    val drafts by model.engine.drafts.state.collectAsStateWithLifecycle()
    DisposableEffect(camera, owner) {
        camera.bind(owner)
        onDispose { camera.unbind() }
    }
    val recorded = camera.recorded
    val view = LocalView.current
    DisposableEffect(recorded != null) {
        view.keepScreenOn = recorded != null
        onDispose { view.keepScreenOn = false }
    }
    BackHandler(recorded != null) { camera.stopRecording() }
    BackHandler(recorded == null && camera.pending > 0) { camera.leave { model.back() } }

    val options by model.engine.options.state.collectAsStateWithLifecycle()
    val shelf = model.cameraShelf?.takeIf { (chat, _) -> archives.any { it.chatId == chat } }
        ?: archives.firstNotNullOfOrNull { archive -> archive.liveCategories.firstOrNull { it.id == options.lastCategory }?.let { archive.chatId to it.id } }
        ?: archives.firstOrNull()?.let { it.chatId to "" } ?: return
    val askForSound = rememberLauncherForActivityResult(RequestPermission()) { }
    val askForNotes = rememberLauncherForActivityResult(RequestPermission()) { }
    val blink = remember { Animatable(0f) }
    var opened by remember { mutableStateOf<SealedItem?>(null) }
    var noting by remember { mutableStateOf(false) }
    val setMode = { video: Boolean ->
        if (video != camera.video) {
            camera.configure(video)
            if (video && !context.has(Manifest.permission.RECORD_AUDIO)) {
                model.app.goingAway()
                askForSound.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
    }

    Column(Modifier.fillMaxSize().background(Color.Black).windowInsetsPadding(WindowInsets.safeDrawing)) {
        Row(Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 8.dp), Arrangement.SpaceBetween, Alignment.CenterVertically) {
            IconAction(R.drawable.ic_back, "Назад", Color.White) { if (recorded == null) camera.leave { model.back() } else camera.stopRecording() }
            if (recorded == null) ModeSwitch(camera.video, setMode) else Text(
                "${Words.length(recorded.seconds.toDouble())} · ${Words.size(recorded.bytes)}",
                Modifier.background(Color(0xFFFF3B30), CircleShape).padding(16.dp, 8.dp), color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Medium,
            )
            val (icon, label) = when {
                camera.video && camera.torch -> R.drawable.ic_flash_on to "Свет включён"
                camera.video -> R.drawable.ic_flash_off to "Свет выключен"
                camera.flash == ImageCapture.FLASH_MODE_ON -> R.drawable.ic_flash_on to "Вспышка включена"
                camera.flash == ImageCapture.FLASH_MODE_OFF -> R.drawable.ic_flash_off to "Вспышка выключена"
                else -> R.drawable.ic_flash_auto to "Вспышка: авто"
            }
            IconAction(icon, label, Color.White, onClick = camera::switchLight)
        }
        Box(Modifier.weight(1f).fillMaxWidth().clip(RoundedCornerShape(18.dp))) {
            AndroidView({
                PreviewView(it).apply {
                    implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                    scaleType = PreviewView.ScaleType.FIT_CENTER
                    controller = camera.controller
                }
            }, Modifier.fillMaxSize())
            Box(Modifier.fillMaxSize().drawBehind { drawRect(Color.Black, alpha = blink.value) })
            if (recorded == null) Row(Modifier.align(Alignment.TopCenter).padding(12.dp), Arrangement.spacedBy(8.dp)) {
                Place(archives, shelf) { model.aim(it.first, it.second) }
                Row(Modifier.clip(CircleShape).background(Glass).clickable(role = Role.Button) { noting = true }.height(42.dp).padding(horizontal = 14.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                    Icon(painterResource(R.drawable.ic_edit), null, Modifier.size(17.dp), Color.White)
                    Text(model.cameraNote.ifBlank { "Комментарий" }, Modifier.weight(1f, fill = false), color = Color.White, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            // Лента снятого лежит поверх изображения. Если бы она его сдвигала, камера запускалась бы заново и теряла
            // тот самый снимок, ради которого лента появилась.
            Column(Modifier.align(Alignment.BottomCenter), horizontalAlignment = Alignment.CenterHorizontally) {
                if (camera.trouble.isNotEmpty()) Text(camera.trouble, Modifier.padding(12.dp).background(Glass, RoundedCornerShape(12.dp)).padding(14.dp, 8.dp), color = Color(0xFFFFB3AB), fontSize = 14.sp, textAlign = TextAlign.Center)
                if (recorded == null && drafts.size + camera.pending > 0) Column(Modifier.fillMaxWidth().background(Glass)) {
                    DraftRow(model, drafts, camera.pending) { opened = it }
                    MainButton("Отправить: ${drafts.size}", Modifier.padding(horizontal = 14.dp, vertical = 10.dp), enabled = drafts.isNotEmpty() && camera.pending == 0) {
                        val chosen = drafts
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) { model.engine.drafts.send(chosen, shelf.first, shelf.second, model.cameraNote.trim()) }
                            } catch (e: java.io.IOException) {
                                camera.trouble = Messages.of(e)
                                return@launch
                            }
                            model.notice = "Отправляю: ${Words.files(chosen.size)}."
                            model.cameraNote = ""
                        }
                        if (Build.VERSION.SDK_INT >= 33 && !context.has(Manifest.permission.POST_NOTIFICATIONS)) {
                            model.app.goingAway()
                            askForNotes.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(28.dp, 12.dp, 28.dp, 16.dp), Arrangement.SpaceBetween, Alignment.CenterVertically) {
            Spacer(Modifier.size(48.dp))
            Shutter(camera.video, recorded != null, camera.ready) {
                when {
                    recorded != null -> camera.stopRecording()
                    camera.video -> camera.startRecording(context.has(Manifest.permission.RECORD_AUDIO))
                    else -> {
                        camera.shoot()
                        scope.launch {
                            blink.snapTo(0.8f)
                            blink.animateTo(0f, tween(220))
                        }
                    }
                }
            }
            if (camera.hasFront && recorded == null) IconAction(R.drawable.ic_switch_camera, "Другая камера", Color.White, onClick = camera::switchCamera) else Spacer(Modifier.size(48.dp))
        }
    }
    if (noting) NoteDialog(model.cameraNote, { noting = false }) { model.cameraNote = it; noting = false }
    opened?.let { item -> DraftDialog(model, item) { opened = null } }
}

@Composable
private fun ModeSwitch(video: Boolean, onChange: (Boolean) -> Unit) = Row(Modifier.background(Color(0x26FFFFFF), CircleShape).padding(3.dp)) {
    for ((isVideo, title) in listOf(false to "Фото", true to "Видео")) Box(
        Modifier.clip(CircleShape).background(if (isVideo == video) Color.White else Color.Transparent).clickable(role = Role.Tab) { onChange(isVideo) }.semantics { selected = isVideo == video }.padding(20.dp, 8.dp),
    ) { Text(title, color = if (isVideo == video) Color(0xFF1E2226) else Color.White, fontSize = 14.5.sp, fontWeight = FontWeight.Medium) }
}

/** Куда попадёт снятое. */
@Composable
private fun Place(archives: List<Archive>, shelf: Pair<Long, String>, onChange: (Pair<Long, String>) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val archive = archives.first { it.chatId == shelf.first }
    val category = archive.liveCategories.firstOrNull { it.id == shelf.second }?.name
    Box {
        Row(Modifier.clip(CircleShape).background(Glass).clickable(role = Role.DropdownList) { open = true }.height(42.dp).padding(start = 14.dp, end = 8.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
            Text(category ?: archive.title, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1)
            Icon(painterResource(R.drawable.ic_down), "Группа и категория", Modifier.size(20.dp), Color.White)
        }
        androidx.compose.material3.DropdownMenu(open, { open = false }) {
            for (place in archives) for ((id, name) in listOf("" to "без категории") + place.liveCategories.map { it.id to it.name }) androidx.compose.material3.DropdownMenuItem(
                { Text(if (archives.size > 1) "${place.title}: $name" else name.replaceFirstChar(Char::uppercase)) },
                {
                    open = false
                    onChange(place.chatId to id)
                },
            )
        }
    }
}

@Composable
private fun DraftRow(model: AppModel, drafts: List<SealedItem>, pending: Int, onOpen: (SealedItem) -> Unit) {
    val list = rememberLazyListState()
    LaunchedEffect(drafts.size, pending) { if (drafts.size + pending > 0) list.animateScrollToItem(drafts.size + pending - 1) }
    LazyRow(Modifier.fillMaxWidth().padding(top = 10.dp), list, PaddingValues(horizontal = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items(drafts, { it.item.id }) { draft ->
            val picture by produceState<ImageBitmap?>(null, draft.item.id) { value = model.thumb(draft) }
            Box(Modifier.size(58.dp).clip(RoundedCornerShape(12.dp)).background(Color(0x26FFFFFF)).clickable { onOpen(draft) }.semantics { contentDescription = draft.item.name }, Alignment.BottomCenter) {
                picture?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
                if (draft.item.seconds > 0) Text(Words.length(draft.item.seconds), Modifier.background(Glass, CircleShape).padding(6.dp, 0.dp), color = Color.White, fontSize = 11.sp)
            }
        }
        items(pending) { Box(Modifier.size(58.dp).background(Color(0x26FFFFFF), RoundedCornerShape(12.dp)), Alignment.Center) { CircularProgressIndicator(Modifier.size(22.dp), Color(0xFF7FD9FF), strokeWidth = 2.5.dp) } }
    }
}

/** Кнопка съёмки с золотым кольцом, как на значке. Во время записи сжимается в квадрат. */
@Composable
private fun Shutter(video: Boolean, recording: Boolean, enabled: Boolean, onPress: () -> Unit) {
    val side by animateDpAsState(if (recording) 30.dp else 60.dp, label = "размер")
    val corner by animateDpAsState(if (recording) 8.dp else 30.dp, label = "форма")
    Box(
        Modifier.size(80.dp).border(4.dp, Color(0xFFFFC145), CircleShape).clip(CircleShape).clickable(enabled = enabled, role = Role.Button, onClick = onPress)
            .semantics { contentDescription = if (recording) "Остановить запись" else if (video) "Снять видео" else "Снять фото" },
        Alignment.Center,
    ) { Box(Modifier.size(side).background(if (!enabled) Color.Gray else if (video) Color(0xFFFF3B30) else Color.White, RoundedCornerShape(corner))) }
}

@Composable
private fun NoteDialog(text: String, close: () -> Unit, save: (String) -> Unit) {
    var note by remember { mutableStateOf(text) }
    AlertDialog(
        close, { TextAction("Готово") { save(note) } }, dismissButton = { TextAction("Отмена", onClick = close) },
        title = { Text("Комментарий к снимкам", color = skin.ink, fontSize = 19.sp) }, text = { Field(note, "Комментарий", hint = "Например, у реки", lines = 5) { note = it.take(4000) } }, containerColor = skin.box,
    )
}

/** Снятое можно рассмотреть и выбросить до отправки. */
@Composable
private fun DraftDialog(model: AppModel, item: SealedItem, close: () -> Unit) {
    val picture by produceState<ImageBitmap?>(null, item.item.id) { value = model.draftPicture(item) }
    AlertDialog(
        close, { TextAction("Оставить", onClick = close) },
        dismissButton = {
            TextAction("Выбросить", color = skin.red) {
                model.engine.drafts.remove(item)
                close()
            }
        },
        title = { Text(item.item.name, color = skin.ink, fontSize = 17.sp) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                picture?.let { Image(it, null, Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)), contentScale = ContentScale.FillWidth) }
                Note(Words.size(item.item.size) + if (item.item.seconds > 0) ", длится ${Words.length(item.item.seconds)}" else ", ${item.item.width} на ${item.item.height}")
            }
        },
        containerColor = skin.box,
    )
}

/** Чтение кода с экрана компьютера. Картинка с камеры никуда не записывается. */
@Composable
fun ScanScreen(model: AppModel, take: (String) -> Boolean, close: () -> Unit) {
    StatusIcons(false, false)
    WithCamera(model) {
        val context = LocalContext.current
        val owner = LocalLifecycleOwner.current
        var strange by remember { mutableStateOf(false) }
        val controller = remember { LifecycleCameraController(context) }
        val worker = remember { Executors.newSingleThreadExecutor() }
        DisposableEffect(owner) {
            val reader = QRCodeReader()
            controller.setEnabledUseCases(CameraController.IMAGE_ANALYSIS)
            controller.imageAnalysisBackpressureStrategy = ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST
            // В обычном кадре 640 на 480 мелкие клетки кода с экрана компьютера сливаются.
            controller.imageAnalysisResolutionSelector = ResolutionSelector.Builder().setResolutionStrategy(ResolutionStrategy(Size(1280, 960), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)).build()
            var done = false
            controller.setImageAnalysisAnalyzer(worker) { image ->
                image.use { frame ->
                    val plane = frame.planes[0]
                    val light = ByteArray(plane.buffer.remaining()).also(plane.buffer::get)
                    val source = PlanarYUVLuminanceSource(light, plane.rowStride, frame.height, 0, 0, frame.width, frame.height, false)
                    val text = try {
                        reader.decode(BinaryBitmap(HybridBinarizer(source)), mapOf(DecodeHintType.TRY_HARDER to true)).text
                    } catch (_: ReaderException) {
                        null
                    } finally {
                        reader.reset()
                    }
                    if (text != null) context.mainExecutor.execute {
                        if (!done) {
                            done = take(text)
                            strange = !done
                        }
                    }
                }
            }
            controller.bindToLifecycle(owner)
            onDispose {
                controller.unbind()
                worker.shutdown()
            }
        }
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            AndroidView({ PreviewView(it).apply { this.controller = controller } }, Modifier.fillMaxSize())
            Box(Modifier.align(Alignment.Center).size(250.dp).border(3.dp, Color(0xFFFFC145), RoundedCornerShape(22.dp)))
            Column(Modifier.align(Alignment.BottomCenter).windowInsetsPadding(WindowInsets.safeDrawing).padding(24.dp), Arrangement.spacedBy(14.dp), Alignment.CenterHorizontally) {
                Text(
                    if (strange) "Это другой код. Нужен тот, что показывает меню «Ключ восстановления»." else "Наведите камеру на код из меню «Ключ восстановления».",
                    Modifier.background(Glass, RoundedCornerShape(12.dp)).padding(16.dp, 10.dp), color = Color.White, fontSize = 15.5.sp, textAlign = TextAlign.Center,
                )
                TextAction("Назад", color = Color.White, onClick = close)
            }
        }
    }
}

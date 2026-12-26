package com.mediasafe.app.ui

import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.os.storage.StorageManager
import androidx.camera.core.AspectRatio
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileDescriptorOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recording
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.CameraController
import androidx.camera.view.LifecycleCameraController
import androidx.camera.view.video.AudioConfig
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.exifinterface.media.ExifInterface
import androidx.lifecycle.LifecycleOwner
import com.mediasafe.app.App
import com.mediasafe.app.crypto.ArchiveKey
import com.mediasafe.app.media.PhotoUnreadableException
import com.mediasafe.app.media.Photos
import com.mediasafe.app.media.Probe
import com.mediasafe.app.media.Scratch
import com.mediasafe.app.storage.ErrorLog
import com.mediasafe.app.work.Source
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/** Сколько уже записано. */
class Recorded(val seconds: Int, val bytes: Long)

/**
 * Камера, после которой в памяти телефона не остаётся открытых файлов. Снимок приходит прямо в память
 * приложения и сразу шифруется, а видео пишется в зашифрованный черновик.
 */
@Stable
class CameraBox(private val app: App) {
    val controller = LifecycleCameraController(app)
    private val main = ContextCompat.getMainExecutor(app)
    private var recording: Recording? = null

    /** По одному за раз: порядок сохраняется, а в памяти не бывает двух больших картинок сразу. */
    private val turn = Mutex()

    /**
     * Сколько кадров ещё в самой камере. Перенастраивать или выключать её в это время нельзя: кадр пропал бы.
     * Снимок в хорошем качестве делается до двух секунд, и человек успевает нажать что-нибудь ещё.
     */
    private var shooting = 0
    private var waiting: (() -> Unit)? = null
    private val clock = Handler(Looper.getMainLooper())

    var ready by mutableStateOf(false)
        private set
    var hasFront by mutableStateOf(false)
        private set
    var video by mutableStateOf(false)
        private set
    var torch by mutableStateOf(false)
        private set
    var flash by mutableIntStateOf(ImageCapture.FLASH_MODE_AUTO)
        private set

    /** Null, если запись не идёт. */
    var recorded by mutableStateOf<Recorded?>(null)
        private set

    /** Сколько снимков ещё шифруется. */
    var pending by mutableIntStateOf(0)
        private set
    var trouble by mutableStateOf("")

    fun bind(owner: LifecycleOwner) {
        controller.setEnabledUseCases(CameraController.IMAGE_CAPTURE)
        controller.imageCaptureMode = ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY
        controller.bindToLifecycle(owner)
        controller.initializationFuture.addListener({
            hasFront = controller.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA) && controller.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)
            if (!controller.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA) && controller.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA)) controller.cameraSelector = CameraSelector.DEFAULT_FRONT_CAMERA
            configure(video)
            ready = true
        }, main)
    }

    fun unbind() {
        recording?.stop()
        whenFree { controller.unbind() }
    }

    /** Уйти с экрана можно, только когда камера отдаст последний кадр: вместе с экраном она выключается. */
    fun leave(go: () -> Unit) = whenFree(go)

    /** Делает это сразу или как только камера отдаст последний кадр. Ждать её вечно тоже незачем. */
    private fun whenFree(change: () -> Unit) {
        if (shooting == 0) return change()
        ready = false
        waiting = {
            change()
            ready = true
        }
        clock.postDelayed(::proceed, PATIENCE_MILLIS)
    }

    private fun proceed() {
        clock.removeCallbacksAndMessages(null)
        waiting?.also { waiting = null }?.invoke()
    }

    /** Камера отдала кадр или отказалась. */
    private fun shot() = main.execute { if (--shooting == 0) proceed() }

    /** Настраивает камеру на фото или видео. Вместе они не нужны, а по отдельности качество выше. */
    fun configure(forVideo: Boolean) {
        video = forVideo
        whenFree { tune(forVideo) }
    }

    private fun tune(forVideo: Boolean) {
        torch = false
        controller.previewResolutionSelector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy(if (forVideo) AspectRatio.RATIO_16_9 else AspectRatio.RATIO_4_3, AspectRatioStrategy.FALLBACK_RULE_AUTO)).build()
        if (forVideo) controller.videoCaptureQualitySelector = QualitySelector.from(Quality.FHD, FallbackStrategy.lowerQualityOrHigherThan(Quality.FHD))
        controller.setEnabledUseCases(if (forVideo) CameraController.VIDEO_CAPTURE else CameraController.IMAGE_CAPTURE)
        controller.imageCaptureFlashMode = flash
    }

    fun switchCamera() = whenFree {
        torch = false
        controller.cameraSelector = if (controller.cameraSelector == CameraSelector.DEFAULT_BACK_CAMERA) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
    }

    fun switchLight() {
        if (video) {
            torch = !torch
            controller.enableTorch(torch)
        } else {
            flash = when (flash) {
                ImageCapture.FLASH_MODE_AUTO -> ImageCapture.FLASH_MODE_ON
                ImageCapture.FLASH_MODE_ON -> ImageCapture.FLASH_MODE_OFF
                else -> ImageCapture.FLASH_MODE_AUTO
            }
            controller.imageCaptureFlashMode = flash
        }
    }

    fun shoot() {
        // Ключ берём до съёмки: если архив запрут, пока кадр готовится, он всё равно не пропадёт.
        val key = app.engine.lock.lease() ?: return
        val name = "Фото ${stamp()}.jpg"
        begin()
        trouble = ""
        val callback = object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                shot()
                val data = image.use { frame -> frame.planes[0].buffer.let { buffer -> ByteArray(buffer.remaining()).also(buffer::get) } }
                keep(key) {
                    val upright = straighten(data, image.imageInfo.rotationDegrees)
                    app.engine.drafts.add(key, Snapshot(name, upright), Probe.photo(upright, "image/jpeg"))
                    data.fill(0)
                    upright.fill(0)
                }
            }

            override fun onError(exception: ImageCaptureException) {
                shot()
                fail(key, exception)
            }
        }
        shooting++
        try {
            controller.takePicture(Dispatchers.IO.asExecutor(), callback)
        } catch (e: IllegalStateException) {
            shot()
            fail(key, e)
        }
    }

    /**
     * Камера отдаёт точки так, как стоит матрица, а поворот пишет в сведениях о снимке. Если она этого не
     * сделала, поворачиваем сами.
     */
    private fun straighten(data: ByteArray, degrees: Int): ByteArray {
        val known = try {
            ExifInterface(ByteArrayInputStream(data)).rotationDegrees
        } catch (_: IOException) {
            0
        }
        if (known == degrees) return data
        return try {
            val picture = Photos.open(data)
            val turned = android.graphics.Bitmap.createBitmap(picture, 0, 0, picture.width, picture.height, android.graphics.Matrix().apply { postRotate((degrees - known).toFloat()) }, true)
            Photos.toJpeg(turned, 95)
        } catch (_: PhotoUnreadableException) {
            data
        }
    }

    /** [sound] можно включать, только если микрофон разрешён. */
    @SuppressLint("MissingPermission")
    fun startRecording(sound: Boolean) {
        // Записанное потом шифруется в архив, и какое-то время в телефоне лежат обе копии. Поэтому на саму запись
        // остаётся половина свободного места: иначе снятое было бы некуда положить.
        app.scratches.mkdirs()
        if (app.scratches.usableSpace < CROWDED) app.engine.cache.shrink(CROWDED - app.scratches.usableSpace)
        val limit = (app.scratches.usableSpace - SPARE) / 2
        if (limit < SMALLEST) {
            trouble = "В телефоне почти нет места. Освободите его и попробуйте снова."
            return
        }
        val key = app.engine.lock.lease() ?: return
        val name = "Видео ${stamp()}.mp4"
        trouble = ""
        val scratch = try {
            app.recordings.begin()
        } catch (e: IOException) {
            return fail(key, e, counted = false)
        }
        try {
            val descriptor = scratch.descriptor(app.getSystemService(StorageManager::class.java))
            recorded = Recorded(0, 0)
            recording = controller.startRecording(FileDescriptorOutputOptions.Builder(descriptor).setFileSizeLimit(limit).build(), AudioConfig.create(sound), main) { event ->
                recorded = Recorded((event.recordingStats.recordedDurationNanos / 1_000_000_000).toInt(), event.recordingStats.numBytesRecorded)
                if (event !is VideoRecordEvent.Finalize) return@startRecording
                recording = null
                recorded = null
                descriptor.close()
                begin()
                if (event.error == VideoRecordEvent.Finalize.ERROR_NO_VALID_DATA || scratch.size == 0L) {
                    scratch.discard()
                    fail(key, event.cause as? Exception ?: IOException())
                } else {
                    if (event.hasError()) event.cause?.let { ErrorLog.write("Запись видео ${event.error}", it) }
                    if (event.error == VideoRecordEvent.Finalize.ERROR_FILE_SIZE_LIMIT_REACHED || event.error == VideoRecordEvent.Finalize.ERROR_INSUFFICIENT_STORAGE)
                        trouble = "Запись остановилась: в телефоне кончается место. Всё снятое сохранено."
                    keep(key) { store(key, scratch, name) }
                }
            }
        } catch (e: Exception) {
            recorded = null
            scratch.discard()
            fail(key, e, counted = false)
        }
    }

    /** Законченная запись сначала надёжно ложится на своё место и только потом переезжает в архив. */
    private suspend fun store(key: ArchiveKey, scratch: Scratch, name: String) {
        try {
            app.recordings.keep(key, scratch, name)
        } catch (_: IOException) {
            // Не хватило последних килобайт.
            app.engine.cache.shrink(SPARE)
            app.recordings.keep(key, scratch, name)
        }
        try {
            app.recordings.settle(key)
        } catch (_: IOException) {
            main.execute { trouble = "Видео записано, но в архив пока не поместилось: в телефоне мало места. Оно не пропало. Освободите место и нажмите «Ещё раз» на главном экране." }
        }
    }

    fun stopRecording() {
        recording?.stop()
    }

    private fun begin() {
        pending++
        app.encrypting.update { it + 1 }
    }

    private fun end() {
        app.encrypting.update { it - 1 }
        main.execute { pending-- }
    }

    private fun keep(key: ArchiveKey, work: suspend () -> Unit) {
        app.scope.launch {
            try {
                turn.withLock { work() }
            } catch (e: Exception) {
                ErrorLog.write("Снимок", e)
                main.execute { trouble = "Снимок не сохранился: ${Messages.of(e).lowercase()}" }
            } finally {
                key.erase()
                end()
            }
        }
    }

    private fun fail(key: ArchiveKey, reason: Exception, counted: Boolean = true) {
        key.erase()
        ErrorLog.write("Камера", reason)
        if (counted) end()
        main.execute { trouble = "Камера не отдала снимок. Попробуйте ещё раз." }
    }

    private fun stamp(): String = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH.mm.ss"))

    private class Snapshot(override val name: String, private val data: ByteArray) : Source {
        override val size get() = data.size.toLong()
        override fun open(): InputStream = ByteArrayInputStream(data)
    }

    private companion object {
        const val SPARE = 64L shl 20
        const val PATIENCE_MILLIS = 5000L

        /** Меньше записывать нет смысла: это несколько секунд. */
        const val SMALLEST = 20L shl 20

        /** Если свободного меньше, кеш уступает место записи. */
        const val CROWDED = 2L shl 30
    }
}

package com.mediasafe.app.media

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import com.mediasafe.app.storage.ErrorLog
import com.mediasafe.app.vault.ItemType
import com.mediasafe.app.work.Facts
import com.mediasafe.app.work.Source
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** Вид файла по его расширению. */
object Kinds {
    private val known = mapOf(
        "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "png" to "image/png", "webp" to "image/webp", "gif" to "image/gif", "bmp" to "image/bmp",
        "tif" to "image/tiff", "tiff" to "image/tiff", "heic" to "image/heic", "heif" to "image/heif", "avif" to "image/avif",
        "mp4" to "video/mp4", "m4v" to "video/mp4", "mov" to "video/quicktime", "3gp" to "video/3gpp", "mkv" to "video/x-matroska", "webm" to "video/webm",
        "avi" to "video/x-msvideo", "wmv" to "video/x-ms-wmv", "mpg" to "video/mpeg", "mpeg" to "video/mpeg", "mts" to "video/mp2t", "m2ts" to "video/mp2t",
        "mp3" to "audio/mpeg", "m4a" to "audio/mp4", "aac" to "audio/aac", "flac" to "audio/flac", "wav" to "audio/wav", "wma" to "audio/x-ms-wma",
        "ogg" to "audio/ogg", "opus" to "audio/ogg", "amr" to "audio/amr", "pdf" to "application/pdf", "txt" to "text/plain", "zip" to "application/zip",
    )

    fun mimeOf(name: String) = known[name.substringAfterLast('.', "").lowercase()] ?: "application/octet-stream"

    fun typeOf(mime: String) = when (mime.substringBefore('/')) {
        "image" -> ItemType.PHOTO
        "video" -> ItemType.VIDEO
        "audio" -> ItemType.AUDIO
        else -> ItemType.FILE
    }
}

/** Файл, который пользователь выбрал через системное окно. */
class UriSource(private val context: Context, val uri: Uri) : Source {
    override val name: String
    override val size: Long

    init {
        var title = ""
        var length = -1L
        try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { row ->
                if (row.moveToFirst()) {
                    title = row.getString(0).orEmpty()
                    if (!row.isNull(1)) length = row.getLong(1)
                }
            }
        } catch (e: RuntimeException) {
            // Чужое хранилище может отказать как угодно. Без имени и размера обойдёмся.
            ErrorLog.write("Сведения о файле", e)
        }
        name = title.ifBlank { "Файл" }
        size = length
    }

    /** Спрашивается отдельно: чужие хранилища этого поля могут и не знать. */
    override val modified: OffsetDateTime? by lazy {
        try {
            context.contentResolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_LAST_MODIFIED), null, null, null)?.use { row ->
                if (row.moveToFirst() && !row.isNull(0)) row.getLong(0).takeIf { it > 0 }?.let { Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).toOffsetDateTime() } else null
            }
        } catch (_: RuntimeException) {
            null
        }
    }

    override fun open(): InputStream = context.contentResolver.openInputStream(uri) ?: throw FileNotFoundException()
    fun retriever() = MediaMetadataRetriever().apply { setDataSource(context, uri) }
}

/** Узнаёт о файле всё нужное для карточки и делает миниатюру, ничего не записывая в память телефона. */
object Probe {
    /** Длинная сторона миниатюры. Хватает и для плиток, и для экрана компьютера. */
    const val THUMB_SIDE = 480
    private const val THUMB_QUALITY = 82

    /** Больше читать целиком в память ради миниатюры не станем. */
    private const val LARGEST_PHOTO = 120L shl 20

    suspend fun look(source: Source): Facts = withContext(Dispatchers.IO) {
        val mime = Kinds.mimeOf(source.name)
        when (Kinds.typeOf(mime)) {
            ItemType.PHOTO -> if (source.size > LARGEST_PHOTO) Facts(ItemType.PHOTO, mime) else photo(source.open().use { it.readBytes() }, mime)
            ItemType.VIDEO, ItemType.AUDIO -> (source as? UriSource)?.let { movie(it::retriever, mime) } ?: Facts(Kinds.typeOf(mime), mime)
            ItemType.FILE -> Facts(ItemType.FILE, mime)
        }
    }

    fun photo(data: ByteArray, mime: String): Facts {
        val about = Photos.look(data) ?: return Facts(ItemType.PHOTO, mime)
        val thumb = try {
            Photos.toJpeg(Photos.open(data, THUMB_SIDE), THUMB_QUALITY)
        } catch (_: PhotoUnreadableException) {
            ByteArray(0)
        }
        return Facts(ItemType.PHOTO, mime, about.uprightWidth, about.uprightHeight, taken = about.taken, thumb = thumb)
    }

    /** Видео или звук. */
    fun movie(open: () -> MediaMetadataRetriever, mime: String): Facts {
        val plain = Facts(Kinds.typeOf(mime), mime)
        val movie = try {
            open()
        } catch (_: RuntimeException) {
            // Так Android отвечает на повреждённый файл или незнакомый вид записи.
            return plain
        }
        try {
            fun number(key: Int) = movie.extractMetadata(key)?.toLongOrNull() ?: 0
            val millis = number(MediaMetadataRetriever.METADATA_KEY_DURATION)
            val hasPicture = movie.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) != null
            val upright = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION) % 180 == 0L
            val width = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH).toInt()
            val height = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT).toInt()
            // Самое начало часто бывает чёрным.
            val frame: Bitmap? = if (hasPicture) movie.getFrameAtTime(minOf(1_000_000L, millis * 200)) ?: movie.frameAtTime else null
            return Facts(
                // В файле с расширением видео может оказаться один звук.
                type = if (plain.type == ItemType.VIDEO && !hasPicture && millis > 0) ItemType.AUDIO else plain.type,
                mime = mime, width = if (upright) width else height, height = if (upright) height else width, seconds = millis / 1000.0,
                taken = movie.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE)?.let(::moment),
                thumb = frame?.let { Photos.toJpeg(Photos.shrink(it, THUMB_SIDE), THUMB_QUALITY) } ?: ByteArray(0),
            )
        } catch (_: RuntimeException) {
            return plain
        } finally {
            try {
                movie.release()
            } catch (_: IOException) {
            }
        }
    }

    fun movie(data: MediaDataSource, mime: String) = movie({ MediaMetadataRetriever().apply { setDataSource(data) } }, mime)

    private val time = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss")

    /** Дата записи внутри файла: «20240506T070809.000Z». Если её нет, там стоит 1904 год. */
    private fun moment(text: String): OffsetDateTime? = try {
        LocalDateTime.parse(text.take(15), time).takeIf { it.year in 1971..2100 }?.atOffset(ZoneOffset.UTC)?.atZoneSameInstant(ZoneId.systemDefault())?.toOffsetDateTime()
    } catch (_: DateTimeException) {
        null
    }
}

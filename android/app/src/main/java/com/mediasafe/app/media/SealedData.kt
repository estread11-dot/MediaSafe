package com.mediasafe.app.media

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import com.mediasafe.app.crypto.SealedReader

/**
 * Отдаёт плееру расшифрованные байты прямо из памяти. Плеер просит их с любого места, а читатель проверяет
 * каждый кусок до того, как плеер его увидит.
 *
 * @param take откуда взять читателя.
 * @param isOwn читатель нужен только здесь, и закрыть его надо самим.
 */
@OptIn(UnstableApi::class)
class SealedData private constructor(private val take: () -> SealedReader, private val isOwn: Boolean) : BaseDataSource(false) {
    private var current: SealedReader? = null
    private var at = 0L
    private var left = 0L
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        val reader = take().also { current = it }
        at = dataSpec.position
        left = if (dataSpec.length == C.LENGTH_UNSET.toLong()) (reader.length - at).coerceAtLeast(0) else dataSpec.length
        opened = true
        transferStarted(dataSpec)
        return left
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (left <= 0) return C.RESULT_END_OF_INPUT
        val read = (current ?: return C.RESULT_END_OF_INPUT).read(at, buffer, offset, minOf(left, length.toLong()).toInt())
        if (read < 0) return C.RESULT_END_OF_INPUT
        at += read
        left -= read
        bytesTransferred(read)
        return read
    }

    override fun getUri(): Uri = Uri.EMPTY

    override fun close() {
        if (!opened) return
        opened = false
        transferEnded()
        if (isOwn) current?.close()
        current = null
    }

    /** Один читатель на всю жизнь плеера: так смотрят видео. */
    class Shared(private val reader: SealedReader) : DataSource.Factory {
        override fun createDataSource() = SealedData({ reader }, isOwn = false)
    }

    /** Читатель открывается, когда дойдёт очередь, и тут же закрывается: так играет список песен. */
    class Own(private val open: () -> SealedReader) : DataSource.Factory {
        override fun createDataSource() = SealedData(open, isOwn = true)
    }
}

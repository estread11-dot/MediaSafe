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
 */
@OptIn(UnstableApi::class)
class SealedData(private val reader: SealedReader) : BaseDataSource(false) {
    private var at = 0L
    private var left = 0L
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        at = dataSpec.position
        left = if (dataSpec.length == C.LENGTH_UNSET.toLong()) (reader.length - at).coerceAtLeast(0) else dataSpec.length
        opened = true
        transferStarted(dataSpec)
        return left
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (left <= 0) return C.RESULT_END_OF_INPUT
        val read = reader.read(at, buffer, offset, minOf(left, length.toLong()).toInt())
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
    }

    class Factory(private val reader: SealedReader) : DataSource.Factory {
        override fun createDataSource() = SealedData(reader)
    }
}

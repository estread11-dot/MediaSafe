package com.mediasafe.app.work

import java.io.IOException
import java.io.InputStream

/** Файл, который обрывается посередине. */
class BytesProblem(override val name: String) : Source {
    override val size = 100_000L
    override fun open(): InputStream = object : InputStream() {
        private var left = 50_000
        override fun read(): Int = if (left-- > 0) 1 else throw IOException("нет доступа к $name")
    }
}

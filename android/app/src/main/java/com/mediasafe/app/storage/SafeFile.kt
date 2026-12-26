package com.mediasafe.app.storage

import java.io.File
import java.io.FileOutputStream
import java.io.IOException

object SafeFile {
    /** Записывает файл целиком или не трогает прежний: оборваться посередине запись не может. */
    fun write(file: File, data: ByteArray, durable: Boolean = true) {
        file.parentFile?.mkdirs()
        val temp = File(file.path + ".new")
        FileOutputStream(temp).use { stream ->
            stream.write(data)
            if (durable) stream.fd.sync()
        }
        if (!temp.renameTo(file)) throw IOException("rename failed")
    }

    fun read(file: File): ByteArray? = try {
        if (file.exists()) file.readBytes() else null
    } catch (e: IOException) {
        ErrorLog.write("Чтение файла", e)
        null
    }
}

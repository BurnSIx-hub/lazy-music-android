package com.lazymusic.app

import java.io.File
import java.io.IOException
import java.util.concurrent.Executors

/** Запись файлов с данными человека: обрыв на середине не должен портить прежнее. */
object Files {

    /** По одному и по порядку: запись, начатая позже, позже и ложится. */
    private val line = Executors.newSingleThreadExecutor { r -> Thread(r, "lazy-files").apply { isDaemon = true } }

    /** Заменить содержимое целиком: сперва рядом, потом на место. */
    fun replace(file: File, text: String) {
        val tmp = File(file.path + ".tmp")
        tmp.outputStream().use {
            it.write(text.toByteArray(Charsets.UTF_8))
            it.fd.sync()
        }
        if (!tmp.renameTo(file)) throw IOException("${file.name}: не переименовался")
    }

    /** То же в стороне от экрана; сбой — в журнал. */
    fun later(file: File, text: String) = line.execute {
        runCatching { replace(file, text) }.onFailure { Diag.w("${file.name} не записался: ${Diag.chain(it)}") }
    }

    /** Файл не прочитался — отложить: вдруг спасут руками, а поверх запишется новое. */
    fun spoiled(file: File, why: Throwable) {
        Diag.w("${file.name} не прочитался, отложен: ${Diag.chain(why)}")
        file.renameTo(File(file.path + ".bad"))
    }
}

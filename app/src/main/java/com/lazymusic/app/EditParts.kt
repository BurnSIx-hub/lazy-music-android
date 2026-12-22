package com.lazymusic.app

import android.content.Context
import kotlinx.coroutines.delay
import java.io.File
import java.io.IOException

/**
 * Части трека — ударные, бас, остальное, голос. Делит их нейросеть на
 * компьютере: телефону это не по силам. Телефон просит, ждёт и забирает
 * четыре готовые записи.
 *
 * Весят они сотни мегабайт, поэтому держим только у последнего трека.
 */
object EditParts {

    private const val MISSES = 8

    private fun dir(context: Context) = File(context.cacheDir, "studio/parts").apply { mkdirs() }
    private fun file(context: Context, id: String, n: Int) = File(dir(context), "$id/$n.wav")

    /** Части, забранные раньше, — или null. */
    fun saved(context: Context, id: String): List<Pcm>? {
        val files = List(4) { file(context, id, it) }
        if (files.any { !it.isFile }) return null
        return runCatching { files.map { EditSound.map(it, EditFile.HEAD) } }.getOrNull()
    }

    /** Забрать с компьютера, если трек там уже разделён; нет — null. */
    @Synchronized
    fun take(context: Context, id: String, progress: (Float) -> Boolean): List<Pcm>? {
        // Пока ждали, забрать мог и другой: плеер с «Мастерской» просят об одном
        saved(context, id)?.let { return it }
        if (Hub.partsState(id)?.optBoolean("done") != true) return null
        dir(context).listFiles()?.filter { it.name != id && it.name != Studio.session?.track?.id }?.forEach { it.deleteRecursively() }
        File(dir(context), id).mkdirs()
        for (n in 0..3) {
            val part = File(dir(context), "$id/$n.part")
            try {
                Hub.stem(id, n, part) { if (!progress((n + it) / 4)) throw Stopped() }
                if (!part.renameTo(file(context, id, n))) throw IOException(tr("часть не записалась"))
            } finally {
                part.delete()
            }
        }
        return saved(context, id)
    }

    /** Попросить компьютер разделить трек и дождаться. [progress] — доля. */
    suspend fun split(id: String, progress: (Float) -> Unit) {
        var state = Hub.partsStart(id)
        // Делит компьютер минутами, а Wi-Fi моргает — одна неудача не в счёт
        var missed = if (state == null) MISSES else 0
        while (true) {
            when {
                state == null -> if (++missed > MISSES) throw IOException(tr("компьютер не отвечает"))
                state.optBoolean("done") -> return
                state.optString("error").isNotEmpty() -> throw IOException(
                    when (val e = state.optString("error")) {
                        "no-demucs" -> tr("на компьютере не скачан Demucs — он ставится в «Мастерской» или кнопкой «Убрать голос»")
                        else -> e
                    }
                )
                state.optBoolean("cancelled") -> throw Stopped()
            }
            if (state != null) {
                missed = 0
                progress(state.optDouble("progress", 0.0).toFloat())
            }
            delay(700)
            state = Hub.partsState(id)
        }
    }
}

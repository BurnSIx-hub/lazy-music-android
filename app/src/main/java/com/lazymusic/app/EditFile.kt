package com.lazymusic.app

import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Собранный звук «Мастерской» на диске: WAV, 16 бит, стерео, 44,1 кГц. Имя
 * файла — всё, что о нём надо знать, то же, что у ПК (`edits.rs`):
 *
 * `<id>~<ключ рецепта>~<вступление>~<до петли>~<круг>.wav` (в отсчётах)
 *
 * У петли на диске одно вступление и один круг: по кругу их разворачивает
 * [Tape], когда файл читает плеер ([YtDataSource]). Для плеера это длинная
 * запись, поэтому стык точен до отсчёта и без паузы.
 */
object EditFile {

    const val HEAD = 44L
    const val FRAME = 4L

    data class Ready(
        val id: String,
        val key: String,
        /** Где петля начинается впервые. */
        val lead: Long,
        /** Отсюда звук повторяется: вступление и, если нужно, первый круг. */
        val intro: Long,
        /** Длина круга; 0 — без петли. */
        val body: Long
    ) {
        val full: String get() = "$id~$key"
        fun file(dir: File) = File(dir, "$id~$key~$lead~$intro~$body.wav")
    }

    fun parse(name: String): Ready? {
        if (!name.endsWith(".wav")) return null
        val p = name.removeSuffix(".wav").split('~')
        if (p.size != 5) return null
        return Ready(
            p[0], p[1],
            p[2].toLongOrNull() ?: return null, p[3].toLongOrNull() ?: return null, p[4].toLongOrNull() ?: return null
        )
    }

    /** Заголовок WAV на [data] байт звука. */
    fun header(data: Long): ByteArray = ByteBuffer.allocate(HEAD.toInt()).order(ByteOrder.LITTLE_ENDIAN).apply {
        put("RIFF".toByteArray()); putInt((36 + data).toInt()); put("WAVEfmt ".toByteArray())
        putInt(16); putShort(1); putShort(2)
        putInt(Recipe.RATE); putInt(Recipe.RATE * FRAME.toInt()); putShort(FRAME.toShort()); putShort(16)
        put("data".toByteArray()); putInt(data.toInt())
    }.array()

    /**
     * Собрать звук рецепта в папку [dir].
     *
     * @param once петля — один раз, с затуханием в конце: для сохранения
     * @param progress доля готового; вернёт false — бросаем
     * @return null, если бросили
     */
    fun render(
        bufs: List<Pcm>, r: Recipe, id: String, dir: File, once: Boolean = false, progress: (Float) -> Boolean
    ): Ready? {
        val p = Plan.of(r, bufs[0].seconds)
        val loop = p.body > 0 && !once
        // Эхо и сдвиг тона тянутся из круга в круг, а нарастание бывает
        // длиннее вступления: ровно повторяется тогда только второй круг
        val passes = if (loop && (r.echo > 0 || r.shifts || r.fi * Recipe.RATE > p.lead)) 2 else 1
        val total = if (loop) p.lead + p.body * passes else p.frames
        val tail = if (!loop && r.echo > 0) Math.round(EditGraph.TAIL * Recipe.RATE) else 0L
        val want = total + tail
        // Дробные отсчёты по 4 байта и готовые по 2 лежат рядом
        if (dir.usableSpace < want * FRAME * 3 + EditSound.LEAVE) throw IOException(tr("на телефоне мало места"))
        val seam = if (passes == 2) min((EditGraph.SEAM * Recipe.RATE).roundToInt().toLong(), p.body).toInt() else 0

        // Сперва в дробных числах: громче предела ли звук, видно только в конце
        val raw = File(dir, "$id~${r.key}.raw")
        val part = File(dir, "$id~${r.key}.part")
        try {
            val graph = EditGraph(bufs, r, p, once)
            val block = FloatArray(EditGraph.BLOCK * 2)
            val bytes = ByteBuffer.allocate(block.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            // Концы двух кругов — их сведём
            val first = FloatArray(seam * 2)
            val last = FloatArray(seam * 2)
            var peak = 0f
            var done = 0L
            raw.outputStream().use { out ->
                while (done < want) {
                    val n = min(graph.next(block).toLong(), want - done).toInt()
                    if (n == 0) break
                    bytes.clear()
                    for (i in 0 until n * 2) {
                        val v = block[i]
                        peak = max(peak, abs(v))
                        bytes.putFloat(v)
                    }
                    if (seam > 0) for (i in 0 until n) {
                        val a = done + i - (total - p.body - seam)
                        val b = done + i - (total - seam)
                        if (a in 0 until seam) { first[a.toInt() * 2] = block[i * 2]; first[a.toInt() * 2 + 1] = block[i * 2 + 1] }
                        if (b in 0 until seam) { last[b.toInt() * 2] = block[i * 2]; last[b.toInt() * 2 + 1] = block[i * 2 + 1] }
                    }
                    out.write(bytes.array(), 0, n * 8)
                    done += n
                    if (!progress(0.95f * done / want)) return null
                }
            }
            if (done == 0L) throw IOException("пустой звук")
            if (loop && done != want) throw IOException("петля собралась не целиком: $done из $want")
            // Сдвиг тона каждый круг обрабатывает чуть по-своему — сводим и здесь
            for (c in 0 until if (seam > 0) 2 else 0) {
                EditGraph.blend(
                    { i -> if (i >= seam) last[(i - seam) * 2 + c] else first[i * 2 + c] },
                    { i, v -> last[(i - seam) * 2 + c] = v }, seam * 2, seam, seam
                )
            }
            // Громче предела бывают эхо, сдвиг тона и усиленные части — тогда
            // убавляем целиком, без хрипа. Простую обрезку не трогаем
            val gain = if (peak > 0.99f && (r.echo > 0 || r.shifts || r.touchedParts != null)) 0.99f / peak else 1f
            raw.inputStream().use { source ->
                val input = DataInputStream(source)
                part.outputStream().use { out ->
                    out.write(header(done * FRAME))
                    val pcm = ByteBuffer.allocate(EditGraph.BLOCK * FRAME.toInt()).order(ByteOrder.LITTLE_ENDIAN)
                    var at = 0L
                    while (at < done) {
                        val n = min(EditGraph.BLOCK.toLong(), done - at).toInt()
                        input.readFully(bytes.array(), 0, n * 8)
                        pcm.clear()
                        for (i in 0 until n * 2) {
                            val s = at + i / 2 - (total - seam)
                            val v = if (seam > 0 && s in 0 until seam) last[s.toInt() * 2 + i % 2] else bytes.getFloat(i * 4)
                            // Делим при чтении на 32768 — на столько же и умножаем: нетронутое выходит как было
                            pcm.putShort((v * gain * 32768f).roundToInt().coerceIn(-32768, 32767).toShort())
                        }
                        out.write(pcm.array(), 0, n * FRAME.toInt())
                        at += n
                    }
                }
            }
            val ready = if (loop) Ready(id, r.key, p.lead, total - p.body, p.body) else Ready(id, r.key, 0, 0, 0)
            val file = ready.file(dir)
            file.delete()
            if (!part.renameTo(file)) throw IOException("не удалось записать ${file.name}")
            progress(1f)
            return ready
        } finally {
            raw.delete()
            part.delete()
        }
    }
}

/** Развёрнутая петля: сколько в ней байт звука и где на диске байт `off`. */
class Tape(private val intro: Long, private val body: Long) {
    /** До 2³¹ байт: дальше у разборщиков WAV начинаются сюрпризы. */
    val data: Long
        get() {
            val turns = ((Int.MAX_VALUE - EditFile.HEAD) / EditFile.FRAME - intro) / body
            return (intro + body * max(1L, turns)) * EditFile.FRAME
        }

    /** Место на диске и сколько байт оттуда можно взять подряд. */
    fun at(off: Long): Pair<Long, Long> {
        val i = intro * EditFile.FRAME
        val b = body * EditFile.FRAME
        if (off < i + b) return off to i + b - off
        val r = (off - i) % b
        return i + r to b - r
    }
}

package com.lazymusic.app

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Подбор петли: где трек повторяет сам себя, чтобы конец куска сошёлся с
 * началом. То же, что `loop-worker.js` на ПК.
 *
 * Звук режется на кадры, у каждого — отпечаток: ноты (12) и громкость по
 * полосам (16). Похожи отпечатки вокруг двух мест — с одного можно перейти
 * на другое. Потом стык уточняется: сперва удары, затем сама волна.
 */
object LoopFinder {

    class Loop(val la: Double, val lb: Double, val score: Double, val match: Double)

    private const val N = 2048
    private const val LOW = 11025
    private const val CHROMA = 12
    private const val BANDS = 16
    private const val DIM = CHROMA + BANDS

    /** Дольше этого отпечатки берутся реже: сравнений — квадрат от длины. */
    private const val DENSE_SEC = 480.0

    /** Дольше не ищем вовсе: минуты счёта, а петля из часовой записи и так своя. */
    private const val MAX_SEC = 1200.0

    /**
     * @param a и [b] — кусок, в котором искать, секунды
     * @param stop спрашивается по ходу: true — бросить, ответ тогда пустой
     */
    fun find(pcm: Pcm, a: Double, b: Double, stop: () -> Boolean = { false }): List<Loop> {
        val rate = Recipe.RATE
        val end = min(b, a + MAX_SEC)
        // До 11 кГц: средним по четыре отсчёта. Отсчёт — от начала куска
        val base = max(0, floor(a * rate).toInt())
        val k = rate / LOW
        val low = FloatArray(max(0, min(pcm.frames, ceil(end * rate).toInt()) - base) / k)
        for (i in low.indices) {
            var s = 0f
            for (j in 0 until k) s += pcm.get(base + i * k + j, 0) + pcm.get(base + i * k + j, 1)
            low[i] = s / (2 * k)
        }
        val hop = if (end - a > DENSE_SEC) 1024 else 512
        val sec = hop.toDouble() / LOW
        val look = (3.0 / sec).roundToInt() and 1.inv()
        val frames = max(0, (low.size - N) / hop + 1)
        if (frames < look * 2 || stop()) return emptyList()
        val loud = FloatArray(frames)
        val f = features(low, frames, hop, loud)

        val level = loud.copyOf().also { it.sort() }[floor(frames * 0.6).toInt()]
        val half = look / 2
        val minLag = ceil(max(8.0, min(20.0, (end - a) * 0.2)) / sec).toInt()
        class Hit(val at: Int, val lag: Int, val v: Double) { val score = v + 0.04 * lag / frames }
        val lags = (minLag until frames - half).toList()
        // Сдвиги друг от друга не зависят — считаем на всех ядрах
        val hits = java.util.Collections.synchronizedList(ArrayList<Hit>())
        lags.parallelStream().forEach { lag ->
            if (stop()) return@forEach
            val n = frames - lag
            val sim = FloatArray(n)
            for (t in 0 until n) {
                var s = 0f
                var i = t * DIM
                var j = i + lag * DIM
                val e = i + DIM
                while (i < e) { s += f[i] * f[j]; i++; j++ }
                sim[t] = s
            }
            var sum = 0.0
            var best = -1.0
            var at = -1
            for (t in 0 until n) {
                sum += sim[t]
                if (t >= look) sum -= sim[t - look]
                if (t < look - 1) continue
                val c = t - half
                // Тихое вступление и затихший конец похожи друг на друга, но петлёй не станут
                if (loud[c] < level - 9 || loud[c + lag] < level - 9) continue
                val v = sum / look - abs(loud[c] - loud[c + lag]) * 0.01
                if (v > best) { best = v; at = c }
            }
            if (at >= 0) hits += Hit(at, lag, best)
        }
        if (stop()) return emptyList()

        // Длинная петля надоедает позже: при равном сходстве — она
        val out = ArrayList<Hit>()
        for (x in hits.sortedByDescending { it.score }) {
            if (out.any { abs(it.lag - x.lag) * sec < 1.5 }) continue
            out += x
            if (out.size == 8) break
        }
        val mono = { i: Int -> (pcm.get(i, 0) + pcm.get(i, 1)) / 2 }
        return out.map { x ->
            // Середина кадра — место, где он «слышен»
            val la = base + (x.at * hop + N / 2) * k
            val r = refine(mono, pcm.frames, la, la + x.lag * hop * k)
            Loop(la.toDouble() / rate, r.first.toDouble() / rate, x.v, r.second)
        }.sortedByDescending { it.score + 0.05 * it.match + 0.04 * (it.lb - it.la) / (end - a) }
            .filter { it.lb <= b + 0.05 && it.lb > it.la + 1 }
            .take(6)
    }

    private fun features(low: FloatArray, frames: Int, hop: Int, loud: FloatArray): FloatArray {
        val f = FloatArray(frames * DIM)
        val win = FloatArray(N) { (0.5 - 0.5 * cos(2 * PI * it / N)).toFloat() }
        val note = IntArray(N / 2) { -1 }
        val band = IntArray(N / 2)
        for (k in 1 until N / 2) {
            val hz = k.toDouble() * LOW / N
            if (hz > 65 && hz < 2100) note[k] = Math.floorMod(Math.round(12 * log2(hz / 440)).toInt(), 12)
            band[k] = min(BANDS - 1, floor(BANDS * log2(1 + hz / 60) / log2(1 + LOW / 2.0 / 60)).toInt())
        }
        val fft = Fft(N)
        val re = FloatArray(N)
        val im = FloatArray(N)
        for (t in 0 until frames) {
            var e = 0.0
            for (i in 0 until N) {
                val v = low[t * hop + i]
                re[i] = v * win[i]; im[i] = 0f
                e += v * v
            }
            fft.run(re, im)
            val at = t * DIM
            for (k in 1 until N / 2) {
                val p = re[k] * re[k] + im[k] * im[k]
                if (note[k] >= 0) f[at + note[k]] += p
                f[at + CHROMA + band[k]] += p
            }
            for (i in at until at + DIM) f[i] = ln(f[i] + 1e-3f)
            loud[t] = (10 * log10(e / N + 1e-9)).toFloat()
        }
        // Общее для всего трека сравнивать незачем — остаётся то, чем одно
        // место отличается от другого
        for (i in 0 until DIM) {
            var m = 0.0
            for (t in 0 until frames) m += f[t * DIM + i]
            val mean = (m / frames).toFloat()
            for (t in 0 until frames) f[t * DIM + i] -= mean
        }
        // Каждая половина — единичной длины: ноты и тембр весят поровну
        for (t in 0 until frames) for (part in 0..1) {
            val s = t * DIM + if (part == 0) 0 else CHROMA
            val n = if (part == 0) CHROMA else BANDS
            var q = 1e-6
            for (i in s until s + n) q += f[i] * f[i]
            val g = (sqrt(0.5) / sqrt(q)).toFloat()
            for (i in s until s + n) f[i] *= g
        }
        return f
    }

    /** Атаки звука с шагом в 64 отсчёта вокруг места: по ним сводится ритм. */
    private fun attacks(mono: (Int) -> Float, at: Int, half: Int): FloatArray {
        val n = half * 2 / 64
        val e = FloatArray(n)
        for (i in 0 until n) {
            var s = 0f
            val from = at - half + i * 64
            for (k in from until from + 256) { val v = mono(k); s += v * v }
            e[i] = ln(s + 1e-3f)
        }
        for (i in n - 1 downTo 4) e[i] = max(0f, e[i] - e[i - 4])
        e.fill(0f, 0, 4)
        return e
    }

    /** На сколько отсчётов сдвинуть конец круга, чтобы удары легли на удары. */
    private fun beat(mono: (Int) -> Float, la: Int, lb: Int): Int {
        val half = (Recipe.RATE * 1.5).roundToInt()
        val reach = (Recipe.RATE * 0.045 / 64).roundToInt()
        val x = attacks(mono, la, half)
        val y = attacks(mono, lb, half)
        var best = 0f
        var at = 0
        for (d in -reach..reach) {
            var s = 0f
            for (i in reach until x.size - reach) s += x[i] * y[i + d]
            if (s > best) { best = s; at = d }
        }
        return at * 64
    }

    /**
     * Сдвинуть конец круга так, чтобы он сошёлся с началом: сперва удары,
     * потом сама волна, но уже рядом. Искать сразу по волне нельзя: тянущаяся
     * нота совпадает сама с собой через каждый период, и ритм уезжает.
     */
    private fun refine(mono: (Int) -> Float, size: Int, la: Int, lb0: Int): Pair<Int, Double> {
        val lb = lb0 + beat(mono, la, lb0)
        val n = 4096
        val reach = (Recipe.RATE * 0.003).roundToInt()
        if (la < n / 2) return lb to 0.0
        val x = FloatArray(n) { mono(la - n / 2 + it) }
        var xx = 1e-9
        for (v in x) xx += v * v
        fun score(d: Int, step: Int): Double {
            val s = lb + d - n / 2
            if (s < 0 || s + n > size) return -2.0
            var xy = 0.0
            var yy = 1e-9
            var i = 0
            while (i < n) { val y = mono(s + i); xy += x[i] * y; yy += y * y; i += step }
            return xy / sqrt(xx / step * yy)
        }
        var best = -2.0
        var rough = 0
        for (d in -reach..reach step 4) { val v = score(d, 4); if (v > best) { best = v; rough = d } }
        best = -2.0
        var at = rough
        for (d in rough - 6..rough + 6) { val v = score(d, 1); if (v > best) { best = v; at = d } }
        return lb + at to best
    }
}

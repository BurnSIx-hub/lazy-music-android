package com.lazymusic.app

import java.nio.ShortBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Запись, разобранная в отсчёты: 16 бит, стерео, 44,1 кГц, каналы
 * вперемежку. Обычно это отображённый в память файл — трек в кучу
 * приложения не влезает, а часовой не влез бы никуда.
 */
class Pcm(private val data: ShortBuffer) {
    val frames: Int = data.limit() / 2
    val seconds: Double get() = frames.toDouble() / Recipe.RATE
    fun get(i: Int, ch: Int): Float = if (i in 0 until frames) data.get(i * 2 + ch) / 32768f else 0f
}

/** БПФ на месте: размер — степень двойки, таблица поворотов общая. */
class Fft(private val n: Int) {
    private val cosT = FloatArray(n / 2) { cos(2 * PI * it / n).toFloat() }
    private val sinT = FloatArray(n / 2) { sin(2 * PI * it / n).toFloat() }

    /** [inverse] — без деления на n. */
    fun run(re: FloatArray, im: FloatArray, inverse: Boolean = false) {
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) {
                val a = re[i]; re[i] = re[j]; re[j] = a
                val b = im[i]; im[i] = im[j]; im[j] = b
            }
        }
        val sign = if (inverse) 1f else -1f
        var len = 2
        while (len <= n) {
            val half = len / 2
            val step = n / len
            var i = 0
            while (i < n) {
                var t = 0
                for (k in i until i + half) {
                    val wr = cosT[t]
                    val wi = sign * sinT[t]
                    val m = k + half
                    val xr = re[m] * wr - im[m] * wi
                    val xi = re[m] * wi + im[m] * wr
                    re[m] = re[k] - xr; im[m] = im[k] - xi
                    re[k] += xr; im[k] += xi
                    t += step
                }
                i += len
            }
            len = len shl 1
        }
    }
}

/**
 * Звук «Мастерской»: из трека (или его частей) и рецепта — то, что слышно.
 *
 *   запись (скорость, петля) → громкость частей → тон → нарастание и
 *   затухание → эхо → выход
 *
 * Одна и та же цепочка играет вживую, пока трек правят, и собирает готовый
 * файл — что слышно в мастерской, то и сохраняется. Порядок и формулы — как
 * на ПК (`edit-graph.js`), только тон там двигает готовая библиотека, а здесь
 * свой фазовый вокодер ([Shifter]).
 *
 * Отдаёт звук кусками по [BLOCK] кадров. Не для нескольких потоков разом:
 * [recipe] можно менять из другого — подхватится со следующего куска.
 */
class EditGraph(
    private val bufs: List<Pcm>,
    @Volatile var recipe: Recipe,
    private val plan: Plan,
    /** Петля проходит один раз, с затуханием в конце: для сохранения в файл. */
    private val once: Boolean = false,
    /** С какого места исходного трека, секунды. */
    from: Double = plan.a
) {
    companion object {
        const val BLOCK = 2048
        private const val RATE = Recipe.RATE
        /** Стык петли сводится на этом отрезке: щелчка нет, а удар не размывается. */
        const val SEAM = 0.02
        /** Хвост эха, секунды. */
        const val TAIL = 2.6

        /** Сколько чистого звука и сколько эха при ползунке 0…1. */
        private fun dryOf(e: Double) = (1 - 0.35 * e).toFloat()
        private fun wetOf(e: Double) = (1.1 * e).toFloat()

        /**
         * Свести [n] отсчётов перед [end] с теми, что перед [start]: последний
         * станет тем, за которым и шёл [start]. Похожие концы складываются по
         * амплитуде, непохожие — по мощности: иначе громкость на стыке
         * проседает или подскакивает.
         */
        fun blend(get: (Int) -> Float, put: (Int, Float) -> Unit, end: Int, start: Int, n: Int) {
            var xy = 0.0; var xx = 1e-9; var yy = 1e-9
            for (i in 0 until n) {
                val x = get(end - n + i).toDouble(); val y = get(start - n + i).toDouble()
                xy += x * y; xx += x * x; yy += y * y
            }
            val like = max(0.0, xy / sqrt(xx * yy))
            for (i in 0 until n) {
                val w = (i + 1.0) / n
                val v = 1 - w
                put(end - n + i, ((get(end - n + i) * v + get(start - n + i) * w) / sqrt(v * v + w * w + 2 * like * v * w)).toFloat())
            }
        }
    }

    private val looped = plan.body > 0 && !once
    private val aF = plan.a * RATE
    private val bF = plan.b * RATE
    private val laF = plan.la * RATE
    private val lbF = plan.lb * RATE
    private val turn = lbF - laF
    private val la = laF.roundToInt()
    private val lb = min(bufs[0].frames, lbF.roundToInt())

    /** Подготовленные стыки: [часть][канал], последние [seamN] отсчётов круга. */
    private val seamN: Int
    private val seams: Array<Array<FloatArray>>

    init {
        if (!looped) {
            seamN = 0
            seams = emptyArray()
        } else {
            val n = minOf((SEAM * RATE).roundToInt(), la, lb - la)
            // Петля с самого начала записи: подмешать нечего — гасим за 5 мс
            seamN = if (n > 32) n else min(220, lb - la)
            seams = Array(bufs.size) { b ->
                Array(2) { ch ->
                    val out = FloatArray(seamN) { bufs[b].get(lb - seamN + it, ch) }
                    if (n > 32) {
                        blend(
                            { i -> if (i >= lb - seamN) out[i - (lb - seamN)] else bufs[b].get(i, ch) },
                            { i, v -> out[i - (lb - seamN)] = v }, lb, la, n
                        )
                    } else for (i in 0 until seamN) out[seamN - 1 - i] *= i.toFloat() / seamN
                    out
                }
            }
        }
    }

    /** Место в исходном треке без сворачивания петли, в отсчётах: круг за кругом растёт. */
    private var at = if (from >= plan.a && from < plan.b) from * RATE else aF

    init {
        // Целые отсчёты при обычной скорости — звук тогда берётся как есть
        if (Recipe.near(recipe.speed, 1.0)) at = Math.round(at).toDouble()
    }

    /** Сколько готового звука позади: по нему нарастание и затухание. */
    private var done = Math.round((at - aF) / recipe.speed)
    private val gains = FloatArray(bufs.size) { gainOf(recipe, it) }
    private var dry = dryOf(recipe.echo)
    private var wet = wetOf(recipe.echo)
    private var hall: Hall? = null
    private var shifter: Shifter? = null
    private var tailLeft = 0L
    /** Длина звука в отсчётах и скорость, при которой она посчитана. */
    private var total = plan.frames
    private var speed = recipe.speed
    private var ended = false

    private fun gainOf(r: Recipe, i: Int) = if (bufs.size > 1) (r.parts?.getOrNull(i) ?: 1.0).toFloat() else 1f

    /** Отсчёт записи с учётом стыка; `i` может уходить за конец круга. */
    private fun sample(b: Int, i0: Int, ch: Int): Float {
        var i = i0
        if (looped) {
            if (i >= lb) i = la + (i - lb) % max(1, lb - la)
            val s = i - (lb - seamN)
            if (s >= 0) return seams[b][ch][s]
        }
        return bufs[b].get(i, ch)
    }

    /** Место без сворачивания → место в записи. */
    private fun folded(u: Double) = if (looped && u >= lbF) laF + (u - lbF) % turn else u

    private var sinc = Sinc(1.0)
    private var l = 0f
    private var r = 0f

    /** Отсчёт в дробном месте [u]: смесь частей, в [l] и [r]. */
    private fun read(u: Double) {
        l = 0f; r = 0f
        if (u < aF - 0.5 || (!looped && u >= bF)) return
        val x = folded(u)
        val i = floor(x).toInt()
        val frac = x - i
        val exact = frac < 1e-6 && sinc.plain
        for (b in bufs.indices) {
            val g = gains[b]
            if (g == 0f) continue
            if (exact) {
                l += g * sample(b, i, 0)
                r += g * sample(b, i, 1)
                continue
            }
            val p = frac * Sinc.PHASES
            val row = p.toInt()
            val mix = (p - row).toFloat()
            var o = row * Sinc.TAPS
            var sl = 0f; var sr = 0f
            for (k in 0 until Sinc.TAPS) {
                val c = sinc.table[o] + (sinc.table[o + Sinc.TAPS] - sinc.table[o]) * mix
                val n = i - Sinc.TAPS / 2 + 1 + k
                sl += c * sample(b, n, 0)
                sr += c * sample(b, n, 1)
                o++
            }
            l += g * sl
            r += g * sr
        }
    }

    /** Где сейчас начало следующего куска — в исходном треке, секунды. */
    fun place(): Double = min(folded(at), bF) / RATE

    /**
     * Следующий кусок: [BLOCK] кадров вперемежку в [out].
     * @return сколько кадров годны; 0 — звук кончился (у петли не бывает)
     */
    fun next(out: FloatArray): Int {
        if (ended) return 0
        val rec = recipe
        val pace = if (rec.pitch == 0.0) 1.0 else 2.0.pow(rec.pitch / 12)
        val need = if (rec.shifts) pace else rec.speed
        if (!sinc.fits(need)) sinc = Sinc(need)
        if (rec.speed != speed) {
            // Скорость крутят на ходу: место то же, а счёт времени — новый
            speed = rec.speed
            total = max(1L, Math.round((bF - aF) / speed))
            if (!looped) done = Math.round((at - aF) / speed)
        }
        var n = BLOCK
        if (!looped) {
            val left = total - done
            if (left <= 0) {
                if (rec.echo <= 0) { ended = true; return 0 }
                if (tailLeft == 0L) tailLeft = Math.round(TAIL * RATE)
            } else if (left < BLOCK && rec.echo <= 0) n = left.toInt()
        }

        // Громкость частей меняется плавно, без щелчка
        if (rec.shifts) {
            settle(rec)
            val s = shifter ?: Shifter().also { shifter = it }
            s.block(out, rec.speed, pace)
        } else {
            shifter = null
            val target = FloatArray(gains.size) { gainOf(rec, it) }
            val start = gains.copyOf()
            for (i in 0 until BLOCK) {
                if (i and 63 == 0) for (g in gains.indices) gains[g] = start[g] + (target[g] - start[g]) * min(1f, (i + 64f) / BLOCK)
                read(at + i * rec.speed)
                out[i * 2] = l
                out[i * 2 + 1] = r
            }
        }
        at += BLOCK * rec.speed
        // Без этого у долгой петли копилась бы потеря точности
        if (looped && at >= lbF + turn && shifter == null) at -= turn * floor((at - lbF) / turn)

        // Нарастание и затухание; у петли конца нет — нет и затухания
        val len = total.toDouble() / RATE
        val fi = min(rec.fi, len)
        val fo = if (plan.body == 0L || once) min(rec.fo, len - fi) else 0.0
        if (done < (fi * RATE).toLong() || fo > 0 || !looped) for (i in 0 until BLOCK) {
            val x = (done + i).toDouble() / RATE
            var g = 1.0
            if (fi > 0 && x < fi) g = x / fi
            if (fo > 0) g = min(g, (len - x) / fo)
            if (!looped && done + i >= total) g = 0.0
            if (g < 1) {
                val v = max(0.0, g).toFloat()
                out[i * 2] *= v
                out[i * 2 + 1] *= v
            }
        }
        done += BLOCK

        // Эхо; без него свёртку не считаем вовсе
        val d1 = dryOf(rec.echo)
        val w1 = wetOf(rec.echo)
        if (rec.echo > 0 || wet > 0f) {
            val h = hall ?: Hall().also { hall = it }
            val e = h.block(out)
            for (i in 0 until BLOCK) {
                val k = (i + 1f) / BLOCK
                val d = dry + (d1 - dry) * k
                val w = wet + (w1 - wet) * k
                out[i * 2] = out[i * 2] * d + e[i * 2] * w
                out[i * 2 + 1] = out[i * 2 + 1] * d + e[i * 2 + 1] * w
            }
            if (rec.echo <= 0) hall = null
        }
        dry = d1; wet = w1

        if (tailLeft > 0) {
            n = min(BLOCK.toLong(), tailLeft).toInt()
            tailLeft -= n
            if (tailLeft <= 0) ended = true
        }
        return n
    }

    private fun settle(rec: Recipe) {
        for (g in gains.indices) {
            val to = gainOf(rec, g)
            gains[g] = if (abs(to - gains[g]) < 0.002f) to else gains[g] + (to - gains[g]) * 0.7f
        }
    }

    /**
     * Сдвиг тона: фазовый вокодер с привязкой фаз к пикам.
     *
     * Каждые [HOP] отсчётов берутся два окна записи, прочитанной с шагом
     * `pace` (это и есть новый тон): вокруг нужного места и на [HOP] раньше.
     * Насколько фаза пика ушла между ними — на столько её и двигаем от
     * прошлого выданного окна; соседние с пиком частоты поворачиваются
     * вместе с ним, а оба канала — одинаково, и стерео не плывёт. Когда
     * тон не меняется, поворот нулевой, и звук выходит как был.
     *
     * Окна стоят точно вокруг своего места, поэтому задержки цепочка не даёт.
     */
    private inner class Shifter {
        private val n = 4096
        private val hop = 1024
        private val bins = n / 2
        private val fft = Fft(n)
        private val win = FloatArray(n) { (0.5 - 0.5 * cos(2 * PI * it / n)).toFloat() }
        private val re = FloatArray(n)
        private val im = FloatArray(n)
        private val pr = FloatArray(n)
        private val pi = FloatArray(n)
        /** Прошлое выданное окно — от него отсчитываются фазы. */
        private val yr = FloatArray(n)
        private val yi = FloatArray(n)
        private val power = FloatArray(bins + 1)
        private val ola = FloatArray((n + hop) * 2)
        private var fresh = true

        // Запись, прочитанная с шагом `pace`. Окна перекрываются, и каждый
        // отсчёт нужен им раз по восемь, а чтение между отсчётами дорогое —
        // поэтому последние помним. Окна для этого стоят на целом шаге:
        // сдвиг в пол-шага всё равно уходит в поворот фаз
        private val mask = 8191
        private val seenL = FloatArray(mask + 1)
        private val seenR = FloatArray(mask + 1)
        private val seenAt = LongArray(mask + 1) { Long.MIN_VALUE }
        private var seenPace = 0.0
        private val seenGains = FloatArray(gains.size)

        private fun window(from: Long, pace: Double, a: FloatArray, b: FloatArray) {
            for (i in 0 until n) {
                val k = from + i
                val m = (k and mask.toLong()).toInt()
                if (seenAt[m] != k) {
                    read(k * pace)
                    seenL[m] = l; seenR[m] = r; seenAt[m] = k
                }
                a[i] = seenL[m] * win[i]
                b[i] = seenR[m] * win[i]
            }
            fft.run(a, b)
        }

        private fun step(place: Double, pace: Double) {
            if (pace != seenPace || !gains.contentEquals(seenGains)) {
                seenAt.fill(Long.MIN_VALUE)
                seenPace = pace
                gains.copyInto(seenGains)
            }
            val from = Math.round(place / pace) - n / 2
            window(from, pace, re, im)
            if (!fresh) {
                window(from - hop, pace, pr, pi)
                turn()
            }
            fresh = false
            System.arraycopy(re, 0, yr, 0, n)
            System.arraycopy(im, 0, yi, 0, n)
            fft.run(re, im, inverse = true)
            // Окно Ханна дважды при перекрытии в четыре раза даёт в сумме 1,5
            val k = 1f / (n * 1.5f)
            for (i in 0 until n) {
                ola[i * 2] += re[i] * win[i] * k
                ola[i * 2 + 1] += im[i] * win[i] * k
            }
        }

        /** Повернуть спектр к фазам прошлого окна, область за областью. */
        private fun turn() {
            for (k in 0..bins) {
                val m = (n - k) and (n - 1)
                power[k] = re[k] * re[k] + im[k] * im[k] + re[m] * re[m] + im[m] * im[m]
            }
            var from = 0
            var peak = nextPeak(0)
            while (true) {
                val next = if (peak < 0) -1 else nextPeak(peak + 1)
                // Граница областей — самое тихое место между пиками
                var to = bins
                if (next >= 0) {
                    to = peak
                    for (k in peak..next) if (power[k] < power[to]) to = k
                }
                rotate(from, to, if (peak < 0) from else peak)
                if (next < 0) break
                from = to + 1
                peak = next
            }
        }

        private fun nextPeak(from: Int): Int {
            for (k in max(2, from)..bins - 2) {
                val v = power[k]
                if (v > power[k - 1] && v > power[k - 2] && v >= power[k + 1] && v >= power[k + 2]) return k
            }
            return -1
        }

        private fun rotate(from: Int, to: Int, peak: Int) {
            var cr = 0.0; var ci = 0.0
            for (k in max(0, peak - 1)..min(bins, peak + 1)) {
                val m = (n - k) and (n - 1)
                cr += yr[k] * pr[k] + yi[k] * pi[k] + yr[m] * pr[m] + yi[m] * pi[m]
                ci += yi[k] * pr[k] - yr[k] * pi[k] - (yi[m] * pr[m] - yr[m] * pi[m])
            }
            val q = sqrt(cr * cr + ci * ci)
            if (q < 1e-12) return
            val c = (cr / q).toFloat()
            val s = (ci / q).toFloat()
            for (k in from..to) {
                val m = (n - k) and (n - 1)
                val x = re[k]; val y = im[k]
                if (k == m) {
                    // Нулевая и крайняя частоты: у них поворота нет, только знак
                    if (c < 0) { re[k] = -x; im[k] = -y }
                    continue
                }
                re[k] = x * c - y * s; im[k] = x * s + y * c
                val u = re[m]; val v = im[m]
                re[m] = u * c + v * s; im[m] = v * c - u * s
            }
        }

        private fun shiftOut() {
            System.arraycopy(ola, hop * 2, ola, 0, ola.size - hop * 2)
            ola.fill(0f, ola.size - hop * 2, ola.size)
        }

        fun block(out: FloatArray, speed: Double, pace: Double) {
            if (fresh) {
                // Окна, что накрывают начало: их центры — до него и сразу после
                for (j in -(n / hop) / 2 + 1 until (n / hop) / 2) {
                    step(at + j * hop * speed, pace)
                    shiftOut()
                }
            }
            for (h in 0 until BLOCK / hop) {
                step(at + (n / 2 + h * hop) * speed, pace)
                System.arraycopy(ola, 0, out, h * hop * 2, hop * 2)
                shiftOut()
            }
        }
    }
}

/**
 * Чтение записи в дробных местах. Обычная прямая между отсчётами глушит
 * верха и подмешивает призвуки; здесь — окно Кайзера на 32 отсчёта.
 * Быстрее записи ([ratio] > 1) — верх, который не поместится, срезается.
 */
class Sinc(private val ratio: Double) {
    companion object {
        const val TAPS = 32
        const val PHASES = 256
    }

    /** Полоса полная: целые места можно брать без счёта. */
    val plain = ratio <= 1.0 + 1e-9
    fun fits(r: Double) = if (plain) r <= 1.0 + 1e-9 else abs(r - ratio) < 1e-6

    val table = FloatArray((PHASES + 1) * TAPS)

    init {
        val cut = if (plain) 1.0 else 1 / ratio
        val beta = 8.0
        fun i0(x: Double): Double {
            var s = 1.0; var t = 1.0; var k = 1
            while (t > 1e-10 * s) { t *= (x / 2 / k) * (x / 2 / k); s += t; k++ }
            return s
        }
        val norm = i0(beta)
        for (p in 0..PHASES) {
            var sum = 0.0
            val row = DoubleArray(TAPS) { k ->
                val x = k - TAPS / 2 + 1 - p.toDouble() / PHASES
                val w = 2 * x / TAPS
                val kaiser = if (abs(w) >= 1) 0.0 else i0(beta * sqrt(1 - w * w)) / norm
                val v = PI * x * cut
                ((if (abs(v) < 1e-9) 1.0 else sin(v) / v) * cut * kaiser).also { sum += it }
            }
            for (k in 0 until TAPS) table[p * TAPS + k] = (row[k] / sum).toFloat()
        }
    }
}

/**
 * Эхо: свёртка с откликом зала — затухающим шумом, глуше к концу. Отклик
 * тот же, что на ПК, до отсчёта: и генератор, и громкость, к которой его
 * приводит Web Audio.
 */
class Hall {
    private val b = EditGraph.BLOCK
    private val n = b * 2
    private val fft = Fft(n)

    private class Spec(size: Int) { val re = FloatArray(size); val im = FloatArray(size) }

    companion object {
        /** Отклик зала: [канал][отсчёт], громкость уже приведена. */
        val impulse: Array<FloatArray> by lazy {
            val n = (EditGraph.TAIL * Recipe.RATE).roundToInt()
            var seed = 1L
            fun rnd(): Double { seed = seed * 48271 % 2147483647; return seed / 2147483647.0 * 2 - 1 }
            val out = Array(2) {
                var low = 0.0
                FloatArray(n) { i ->
                    val t = i.toDouble() / n
                    low += (0.55 - 0.45 * t) * (rnd() - low)
                    (low * exp(-6.2 * t) * min(1.0, i / 400.0)).toFloat()
                }
            }
            // ConvolverNode.normalize из спецификации Web Audio
            var power = 0.0
            for (c in out) for (v in c) power += v.toDouble() * v
            power = max(0.000125, sqrt(power / (2.0 * n)))
            val k = (0.00125 / power).toFloat()
            for (c in out) for (i in c.indices) c[i] *= k
            out
        }
    }

    /** Отклик по кускам: [канал][кусок]. */
    private val ir: Array<Array<Spec>> = Array(2) { ch ->
        val src = impulse[ch]
        Array((src.size + b - 1) / b) { p ->
            Spec(n).also { s ->
                for (i in 0 until b) s.re[i] = src.getOrElse(p * b + i) { 0f }
                fft.run(s.re, s.im)
            }
        }
    }
    private val parts = ir[0].size

    /** Спектры последних кусков входа, каналы вместе: левый — действительная часть, правый — мнимая. */
    private val past = Array(parts) { Spec(n) }
    private var head = 0
    private val last = FloatArray(b * 2)
    private val out = FloatArray(b * 2)
    private val sr = FloatArray(n)
    private val si = FloatArray(n)

    fun block(x: FloatArray): FloatArray {
        head = (head + parts - 1) % parts
        val s = past[head]
        for (i in 0 until b) {
            s.re[i] = last[i * 2]; s.im[i] = last[i * 2 + 1]
            s.re[b + i] = x[i * 2]; s.im[b + i] = x[i * 2 + 1]
        }
        System.arraycopy(x, 0, last, 0, b * 2)
        fft.run(s.re, s.im)
        sr.fill(0f); si.fill(0f)
        for (p in 0 until parts) {
            val z = past[(head + p) % parts]
            val hl = ir[0][p]; val hr = ir[1][p]
            for (k in 0 until n) {
                val m = (n - k) and (n - 1)
                // Разделить каналы, умножить каждый на свой отклик, сложить обратно
                val lr = (z.re[k] + z.re[m]) * 0.5f; val li = (z.im[k] - z.im[m]) * 0.5f
                val rr = (z.im[k] + z.im[m]) * 0.5f; val ri = (z.re[m] - z.re[k]) * 0.5f
                val ar = lr * hl.re[k] - li * hl.im[k]; val ai = lr * hl.im[k] + li * hl.re[k]
                val br = rr * hr.re[k] - ri * hr.im[k]; val bi = rr * hr.im[k] + ri * hr.re[k]
                sr[k] += ar - bi
                si[k] += ai + br
            }
        }
        fft.run(sr, si, inverse = true)
        val k = 1f / n
        for (i in 0 until b) {
            out[i * 2] = sr[b + i] * k
            out[i * 2 + 1] = si[b + i] * k
        }
        return out
    }
}

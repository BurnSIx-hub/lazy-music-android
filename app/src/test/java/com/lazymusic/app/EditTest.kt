package com.lazymusic.app

import org.json.JSONArray
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ShortBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/** «Мастерская»: рецепт и сборка звука — те же, что на ПК. */
class EditTest {

    private val rate = Recipe.RATE

    private fun pcm(sec: Double, f: (Int) -> Pair<Double, Double>): Pcm {
        val n = (sec * rate).toInt()
        val a = ShortArray(n * 2)
        for (i in 0 until n) {
            val (l, r) = f(i)
            a[i * 2] = Math.round(l * 32767).toInt().coerceIn(-32768, 32767).toShort()
            a[i * 2 + 1] = Math.round(r * 32767).toInt().coerceIn(-32768, 32767).toShort()
        }
        return Pcm(ShortBuffer.wrap(a))
    }

    private fun tone(hz: Double, sec: Double = 6.0, amp: Double = 0.5) =
        pcm(sec) { i -> (amp * sin(2 * PI * hz * i / rate)).let { it to it * 0.5 } }

    /** Всё, что отдаёт цепочка, не больше [limit] кадров; вперемежку. */
    private fun run(g: EditGraph, limit: Int = Int.MAX_VALUE): FloatArray {
        val out = ArrayList<FloatArray>()
        var got = 0
        val b = FloatArray(EditGraph.BLOCK * 2)
        while (got < limit) {
            val n = g.next(b)
            if (n == 0) break
            out += b.copyOf(n * 2)
            got += n
        }
        val all = FloatArray(got * 2)
        var at = 0
        for (x in out) { x.copyInto(all, at); at += x.size }
        return all
    }

    private fun graph(p: Pcm, r: Recipe, once: Boolean = false) = EditGraph(listOf(p), r, Plan.of(r, p.seconds), once)

    /** Сила частоты в левом канале на отрезке. */
    private fun level(x: FloatArray, hz: Double, from: Int, n: Int, ch: Int = 0): Double {
        var re = 0.0; var im = 0.0; var w = 0.0
        for (i in 0 until n) {
            val h = 0.5 - 0.5 * kotlin.math.cos(2 * PI * i / n)
            val v = x[(from + i) * 2 + ch] * h
            re += v * kotlin.math.cos(2 * PI * hz * i / rate); im += v * sin(2 * PI * hz * i / rate); w += h
        }
        return 2 * sqrt(re * re + im * im) / w
    }

    // ── Рецепт ───────────────────────────────────────────────────────────────

    /** Эталон снят с кода ПК: ключ, план и «пусто» обязаны совпасть до знака. */
    @Test
    fun sameAsDesktop() {
        val list = JSONArray(javaClass.getResource("/edit-recipes.json")!!.readText())
        assertTrue(list.length() > 10)
        for (i in 0 until list.length()) {
            val o = list.getJSONObject(i)
            val r = Recipe.of(o.getJSONObject("r"))
            assertEquals("ключ $i", o.getString("key"), r.key)
            assertEquals("пустой $i", o.getBoolean("blank"), r.blank)
            assertEquals("сдвиг $i", o.getDouble("shift"), r.shift, 1e-9)
            val p = o.getJSONObject("p")
            val q = Plan.of(r, 200.5)
            assertEquals("a $i", p.getDouble("a"), q.a, 1e-9)
            assertEquals("b $i", p.getDouble("b"), q.b, 1e-9)
            assertEquals(p.getLong("body"), q.body)
            assertEquals(p.getLong("lead"), q.lead)
            assertEquals(p.getLong("frames"), q.frames)
            // Через сеть и файл рецепт проходит без потерь
            assertEquals(r.key, Recipe.of(org.json.JSONObject(r.json().toString())).key)
        }
    }

    @Test
    fun badRecipeIsTamed() {
        val r = Recipe.of(org.json.JSONObject("""{"a":-5,"speed":0,"pitch":999,"echo":"x","parts":[1,2],"b":null}"""))
        assertEquals(0.0, r.a, 0.0)
        assertEquals(0.25, r.speed, 0.0)
        assertEquals(24.0, r.pitch, 0.0)
        assertEquals(null, r.parts)
    }

    // ── Сборка ───────────────────────────────────────────────────────────────

    /** Обрезка при обычной скорости — ровно те же отсчёты. */
    @Test
    fun trimIsExact() {
        val rnd = Random(1)
        val src = pcm(3.0) { rnd.nextDouble(-0.9, 0.9) to rnd.nextDouble(-0.9, 0.9) }
        val r = Recipe(a = 1.0, b = 2.5)
        val out = run(graph(src, r))
        assertEquals(Plan.of(r, src.seconds).frames, out.size / 2L)
        for (i in 0 until out.size / 2) for (c in 0..1) assertEquals(src.get(rate + i, c), out[i * 2 + c], 0f)
    }

    /** Петля: круг за кругом одно и то же, стык без скачка. */
    @Test
    fun loopRepeats() {
        val src = tone(441.0)
        val r = Recipe(a = 0.5, loop = true, la = 1.0, lb = 2.013)
        val p = Plan.of(r, src.seconds)
        val out = run(graph(src, r), (p.lead + p.body * 3).toInt())
        val lead = p.lead.toInt(); val body = p.body.toInt()
        for (i in 0 until body) assertEquals(out[(lead + i) * 2], out[(lead + body + i) * 2], 1e-6f)
        var jump = 0f
        for (i in 1 until lead + body * 2) jump = max(jump, abs(out[i * 2] - out[i * 2 - 2]))
        // У самой синусоиды шаг не больше 0.0314
        assertTrue("скачок $jump", jump < 0.05f)
    }

    /** Скорость с возвращённым тоном: длина другая, нота та же. */
    @Test
    fun tempoKeepsPitch() {
        for ((speed, pitch) in listOf(0.7 to 0.0, 1.3 to 0.0, 1.0 to 4.0, 1.25 to -5.0)) {
            val hz = 523.25
            val r = Recipe(speed = speed, pitch = pitch)
            val out = run(graph(tone(hz), r))
            assertEquals(6.0 / speed * rate, out.size / 2.0, 2.0)
            val want = hz * 2.0.pow(pitch / 12)
            val from = out.size / 4 - 16384
            val good = level(out, want, from, 32768)
            assertEquals("скорость $speed тон $pitch: громкость", 0.5, good, 0.03)
            // Второй канал не поплыл
            assertEquals(0.25, level(out, want, from, 32768, 1), 0.015)
            // Нет дрожания: по соседству тихо
            for (d in listOf(-25.0, 25.0, 60.0)) {
                val db = 20 * log10(level(out, want + d, from, 32768) / good)
                assertTrue("скорость $speed тон $pitch: призвук $d Гц $db дБ", db < -45)
            }
        }
    }

    /** Звук стоит там же, где стоял бы без сдвига тона: удар в том же месте. */
    @Test
    fun shiftHasNoDelay() {
        val hit = 2 * rate
        val src = pcm(4.0) { i -> (if (i in hit until hit + 60) 0.8 else 0.0).let { it to it } }
        for (r in listOf(Recipe(pitch = 3.0), Recipe(speed = 0.8), Recipe(speed = 1.25, pitch = 2.0))) {
            val out = run(graph(src, r))
            var best = 0f; var at = 0
            for (i in 0 until out.size / 2) if (abs(out[i * 2]) > best) { best = abs(out[i * 2]); at = i }
            assertEquals(hit / r.speed, at.toDouble(), 700.0)
        }
    }

    /** Как у пластинки: тон едет за скоростью. */
    @Test
    fun tapeMovesPitch() {
        val out = run(graph(tone(400.0), Recipe(speed = 0.85, tape = true)))
        assertEquals(0.5, level(out, 340.0, out.size / 4, 32768), 0.01)
    }

    /** Ускорение не заворачивает верха вниз: 20 кГц при 1.5× просто пропадает. */
    @Test
    fun noAliasing() {
        val out = run(graph(tone(20_000.0), Recipe(speed = 1.5, tape = true)))
        // Завернулось бы на 44100 − 30000
        assertTrue(level(out, 14_100.0, out.size / 4, 32768) < 0.002)
    }

    /** Нарастание и затухание; у петли затухания нет. */
    @Test
    fun fades() {
        val src = pcm(4.0) { 0.5 to 0.5 }
        val out = run(graph(src, Recipe(fi = 1.0, fo = 2.0)))
        assertEquals(0f, out[0], 1e-4f)
        assertEquals(0.25f, out[rate], 1e-2f)
        assertEquals(0.5f, out[rate * 3], 1e-2f)
        assertEquals(0.25f, out[rate * 6], 1e-2f)
        assertTrue(abs(out[out.size - 2]) < 1e-3f)
        val loop = run(graph(src, Recipe(fo = 2.0, loop = true)), rate * 8)
        assertEquals(0.5f, loop[(rate * 3.5).toInt() * 2], 1e-2f)
    }

    /** Эхо — обычная свёртка с откликом зала, только посчитанная быстро. */
    @Test
    fun echoIsConvolution() {
        val rnd = Random(2)
        val n = 6000
        val x = FloatArray(n * 2) { rnd.nextFloat() - 0.5f }
        val hall = Hall()
        val got = FloatArray(3 * EditGraph.BLOCK * 2)
        for (b in 0 until 3) {
            val part = FloatArray(EditGraph.BLOCK * 2) { x.getOrElse(b * EditGraph.BLOCK * 2 + it) { 0f } }
            hall.block(part).copyInto(got, b * EditGraph.BLOCK * 2)
        }
        val h = Hall.impulse
        for (t in listOf(0, 1, 700, 2047, 2048, 4500, 5999)) for (c in 0..1) {
            var s = 0.0
            for (k in 0..t) s += x[k * 2 + c].toDouble() * h[c][t - k]
            assertEquals("$t", s, got[t * 2 + c].toDouble(), 2e-5)
        }
    }

    /** Эхо договаривает и после конца трека, а без него конец — ровно конец. */
    @Test
    fun echoTail() {
        val src = tone(300.0, 2.0)
        val r = Recipe(echo = 0.5)
        val out = run(graph(src, r))
        assertEquals(Plan.of(r, src.seconds).frames + (2.6 * rate), out.size / 2.0, EditGraph.BLOCK * 1.0)
        assertTrue((0 until 2000).any { abs(out[(2 * rate + 2000 + it) * 2]) > 1e-3 })
    }

    /** Части складываются с нужной громкостью. */
    @Test
    fun parts() {
        val four = listOf(200.0, 500.0, 900.0, 1500.0).map { tone(it, 3.0, 0.2) }
        val r = Recipe(parts = listOf(1.0, 0.0, 0.5, 1.5))
        val out = run(EditGraph(four, r, Plan.of(r, 3.0)))
        val l = listOf(200.0, 500.0, 900.0, 1500.0).map { level(out, it, rate, 32768) }
        assertArrayEquals(doubleArrayOf(0.2, 0.0, 0.1, 0.3), l.toDoubleArray(), 0.003)
    }

    // ── Готовый файл ─────────────────────────────────────────────────────────

    @Test
    fun tapeRepeatsExactly() {
        val t = Tape(3, 5)
        val heard = ArrayList<Long>()
        var off = 0L
        while (heard.size < 23) {
            val (at, run) = t.at(off)
            assertTrue(run > 0 && at + run <= 8 * 4)
            for (f in 0 until run / 4) heard += at / 4 + f
            off += run
        }
        assertEquals(listOf<Long>(0, 1, 2, 3, 4, 5, 6, 7, 3, 4, 5, 6, 7, 3, 4, 5, 6, 7, 3, 4, 5, 6, 7), heard.take(23))
        assertEquals((3L + 2) * 4 to 3L * 4, t.at((3L + 5 * 1000 + 2) * 4))
        assertTrue(t.data < Int.MAX_VALUE && (t.data / 4 - 3) % 5 == 0L)
    }

    /** Собранная петля с эхом и сдвигом тона повторяется без скачка на стыке. */
    @Test
    fun renderedLoopIsSeamless() {
        val src = tone(330.0)
        val r = Recipe(loop = true, la = 1.0, lb = 3.0, speed = 0.9, echo = 0.4)
        val dir = java.io.File(System.getProperty("java.io.tmpdir"), "lazy-edit-test-${System.nanoTime()}").apply { mkdirs() }
        try {
            val ready = EditFile.render(listOf(src), r, "dQw4w9WgXcQ", dir) { true }!!
            assertEquals(ready, EditFile.parse(ready.file(dir).name))
            assertEquals(r.key, ready.key)
            assertTrue(ready.intro >= ready.lead + ready.body)
            val bytes = ready.file(dir).readBytes()
            assertEquals(44 + (ready.intro + ready.body) * 4, bytes.size.toLong())
            val s = java.nio.ByteBuffer.wrap(bytes, 44, bytes.size - 44).slice().order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            fun at(i: Long): Int { val k = if (i < ready.intro + ready.body) i else ready.intro + (i - ready.intro) % ready.body; return s.get((k * 2).toInt()).toInt() }
            var usual = 0; var seam = 0
            for (i in ready.intro + 1 until ready.intro + 20_000) usual = max(usual, abs(at(i) - at(i - 1)))
            val end = ready.intro + ready.body
            for (i in end - 1000 until end + 1000) seam = max(seam, abs(at(i) - at(i - 1)))
            assertTrue("на стыке $seam, обычно $usual", seam < usual * 1.3)
        } finally {
            dir.deleteRecursively()
        }
    }

    // ── Время и сводка ───────────────────────────────────────────────────────

    /** Показанное время: петля не выходит за круг, место в треке — верное. */
    @Test
    fun shownTime() {
        val r = Recipe(a = 10.0, loop = true, la = 20.0, lb = 50.0, speed = 2.0, dur = 200.0)
        val p = Plan.of(r, 200.0)
        val t = EditTime(r, EditFile.Ready("x", r.key, p.lead, p.lead, p.body))
        assertEquals(20_000, t.length)
        assertEquals(19_999, t.shown(19_999))
        assertEquals(5_000, t.shown(20_000))
        assertEquals(6_000, t.shown(20_000 + 15_000 * 7 + 1_000))
        assertEquals(20_000, t.turnEnd(3_000))
        assertEquals(35_000, t.turnEnd(20_001))
        assertEquals(20_000, t.toSource(5_000))
        assertEquals(5_000L, t.fromSource(20_000))
        assertEquals(null, t.fromSource(9_000))
        assertEquals(null, t.fromSource(60_000))
        val cut = Recipe(a = 10.0, b = 40.0, dur = 200.0)
        val c = EditTime(cut, EditFile.Ready("x", cut.key, 0, 0, 0))
        assertEquals(30_000, c.length)
        assertEquals(12_345, c.shown(12_345))
    }

    /** Правки телефона и компьютера: главнее последняя, убранное не воскресает. */
    @Test
    fun voiceless() {
        fun r(vararg v: Double) = Recipe(parts = v.toList())
        assertTrue(r(1.0, 1.0, 1.0, 0.0).run { voiceless && instrumental })
        // Ещё и обрезан — голоса нет, но это уже правка, а не минусовка
        assertTrue(r(1.0, 1.0, 1.0, 0.0).copy(a = 2.0).run { voiceless && !instrumental })
        assertTrue(listOf(Recipe(), r(1.0, 1.0, 1.0, 1.0), r(1.0, 1.0, 1.0, 0.5), r(0.5, 1.0, 1.0, 0.0), r(0.0, 1.0, 1.0, 1.0))
            .none { it.voiceless || it.instrumental })
    }

    @Test
    fun mergeEdits() {
        fun id(c: Char) = "$c".repeat(11)
        fun r(speed: Double, at: Long) = Recipe(speed = speed, at = at)
        val phone = EditSet(mapOf(id('a') to r(1.1, 5), id('b') to r(1.2, 5), id('c') to r(1.3, 5)), mapOf(id('d') to 7L))
        val pc = EditSet(mapOf(id('a') to r(0.9, 9), id('b') to r(0.8, 1), id('d') to r(0.7, 6), id('e') to r(0.6, 0)), mapOf(id('c') to 6L))
        for (m in listOf(phone.merge(pc), pc.merge(phone))) {
            assertEquals(setOf(id('a'), id('b'), id('e')), m.items.keys)
            assertEquals(0.9, m.items[id('a')]!!.speed, 0.0)
            assertEquals(1.2, m.items[id('b')]!!.speed, 0.0)
            assertEquals(mapOf(id('c') to 6L, id('d') to 7L), m.gone)
            assertEquals(m, m.merge(m))
            assertEquals(m, EditSet.of(org.json.JSONObject(m.json().toString())))
        }
        // Из сети может прийти что угодно, а номер — часть имени файла
        assertEquals(EditSet(), EditSet.of(org.json.JSONObject("""{"items":{"../../x":{"speed":2}},"gone":{"a/b":5}}""")))
    }

    // ── Подбор петли ─────────────────────────────────────────────────────────

    /** Кусок повторяется через 12 секунд — подбор обязан это услышать. */
    @Test
    fun findsLoop() {
        val rnd = Random(5)
        val notes = List(24) { 110.0 * 2.0.pow(rnd.nextInt(0, 30) / 12.0) }
        val hiss = FloatArray(rate) { rnd.nextFloat() - 0.5f }
        val intro = List(16) { 100.0 * 2.0.pow(rnd.nextInt(0, 30) / 12.0) }
        val src = pcm(44.0) { i ->
            val t = i.toDouble() / rate
            val k = (t * 2).toInt()
            val hz = if (k < 16) intro[k] else notes[(k - 16) % 24]
            val into = t * 2 - k
            val env = kotlin.math.exp(-3 * into)
            val drum = if (into < 0.1) hiss[(into * rate / 2).toInt()] * 0.3 * (1 - into * 10) else 0.0
            val v = 0.3 * env * (sin(2 * PI * hz * t) + 0.5 * sin(4 * PI * hz * t)) + drum
            v to v
        }
        val found = LoopFinder.find(src, 0.0, src.seconds)
        assertTrue(found.isNotEmpty())
        val best = found.first()
        val turns = (best.lb - best.la) / 12
        assertEquals("круг ${best.lb - best.la}", Math.round(turns).toDouble(), turns, 0.002)
        assertTrue("начало ${best.la}", best.la > 7)
    }
}

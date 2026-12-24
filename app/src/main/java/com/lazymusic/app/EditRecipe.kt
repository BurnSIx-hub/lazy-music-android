package com.lazymusic.app

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min

/**
 * Рецепт «Мастерской»: что сделать с треком — обрезка, петля, скорость,
 * тон, эхо, громкость частей. Исходный трек не меняется, хранится только
 * рецепт, а звук по нему собирает [EditRender].
 *
 * Тот же рецепт, что у ПК (`edit-graph.js`): поля, расчёт отсчётов и ключ
 * совпадают до знака — правки ездят между телефоном и компьютером, и
 * собранное на одном узнаётся на другом. Времена — секунды исходного трека.
 */
data class Recipe(
    val on: Boolean = true,
    /** Начало и конец куска; [b] null — до конца трека. */
    val a: Double = 0.0,
    val b: Double? = null,
    /** Нарастание и затухание. */
    val fi: Double = 0.0,
    val fo: Double = 0.0,
    val loop: Boolean = false,
    /** Границы круга петли. */
    val la: Double? = null,
    val lb: Double? = null,
    val speed: Double = 1.0,
    /** Полутоны; при [tape] тон едет за скоростью, как у пластинки. */
    val pitch: Double = 0.0,
    val tape: Boolean = false,
    val echo: Double = 0.0,
    /** Громкость частей: ударные, бас, остальное, голос; null — не тронута. */
    val parts: List<Double>? = null,
    /** Длина исходного трека. */
    val dur: Double = 0.0,
    /** Когда правили, мс: при сводке с компьютером главнее последняя правка. */
    val at: Long = 0
) {
    /** Громкость частей, если хоть одна тронута. */
    val touchedParts: List<Double>? get() = parts?.takeIf { p -> p.any { !near(it, 1.0) } }

    /** Тронут только голос, и он убран совсем. */
    val voiceless: Boolean
        get() = touchedParts?.withIndex()?.all { (i, v) -> near(v, if (i == VOCALS) 0.0 else 1.0) } == true

    /** Убран голос, а больше ничего не тронуто — это минусовка. */
    val instrumental: Boolean get() = voiceless && copy(parts = null).blank

    /** Рецепт ничего не меняет. */
    val blank: Boolean
        get() = !(a > 0) && b == null && !(fi > 0) && !(fo > 0) && !loop && near(speed, 1.0) &&
            (tape || near(pitch, 0.0)) && !(echo > 0) && touchedParts == null

    /** На сколько полутонов двигать звук сверх того, что даёт скорость. */
    val shift: Double get() = if (tape) 0.0 else pitch - 12 * log2(speed)
    val shifts: Boolean get() = abs(shift) > 0.01

    /** Короткий ключ рецепта: по нему узнаётся собранный звук. Тот же, что `keyOf` на ПК. */
    val key: String by lazy {
        fun f(v: Double?): String = if (v == null) "" else Math.round(v * 1000).toString()
        val text = listOf(
            RENDER.toString(), f(a), f(b), f(fi), if (loop) "" else f(fo),
            if (loop) "L${f(la)}-${f(lb)}" else "", f(speed), if (tape) "T" else f(pitch), f(echo),
            touchedParts.orEmpty().joinToString(",") { f(it) }
        ).joinToString("|")
        var h1 = 0xdeadbeef.toInt()
        var h2 = 0x41c6ce57
        for (c in text) {
            h1 = (h1 xor c.code) * 2654435761.toInt()
            h2 = (h2 xor c.code) * 1597334677
        }
        (h1.toUInt().toString(36) + h2.toUInt().toString(36)).padStart(8, '0')
    }

    fun json(): JSONObject = JSONObject()
        .put("on", on).put("a", a).put("b", b ?: JSONObject.NULL).put("fi", fi).put("fo", fo)
        .put("loop", loop).put("la", la ?: JSONObject.NULL).put("lb", lb ?: JSONObject.NULL)
        .put("speed", speed).put("pitch", pitch).put("tape", tape).put("echo", echo)
        .put("parts", parts?.let { JSONArray(it) } ?: JSONObject.NULL)
        .put("dur", dur).put("key", key).put("at", at)

    companion object {
        /** Меняется сборка звука — меняется и ключ. Держать равным `RENDER` на ПК. */
        const val RENDER = 1
        const val RATE = 44_100

        /** Части: порядок Demucs. */
        const val VOCALS = 3

        fun near(x: Double, y: Double) = abs(x - y) < 1e-3

        /** Рецепт приезжает и по сети — негодные числа не берём. */
        fun of(o: JSONObject): Recipe {
            fun num(k: String, d: Double, lo: Double, hi: Double): Double =
                o.optDouble(k, d).let { if (it.isFinite()) it.coerceIn(lo, hi) else d }
            fun time(k: String): Double? =
                if (o.isNull(k)) null else o.optDouble(k).takeIf { it.isFinite() && it >= 0 }
            val parts = o.optJSONArray("parts")?.takeIf { it.length() == 4 }
                ?.let { p -> List(4) { i -> p.optDouble(i, 1.0).let { if (it.isFinite()) it.coerceIn(0.0, 1.5) else 1.0 } } }
            return Recipe(
                on = o.optBoolean("on", true),
                a = time("a") ?: 0.0, b = time("b"),
                fi = num("fi", 0.0, 0.0, 60.0), fo = num("fo", 0.0, 0.0, 60.0),
                loop = o.optBoolean("loop"), la = time("la"), lb = time("lb"),
                speed = num("speed", 1.0, 0.25, 4.0), pitch = num("pitch", 0.0, -24.0, 24.0),
                tape = o.optBoolean("tape"), echo = num("echo", 0.0, 0.0, 1.0),
                parts = parts, dur = time("dur") ?: 0.0, at = o.optLong("at")
            )
        }
    }
}

/**
 * Рецепт → отсчёты, как `plan` на ПК. Времена источника — в секундах,
 * выхода — в отсчётах: [lead] — где петля начинается впервые, [body] —
 * круг (0 — без петли). Края чуть двигаются (меньше отсчёта), чтобы круг
 * вышел целым.
 */
data class Plan(
    val a: Double, val b: Double,
    val la: Double = 0.0, val lb: Double = 0.0,
    val body: Long = 0, val lead: Long = 0, val frames: Long
) {
    companion object {
        fun of(r: Recipe, dur: Double): Plan {
            val rate = Recipe.RATE.toDouble()
            fun at(v: Double?, d: Double) = max(0.0, min(dur, v ?: d))
            var a = at(r.a, 0.0)
            var b = at(r.b, dur)
            if (b - a < 0.05) {
                a = max(0.0, min(a, dur - 0.05))
                b = min(dur, a + 0.05)
            }
            if (!r.loop) return Plan(a, b, frames = max(1L, Math.round((b - a) / r.speed * rate)))
            var la = max(a, min(b - 0.05, at(r.la, a)))
            var lb = max(la + 0.05, min(b, at(r.lb, b)))
            la = Math.round(la * rate) / rate
            val body = max(1L, Math.round((lb - la) / r.speed * rate))
            lb = la + body * r.speed / rate
            val lead = Math.round((la - a) / r.speed * rate)
            a = max(0.0, la - lead * r.speed / rate)
            return Plan(a, lb, la, lb, body, lead, lead + body)
        }
    }
}

/** Все рецепты: что с чем играет и что когда убрали. */
data class EditSet(val items: Map<String, Recipe> = emptyMap(), val gone: Map<String, Long> = emptyMap()) {

    fun json(): JSONObject = JSONObject()
        .put("v", 1)
        .put("items", JSONObject().also { o -> items.forEach { (id, r) -> o.put(id, r.json()) } })
        .put("gone", JSONObject().also { o -> gone.forEach { (id, at) -> o.put(id, at) } })

    /** Свести с другим набором: главнее правленное позже, убранное позже правки — убрано. */
    fun merge(other: EditSet): EditSet {
        val gone = HashMap(gone)
        for ((id, at) in other.gone) gone[id] = maxOf(at, gone[id] ?: 0)
        val items = LinkedHashMap(items)
        for ((id, r) in other.items) {
            val have = items[id]
            if (have == null || r.at > have.at) items[id] = r
        }
        items.entries.removeAll { (id, r) -> (gone[id] ?: 0) > r.at }
        gone.keys.removeAll(items.keys)
        return EditSet(items, gone)
    }

    companion object {
        /** Номер ролика — часть имени файла, а набор приходит и из сети. */
        private val ID = Regex("[A-Za-z0-9_-]{11}")

        fun of(o: JSONObject): EditSet {
            val items = LinkedHashMap<String, Recipe>()
            o.optJSONObject("items")?.let { src ->
                for (id in src.keys()) if (ID.matches(id)) src.optJSONObject(id)?.let { items[id] = Recipe.of(it) }
            }
            val gone = HashMap<String, Long>()
            o.optJSONObject("gone")?.let { src -> for (id in src.keys()) if (ID.matches(id)) gone[id] = src.optLong(id) }
            return EditSet(items, gone)
        }
    }
}

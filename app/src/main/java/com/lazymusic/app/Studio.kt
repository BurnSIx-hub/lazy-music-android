package com.lazymusic.app

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.max

/**
 * «Мастерская»: правка одного трека — обрезка, петля, скорость и тон,
 * громкость частей. Как `studio.js` на ПК: исходный трек не меняется,
 * запоминается рецепт ([Edits]), а звучит всё сразу, пока крутишь.
 *
 * Живёт отдельно от экрана: поворот телефона открытый трек не теряет.
 */
@UnstableApi
object Studio {
    var session by mutableStateOf<StudioSession?>(null); private set

    fun open(context: Context, track: Track) {
        if (session?.track?.id == track.id) return
        close()
        session = StudioSession(context.applicationContext, track)
    }

    /** Закрыть: остановить звук и отпустить записи — это сотни мегабайт. */
    fun close() {
        val was = session ?: return
        was.release()
        session = null
        // Записи открытого трека держат место на диске до сборки мусора
        Runtime.getRuntime().gc()
    }
}

@UnstableApi
class StudioSession(private val app: Context, val track: Track) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    /** Сохранение и отмена доводятся до конца, даже если со страницы ушли. */
    private val lasting = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    var recipe by mutableStateOf(Edits.items[track.id] ?: Recipe()); private set
    /** Ключ сохранённого рецепта; null — правок нет. */
    var saved by mutableStateOf(Edits.items[track.id]?.key); private set

    /** Трек целиком; null — ещё открывается. */
    var sound by mutableStateOf<Pcm?>(null); private set
    var parts by mutableStateOf<List<Pcm>?>(null); private set
    var peaks: FloatArray = FloatArray(0); private set
    val dur: Double get() = sound?.seconds ?: 0.0
    var error by mutableStateOf<String?>(null); private set
    var opening by mutableStateOf(0f); private set

    /** Доли хода; null — не идёт. */
    var splitting by mutableStateOf<Float?>(null); private set
    private var division: Job? = null
    /** Разделится — сразу убрать голос. */
    private var mute by mutableStateOf(false)
    var saving by mutableStateOf<Float?>(null); private set

    var finding by mutableStateOf(false); private set
    private var search: Job? = null
    /** Какой рецепт сохраняется: поправленное после — уже не в нём. */
    private var savingKey: String? = null
    /** Уйти, не спрашивая: всё, что на экране, сохранено или как раз сохраняется. */
    val safe: Boolean get() = !dirty || saving != null && recipe.key == savingKey
    var loops by mutableStateOf<List<LoopFinder.Loop>>(emptyList()); private set
    var loopAt by mutableIntStateOf(-1); private set

    /** Что видно на волне, секунды. */
    var from by mutableStateOf(0.0); private set
    var to by mutableStateOf(1.0); private set
    /** Место в исходном треке. */
    var at by mutableStateOf(recipe.a); private set
    var live by mutableStateOf(false); private set

    val plan: Plan get() = Plan.of(recipe, dur)
    val end: Double get() = recipe.b ?: dur
    val dirty: Boolean get() = sound != null && if (recipe.blank) saved != null else recipe.key != saved

    private val player = EditPlayer(app) {
        live = false
        // Доиграло само — следующий раз с начала
        if (at > plan.b - 0.3) at = plan.a
    }
    private var again: Job? = null

    init {
        scope.launch {
            try {
                val (pcm, waves) = withContext(Dispatchers.IO) {
                    val p = EditSound.open(app, track.id, Edits.temp(app)) { share ->
                        opening = share
                        isActive
                    }
                    p to EditSound.peaks(p)
                }
                peaks = waves
                sound = pcm
                to = pcm.seconds
                recipe = recipe.copy(dur = pcm.seconds)
                if (recipe.touchedParts != null) parts = withContext(Dispatchers.IO) { EditParts.saved(app, track.id) }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Diag.w("${track.id} — мастерская: звук не открылся: ${Diag.chain(t)}")
                error = t.message ?: t::class.simpleName
            }
        }
    }

    fun release() {
        player.halt()
        live = false
        if (splitting != null) Hub.partsCancel(track.id)
        scope.cancel()
    }

    // ── Рецепт ───────────────────────────────────────────────────────────────

    /** Скорость, тон, эхо, громкость частей: слышно сразу. */
    fun tune(change: Recipe.() -> Recipe) {
        recipe = recipe.change()
        player.retune(recipe)
    }

    /** Границы, нарастание, петля: звук запускается заново с того же места. */
    fun cut(restart: Boolean = true, change: Recipe.() -> Recipe) {
        recipe = recipe.change()
        // Обрезали — найденные петли, которые в кусок не влезли, больше не варианты
        val edge = Plan.of(recipe.copy(loop = false), dur)
        val was = loops.getOrNull(loopAt)
        loops = loops.filter { it.la >= edge.a - 0.01 && it.lb <= edge.b + 0.01 }
        loopAt = loops.indexOf(was)
        if (restart) again()
    }

    fun trimStart(v: Double) = cut(false) { copy(a = v.coerceIn(0.0, max(0.0, end - 0.05)).let { if (it < 0.01) 0.0 else it }) }
    fun trimEnd(v: Double) = cut(false) { copy(b = if (v > dur - 0.01) null else max(v, a + 0.05)) }
    fun loopStart(v: Double) = cut(false) { copy(la = max(a, minOf(v, plan.lb - 0.05))) }
    fun loopEnd(v: Double) = cut(false) { copy(lb = minOf(end, max(v, plan.la + 0.05))) }

    fun loop(on: Boolean) {
        recipe = recipe.copy(loop = on)
        if (!on) search?.cancel()
        // Первый раз петлю подбираем сами: пустая ничем не лучше повтора
        if (on && recipe.la == null) findLoops() else again()
    }

    fun part(i: Int, v: Double) = tune { copy(parts = (parts ?: List(4) { 1.0 }).mapIndexed { k, x -> if (k == i) v else x }) }

    /** «Убрать голос»: он убран или уйдёт, как только трек разделится. */
    val voiceOff: Boolean get() = mute || (recipe.parts?.getOrNull(Recipe.VOCALS) ?: 1.0) < 1e-3

    /** Ползунок голоса — в ноль или обратно. Частей ещё нет — сначала разделить. */
    fun voice(off: Boolean) {
        if (splitting != null) mute = off
        else if (off && parts == null) { mute = true; split() }
        else part(Recipe.VOCALS, if (off) 0.0 else 1.0)
    }

    /** Границы громкой части: тишина в начале и в конце — прочь. */
    fun cutSilence() {
        val n = peaks.size / 2
        if (n == 0) return
        val top = peaks.maxOf { abs(it) }
        fun loud(i: Int) = max(-peaks[i * 2], peaks[i * 2 + 1]) > top * 0.012f
        var a = 0
        var b = n - 1
        while (a < b && !loud(a)) a++
        while (b > a && !loud(b)) b--
        val step = EditSound.STEP.toDouble() / Recipe.RATE
        val start = max(0.0, a * step - 0.03)
        val stop = minOf(dur, (b + 1) * step + 0.15)
        cut { copy(a = if (start < 0.05) 0.0 else start, b = if (stop > dur - 0.05) null else stop) }
    }

    // ── Живой звук ───────────────────────────────────────────────────────────

    fun toggle(host: PlayerHost) { if (live) pause() else start(host, at) }

    fun start(host: PlayerHost?, sec: Double) {
        val s = sound ?: return
        host?.pause()
        val p = plan
        val place = if (sec >= p.a && sec < p.b - 0.02) sec else p.a
        at = place
        live = true
        player.start(EditGraph(parts ?: listOf(s), recipe, p, from = place))
    }

    fun pause() {
        again?.cancel()
        follow()
        player.halt()
        live = false
    }

    /** Послушать стык: три секунды до конца круга. */
    fun seam(host: PlayerHost?) = plan.let { start(host, max(it.la, it.lb - 3 * recipe.speed)) }

    fun again(wait: Long = 150) {
        again?.cancel()
        if (!live) return
        again = scope.launch {
            delay(wait)
            if (live) { follow(); start(null, at) }
        }
    }

    /** Где сейчас звук — в исходном треке. Зовётся на каждый кадр экрана. */
    fun follow() {
        if (!live) return
        val x = player.place() ?: return
        val p = plan
        at = if (p.body > 0 && x >= p.lb) p.la + (x - p.la) % (p.lb - p.la) else x.coerceIn(0.0, p.b)
    }

    fun seek(v: Double) { at = v.coerceIn(0.0, dur) }

    fun show(start: Double, span: Double) {
        val s = span.coerceIn(minOf(0.5, dur), dur)
        from = start.coerceIn(0.0, dur - s)
        to = from + s
    }

    // ── Подбор петли ─────────────────────────────────────────────────────────

    fun findLoops() {
        val s = sound ?: return
        if (finding) return
        finding = true
        search = scope.launch {
            try {
                val p = Plan.of(recipe.copy(loop = false), dur)
                val found = withContext(Dispatchers.Default) { LoopFinder.find(s, p.a, p.b) { !isActive } }
                loops = found
                loopAt = -1
                if (found.isEmpty()) {
                    // Начало и конец куска — тоже петля, дальше человек подвинет сам
                    again()
                    Plaques.toast(tr("Похожих мест не нашлось — отметьте петлю сами"))
                } else if (recipe.loop) nextLoop()
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                // Памяти на долгий трек может и не хватить
                Diag.w("${track.id} — петля не подобралась: ${Diag.chain(t)}")
                again()
                Plaques.toast(tr("Похожих мест не нашлось — отметьте петлю сами"))
            } finally {
                finding = false
            }
        }
    }

    /** Следующий из найденных вариантов. */
    fun nextLoop() {
        if (loops.isEmpty()) return
        loopAt = (loopAt + 1) % loops.size
        val l = loops[loopAt]
        recipe = recipe.copy(loop = true, la = l.la, lb = l.lb)
        if (live) seam(null)
    }

    // ── Части ────────────────────────────────────────────────────────────────

    fun split() {
        if (splitting != null) return
        splitting = 0f
        division = scope.launch {
            try {
                val got = withContext(Dispatchers.IO) {
                    EditParts.saved(app, track.id) ?: run {
                        // Забрать части по Wi-Fi — тоже дело не мгновенное
                        EditParts.split(track.id) { splitting = it * 0.7f }
                        EditParts.take(app, track.id) { splitting = 0.7f + it * 0.3f; isActive }
                    } ?: throw java.io.IOException(tr("компьютер не отвечает"))
                }
                parts = got
                if (mute) part(Recipe.VOCALS, 0.0)
                if (live) again(0)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Stopped) {
            } catch (t: Throwable) {
                Diag.w("${track.id} — на части не разделился: ${Diag.chain(t)}")
                Plaques.toast(tr("Не вышло разделить трек: {причина}", "причина" to (t.message ?: t::class.simpleName)), ms = 6_000)
            } finally {
                splitting = null
                mute = false
            }
        }
    }

    /** Компьютер бросает делить, а забирать готовое бросаем сами. */
    fun cancelSplit() {
        mute = false
        division?.cancel()
        Hub.partsCancel(track.id)
    }

    // ── Сохранение ───────────────────────────────────────────────────────────

    /** Записи для рецепта, если они уже открыты. */
    private fun open(r: Recipe): List<Pcm>? = if (r.touchedParts != null) parts else sound?.let(::listOf)

    /** [then] зовётся, только если сохранилось. */
    fun save(then: () -> Unit = {}) {
        // Поправили, пока собиралось, и сохраняют снова — следом
        if (saving != null) { next = then; return }
        val r = recipe
        saving = 0f
        savingKey = r.key
        lasting.launch {
            try {
                Edits.set(track.id, r.takeIf { !it.blank }, open(r)) { saving = it }
                saved = r.takeIf { !it.blank }?.key
                Plaques.toast(if (saved != null) tr("Сохранено. Теперь трек играет с правками") else tr("Правок нет — трек играет как был"))
                then()
            } catch (t: Throwable) {
                Diag.w("${track.id} — правка не сохранилась: ${Diag.chain(t)}")
                Plaques.toast(tr("Не сохранилось: {причина}", "причина" to (t.message ?: t::class.simpleName)), ms = 6_000)
                next = null
            } finally {
                saving = null
            }
            next?.let { next = null; save(it) }
        }
    }
    private var next: (() -> Unit)? = null

    /** Вернуть как было. */
    fun revert() {
        pause()
        search?.cancel()
        mute = false
        recipe = Recipe(dur = dur)
        at = 0.0
        from = 0.0
        to = dur
        if (saved == null) return
        saved = null
        lasting.launch { Edits.set(track.id, null) }
    }

    fun export() = Export.start(app, track, recipe.takeIf { !it.blank }, open(recipe), eq = false)
}

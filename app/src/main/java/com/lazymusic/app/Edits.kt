package com.lazymusic.app

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ShuffleOrder.DefaultShuffleOrder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.coroutines.coroutineContext
import kotlin.math.abs
import kotlin.math.roundToInt

/** Время трека с правками: показанное место ↔ место в исходном треке. */
class EditTime(r: Recipe, ready: EditFile.Ready) {
    private val plan = Plan.of(r, r.dur.takeIf { it > 0 } ?: 1e6)
    private val a = plan.a * 1000
    private val speed = r.speed
    private val lead = ready.lead * 1000.0 / Recipe.RATE
    private val body = ready.body * 1000.0 / Recipe.RATE

    /** Длина исходного трека, мс; 0 — неизвестна. */
    val source = (r.dur * 1000).toLong()
    val looped = ready.body > 0

    /** Сколько показывает плеер: у петли — вступление и один круг. */
    val length = if (looped) (lead + body).toLong() else plan.frames * 1000 / Recipe.RATE

    /** Место в развёрнутой петле → показанное: сколько бы кругов ни прошло. */
    fun shown(raw: Long): Long = if (!looped || raw < lead + body) raw else (lead + (raw - lead) % body).toLong()

    /** Когда кончится круг, который играет сейчас. */
    fun turnEnd(raw: Long): Long = (lead + body * (Math.floor(((raw - lead) / body).coerceAtLeast(0.0)) + 1)).toLong()

    fun toSource(shown: Long): Long = (a + shown * speed).toLong()

    /** Место исходного трека → показанное; вырезанное — null. */
    fun fromSource(ms: Long): Long? = ((ms - a) / speed).toLong().takeIf { it in 0 until length }
}

/**
 * Правки «Мастерской»: хранение и игра. То же, что `edits.js` на ПК.
 *
 * Рецепт лежит в `files/edits.json`: `{ v, items: { id: рецепт }, gone: { id:
 * когда убрали } }`, исходный трек не меняется. По рецепту звук один раз
 * собирается ([EditFile]) в кэш приложения; стёрли кэш — соберётся заново,
 * когда трек заиграет, а пока он звучит как был.
 *
 * Играет собранное служба: у элемента очереди адрес `ytm:<id>#<ключ>`, и по
 * ключу [YtDataSource] отдаёт готовый файл. Рецепт сменился — служба меняет
 * адрес у элементов очереди ([remark]).
 *
 * Рецепты общие с компьютером: ездят со сводкой библиотеки ([Hub]). Главнее
 * тот, что правили позже (`at`), убранное помнится по времени.
 */
@UnstableApi
object Edits {

    /** Собранное — не больше стольких байт; давно не игравшее соберётся заново. */
    private const val LIMIT = 1_000_000_000L
    /** Не собралось (нет сети, места) — снова пробуем не раньше. */
    private const val RETRY_MS = 5 * 60_000L
    /** Убранное помним год: телефон, не выходивший на связь дольше, — редкость. */
    private const val FORGET_MS = 365L * 24 * 3600 * 1000

    /** Рецепты: id → рецепт. Меняется только целиком и только из главного потока. */
    var items by mutableStateOf<Map<String, Recipe>>(emptyMap()); private set
    private var gone: Map<String, Long> = emptyMap()

    /** Что собирается сейчас: `id~ключ` — и насколько собрано. */
    var building by mutableStateOf<String?>(null); private set

    private val ready = ConcurrentHashMap<String, EditFile.Ready>()
    private val times = ConcurrentHashMap<String, EditTime>()

    /** Не собралось — и когда: какое-то время не пробуем, трек играет как есть. */
    private val broken = ConcurrentHashMap<String, Long>()
    private val jobs = ConcurrentHashMap<String, Job>()

    private lateinit var app: Context
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** Сборка — в один поток. Впрок — ниже прочих, на медленных ядрах; а если её ждут, — как все ([hurry]). */
    @Volatile private var workerTid = 0
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread({
            workerTid = Process.myTid()
            hurry(false)
            r.run()
        }, "lazy-edits").apply { isDaemon = true }
    }.asCoroutineDispatcher()
    private val line = Mutex()
    private var waited = 0

    private fun hurry(on: Boolean) {
        val tid = workerTid
        if (tid != 0) runCatching {
            Process.setThreadPriority(tid, if (on || waited > 0) Process.THREAD_PRIORITY_DEFAULT else Process.THREAD_PRIORITY_BACKGROUND)
        }
    }

    /** Играющий и следующий: их звук не вытесняется — собирался бы без конца. */
    @Volatile private var near: Set<String> = emptySet()

    /** Идёт [remark]: плеер на миг встаёт на другой трек, и это не новое прослушивание. */
    var marking = false; private set

    /** Правки сменились или собрались — служба приводит очередь в соответствие. */
    var onChange: (() -> Unit)? = null

    fun dir(context: Context): File = File(context.cacheDir, "edits").apply { mkdirs() }
    /** Временное: разобранные записи и части треков. */
    fun temp(context: Context): File = File(context.cacheDir, "studio").apply { mkdirs() }

    // ── Хранение ─────────────────────────────────────────────────────────────

    private val file get() = File(app.filesDir, "edits.json")

    fun load(context: Context) {
        app = context.applicationContext
        val f = file
        if (f.exists()) runCatching { JSONObject(f.readText()) }
            .onSuccess { val set = EditSet.of(it); items = set.items; gone = set.gone }
            .onFailure { Files.spoiled(f, it) }
        for (x in dir(app).listFiles().orEmpty()) {
            val r = EditFile.parse(x.name)
            if (r != null) ready[r.full] = r else x.delete()
        }
        // Осталось от прошлого запуска; части последнего трека — ещё пригодятся
        temp(app).listFiles()?.filter { it.isFile }?.forEach { it.delete() }
        // И недописанные сохранения: закрыли приложение на середине
        app.cacheDir.listFiles()?.filter { it.name.startsWith("export") }?.forEach { it.deleteRecursively() }
    }

    private fun put(next: Map<String, Recipe>, nextGone: Map<String, Long>) {
        items = next
        gone = nextGone.filterValues { it > System.currentTimeMillis() - FORGET_MS }
        Files.later(file, EditSet(items, gone).json().toString())
        onChange?.invoke()
    }

    // ── Сводка с компьютером ─────────────────────────────────────────────────

    fun forSync(): JSONObject = EditSet(items, gone).json()

    /** Компьютер прислал сведённое. Своё, поправленное за это время, не теряется. */
    fun fromHub(got: JSONObject) {
        val have = EditSet(items, gone)
        val merged = have.merge(EditSet.of(got))
        if (merged == have) return
        Diag.i("правки треков: с компьютера, теперь ${merged.items.size}")
        put(merged.items, merged.gone)
    }

    /** Компьютер на связи — правки, которым нужны были части с него, можно пробовать снова. */
    fun hubBack() {
        if (broken.isEmpty()) return
        for ((id, r) in items) if (r.touchedParts != null) broken.remove("$id~${r.key}")
        onChange?.invoke()
    }

    // ── Что играет ───────────────────────────────────────────────────────────

    /** Рецепт, с которым трек должен играть, — или null. */
    fun recipeFor(id: String): Recipe? = items[id]?.takeIf { it.on && !it.blank }

    private fun readyFor(id: String): EditFile.Ready? {
        val r = recipeFor(id) ?: return null
        val have = ready["$id~${r.key}"] ?: return null
        times.getOrPut(have.full) { EditTime(r, have) }
        return have
    }

    fun isReady(id: String) = readyFor(id) != null

    /** Собранный файл этого рецепта, если в нём нет петли: его можно сохранять как есть. */
    fun fileOf(id: String, r: Recipe): File? =
        ready["$id~${r.key}"]?.takeIf { it.body == 0L }?.file(dir(app))?.takeIf { it.isFile }

    /** Адрес трека для плеера: с ключом правки, если её звук собран. */
    fun uriOf(id: String): String = "${YtDataSource.SCHEME}:$id" + (readyFor(id)?.let { "#${it.key}" } ?: "")

    fun timeOf(item: MediaItem?): EditTime? =
        item?.localConfiguration?.uri?.fragment?.let { times["${item.mediaId}~$it"] }

    /** Собранный файл по адресу плеера; пропал — забыть, соберётся заново. */
    fun open(id: String, key: String): Pair<EditFile.Ready, File>? {
        val r = ready["$id~$key"]
        val f = r?.file(dir(app))
        if (f?.isFile == true) {
            // Время изменения — время последней игры: по нему стирается давнее
            f.setLastModified(System.currentTimeMillis())
            return r to f
        }
        ready.remove("$id~$key")
        main.post { onChange?.invoke() }
        return null
    }

    /** Привести адреса очереди в соответствие с правками: играющий — с того же места. */
    fun remark(player: ExoPlayer) {
        marking = true
        try { swap(player) } finally { marking = false }
        follow(player)
    }

    private fun swap(player: ExoPlayer) {
        val order = shuffled(player)
        var changed = false
        for (i in 0 until player.mediaItemCount) {
            val item = player.getMediaItemAt(i)
            val want = Uri.parse(uriOf(item.mediaId))
            val have = item.localConfiguration?.uri ?: continue
            if (have == want) continue
            changed = true
            val next = item.buildUpon().setUri(want).build()
            if (i != player.currentMediaItemIndex) {
                player.replaceMediaItem(i, next)
                continue
            }
            val was = timeOf(item)
            val pos = was?.shown(player.currentPosition)?.let(was::toSource) ?: player.currentPosition
            val now = timeOf(next)
            // Очередь доиграла — перемотка завела бы трек сама
            if (player.playbackState == Player.STATE_ENDED) player.playWhenReady = false
            player.replaceMediaItem(i, next)
            // Сам элемент сменился — плеер ставит его с начала
            player.seekTo(i, if (now == null) pos else now.fromSource(pos) ?: 0L)
        }
        // Заменённый элемент встаёт в порядок «вперемешку» наугад: часть
        // очереди выпала бы, часть сыграла бы дважды
        if (changed && order != null) player.setShuffleOrder(DefaultShuffleOrder(order, System.nanoTime()))
    }

    /** Порядок «вперемешку» — или null, если играем подряд. */
    private fun shuffled(player: ExoPlayer): IntArray? {
        val t = player.currentTimeline
        if (!player.shuffleModeEnabled || t.isEmpty) return null
        val out = ArrayList<Int>()
        var i = t.getFirstWindowIndex(true)
        while (i >= 0 && out.size < t.windowCount) {
            out += i
            i = t.getNextWindowIndex(i, Player.REPEAT_MODE_OFF, true)
        }
        return out.toIntArray().takeIf { it.size == t.windowCount }
    }

    /** Играющий и следующий должны быть собраны. */
    fun follow(player: Player) {
        val t = player.currentTimeline
        if (t.isEmpty) return
        val at = player.currentMediaItemIndex
        val next = t.getNextWindowIndex(at, Player.REPEAT_MODE_OFF, player.shuffleModeEnabled)
        val ids = listOfNotNull(at, next.takeIf { it >= 0 }).map { player.getMediaItemAt(it).mediaId }
        near = ids.toSet()
        ids.forEach(::quiet)
    }

    private fun quiet(id: String) {
        val r = recipeFor(id) ?: return
        val full = "$id~${r.key}"
        if (ready.containsKey(full) || SystemClock.elapsedRealtime() - (broken[full] ?: -RETRY_MS) < RETRY_MS || jobs[full]?.isActive == true) return
        jobs[full] = scope.launch {
            try {
                build(id, r, fresh = { recipeFor(id)?.key == r.key })
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                broken[full] = SystemClock.elapsedRealtime()
                Diag.w("$id — правка не собралась: ${Diag.chain(t)}")
            } finally {
                jobs.remove(full)
            }
            onChange?.invoke()
        }
    }

    // ── Сборка ───────────────────────────────────────────────────────────────

    /**
     * Собрать звук рецепта, если его ещё нет. [bufs] — записи, если уже
     * открыты; [progress] — доля, зовётся из рабочего потока; [fresh] — нужен
     * ли звук ещё: пока ждали очереди, рецепт могли сменить.
     */
    suspend fun build(id: String, r: Recipe, bufs: List<Pcm>? = null, fresh: () -> Boolean = { true }, progress: (Float) -> Unit = {}) {
        val full = "$id~${r.key}"
        line.withLock {
            if (ready.containsKey(full) || !fresh()) return
            building = full
            try {
                val done = withContext(worker) {
                    val alive = { coroutineContext.isActive }
                    val out = dir(app)
                    val got = if (bufs == null && r.touchedParts != null) Hub.readyEdit(id, r.key, out) else null
                    got ?: run {
                        val t0 = System.currentTimeMillis()
                        val open = if (bufs != null) 0f else 0.3f
                        val src = bufs ?: material(id, r) { progress(it * open); alive() }
                        val t1 = System.currentTimeMillis()
                        val made = EditFile.render(src, r, id, out) { progress(open + it * (1 - open)); alive() } ?: throw Stopped()
                        Diag.i("$id — правка собрана: звук ${(t1 - t0) / 1000.0} с, сборка ${(System.currentTimeMillis() - t1) / 1000.0} с")
                        made
                    }
                }
                ready[full] = done
                trim(full)
            } finally {
                building = null
                // Разобранная запись держит место на диске, пока её не уберёт
                // сборщик мусора, а сам он о десятках мегабайт не знает
                if (bufs == null) worker.executor.execute { Runtime.getRuntime().gc() }
            }
        }
    }

    /** Записи, из которых собирается рецепт: трек целиком или его части. */
    internal fun material(id: String, r: Recipe, progress: (Float) -> Boolean): List<Pcm> {
        if (r.touchedParts == null) return listOf(EditSound.open(app, id, temp(app), progress))
        return EditParts.saved(app, id) ?: EditParts.take(app, id, progress)
            ?: throw IOException(tr("части трека есть только на компьютере — откройте «Мастерскую» и разделите его ещё раз"))
    }

    /** Лишнее — прочь: прежний звук этого трека и давно не игравшее сверх предела. */
    private fun trim(keep: String) {
        val d = dir(app)
        val id = keep.substringBefore('~')
        // Действующий остаётся: пока новый рецепт не сохранён, играет прежний
        val now = recipeFor(id)?.let { "$id~${it.key}" }
        for (r in ready.values) if (r.id == id && r.full != keep && r.full != now) drop(r)
        val all = ready.values.map { Triple(it, it.file(d).lastModified(), it.file(d).length()) }.sortedBy { it.second }
        var size = all.sumOf { it.third }
        for ((r, _, len) in all) {
            if (size <= LIMIT) break
            if (r.full == keep || r.id in near) continue
            drop(r)
            size -= len
        }
    }

    /** Файл, который читает плеер, доиграет и стёртым: он уже открыт. */
    private fun drop(r: EditFile.Ready) {
        ready.remove(r.full)
        r.file(dir(app)).delete()
    }

    /** Время правки: главнее та, что позже, — отставшие часы не должны проигрывать прежней. */
    private fun later(id: String): Long =
        maxOf(System.currentTimeMillis(), (items[id]?.at ?: 0L) + 1, (gone[id] ?: 0L) + 1)

    /**
     * Сохранить рецепт и собрать по нему звук; null или пустой — вернуть
     * трек как был. Не собралось — рецепт остаётся прежним, а ошибка — наружу.
     */
    suspend fun set(id: String, r: Recipe?, bufs: List<Pcm>? = null, progress: (Float) -> Unit = {}) {
        if (r == null || r.blank) {
            val now = later(id)
            put(items - id, if (id in items) gone + (id to now) else gone)
            for (x in ready.values) if (x.id == id) drop(x)
        } else {
            val next = r.copy(on = true, parts = r.touchedParts, at = later(id))
            waited++
            hurry(true)
            try { build(id, next, bufs, progress = progress) } finally { waited--; hurry(false) }
            broken.remove("$id~${next.key}")
            // Пока собиралось, с компьютера мог приехать рецепт поновее
            put(items + (id to next.copy(at = later(id))), gone - id)
            trim("$id~${next.key}")
        }
        Hub.soon()
    }

    /** Правка включена или выключена, но не забыта. */
    fun toggle(id: String, on: Boolean) {
        val r = items[id] ?: return
        put(items + (id to r.copy(on = on, at = later(id))), gone)
        Hub.soon()
    }

    /** Коротко о правке — для меню трека. */
    fun about(r: Recipe): String = listOfNotNull(
        if (r.a > 0 || r.b != null) tr("обрезан") else null,
        if (r.loop) tr("по кругу") else null,
        if (!Recipe.near(r.speed, 1.0)) tr("скорость {проценты}%", "проценты" to (r.speed * 100).roundToInt()) else null,
        if (!r.tape && !Recipe.near(r.pitch, 0.0)) tr("тон {полутоны}", "полутоны" to signed(r.pitch)) else null,
        if (r.echo > 0) tr("эхо") else null,
        if (r.voiceless) tr("без голоса") else if (r.touchedParts != null) tr("громкость частей") else null
    ).joinToString(", ")

    /** «+3», «−1.5», «0». */
    fun signed(v: Double): String {
        val x = (abs(v) * 10).roundToInt() / 10.0
        if (x < 0.05) return "0"
        return (if (v > 0) "+" else "−") + if (x % 1 == 0.0) x.toInt().toString() else x.toString()
    }
}

/**
 * Плеер для уведомления, экрана блокировки и пультов: у петли показывает
 * вступление и один круг, а не три часа развёрнутой записи.
 */
@UnstableApi
class LoopPlayer(private val exo: ExoPlayer) : ForwardingPlayer(exo) {
    /** Время правки, если играет петля. */
    val loop: EditTime? get() = Edits.timeOf(exo.currentMediaItem)?.takeIf { it.looped }
    val edit: EditTime? get() = Edits.timeOf(exo.currentMediaItem)

    override fun getCurrentPosition(): Long = super.getCurrentPosition().let { loop?.shown(it) ?: it }
    override fun getContentPosition(): Long = super.getContentPosition().let { loop?.shown(it) ?: it }
    override fun getDuration(): Long = loop?.length ?: super.getDuration()
    override fun getContentDuration(): Long = loop?.length ?: super.getContentDuration()
    override fun getBufferedPosition(): Long = loop?.length ?: super.getBufferedPosition()
    override fun getContentBufferedPosition(): Long = loop?.length ?: super.getContentBufferedPosition()
    override fun getBufferedPercentage(): Int = if (loop != null) 100 else super.getBufferedPercentage()
}

package com.lazymusic.app

import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Сводка библиотеки с Lazy Music на компьютере.
 *
 * Компьютер — центр: у него общая библиотека, и с ним же сводится модуль
 * Foundry. Телефон присылает свою, получает сведённую и заменяет ею свою
 * целиком. Как сводит центр — трёхсторонне, по последнему общему
 * состоянию, — описано в `hub.rs` приложения для ПК; здесь только
 * клиентская половина.
 *
 * **Ходит телефон, а не компьютер.** Раньше было наоборот ([Share]):
 * компьютер забирал, и телефон приходилось будить. Теперь телефон сам
 * сводит, когда может: при открытии, через три секунды после любой правки
 * и раз в пару минут, пока процесс жив (а при игре музыки он жив). Спит —
 * ну и пусть, сведётся, как проснётся.
 *
 * **Сопряжение — один раз.** Компьютер показывает шестизначный код, его
 * вводят здесь, и телефон получает постоянный ключ. Адрес компьютера
 * выдаёт роутер, и он меняется — тогда телефон сам перебирает свою
 * подсеть и узнаёт компьютер по его идентификатору.
 */
@OptIn(androidx.media3.common.util.UnstableApi::class)
object Hub {

    const val PORT = 8781
    private const val WIRE = 2
    private const val TOKEN_HEADER = "x-lazy-token"

    private const val TIMEOUT_MS = 6_000
    /** Столько ждём отзыва при переборе адресов: 253 из 254 не ответят. */
    private const val SWEEP_TIMEOUT_MS = 1_200
    private const val SWEEP_BATCH = 64
    /** Пауза после правки: десять сердец подряд — одна сводка, а не десять. */
    /** Вместо кода ответа: компьютер говорит на языке новее нашего. */
    private const val NEWER = -1
    private const val DEBOUNCE_MS = 3_000L
    private const val PERIOD_MS = 2 * 60_000L
    /** Чаще этого подсеть не перебираем — вне дома компьютера там нет. */
    private const val REDISCOVER_EVERY_MS = 10 * 60_000L

    /** Повод сводки «по кнопке» — только о ней говорим вслух, если не вышло. */
    const val MANUAL = "по кнопке"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gate = Mutex()
    private var pending: Job? = null
    private var ticker: Job? = null
    @Volatile private var lastRediscover = 0L
    /** Какую ревизию своих прослушиваний компьютер уже получил; -1 — никакую. */
    @Volatile private var sentListening = -1L

    var busy by mutableStateOf(false); private set
    var note by mutableStateOf<String?>(null); private set
    /** Растёт после каждой сводки, поменявшей библиотеку, — экрану пора перечитать. */
    var applied by mutableIntStateOf(0); private set
    var lastSync by mutableLongStateOf(0L); private set

    /**
     * Сопряжён ли. Наблюдаемое, а не чтение настроек: иначе раздел
     * «Компьютер» не перерисовывался после «Отвязать» и продолжал
     * предлагать отвязать уже отвязанное.
     */
    var paired by mutableStateOf(false); private set

    /** Компьютер, отозвавшийся в сети. */
    data class Pc(val address: String, val id: String, val name: String, val pairing: Boolean)

    fun start() {
        paired = Settings.hubToken.isNotBlank()
        lastSync = Settings.hubLastSync
        Settings.onLibraryChanged = { soon() }
        ticker?.cancel()
        ticker = scope.launch {
            while (isActive) {
                delay(PERIOD_MS)
                if (paired) guarded("по часам")
            }
        }
    }

    /** Свести чуть погодя — правки идут пачками. */
    fun soon(delayMs: Long = DEBOUNCE_MS, reason: String = "после правки") {
        if (!paired) return
        pending?.cancel()
        pending = scope.launch {
            delay(delayMs)
            guarded(reason)
        }
    }

    /** Сводка, сбой которой виден в журнале, а не пропадает молча. */
    private suspend fun guarded(reason: String) {
        try {
            sync(reason)
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (t: Throwable) {
            Diag.w("сводка ($reason) сорвалась: ${Diag.chain(t)}")
        }
    }

    // ── Поиск компьютера ─────────────────────────────────────────────────────

    /**
     * Все компьютеры с Lazy Music в локальных сетях телефона: в его Wi-Fi
     * и в точке доступа, которую он раздаёт сам.
     */
    suspend fun find(): List<Pc> = withContext(Dispatchers.IO) {
        val prefixes = Share.localIps().map { it.substringBeforeLast('.') }.distinct()
        coroutineScope {
            prefixes.flatMap { prefix ->
                (1..254).chunked(SWEEP_BATCH).flatMap { batch ->
                    batch.map { i -> async { ping("$prefix.$i:$PORT", SWEEP_TIMEOUT_MS) } }.awaitAll()
                }
            }.filterNotNull().distinctBy { it.id.ifBlank { it.address } }
        }
    }

    private fun ping(address: String, timeout: Int): Pc? = runCatching {
        val (code, json) = call("GET", "http://$address/ping", null, null, timeout)
        if (code != 200 || json == null) return null
        if (json.optString("app") != "lazy-music" || json.optString("role") != "pc") return null
        Pc(address, json.optString("id"), json.optString("name"), json.optBoolean("pairing"))
    }.getOrNull()

    /** Ручной адрес — когда перебор не нашёл (другая подсеть, гостевая сеть). */
    suspend fun probe(input: String): Pc? = withContext(Dispatchers.IO) {
        var a = input.trim().removePrefix("http://").trimEnd('/')
        if (a.isEmpty()) return@withContext null
        if (!a.contains(':')) a = "$a:$PORT"
        ping(a, TIMEOUT_MS)
    }

    // ── Сопряжение ───────────────────────────────────────────────────────────

    /** @return null — сопряжено, иначе текст для человека. */
    suspend fun pair(pc: Pc, code: String): String? = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("code", code.trim())
            .put("peer", Settings.hubPeer)
            .put("device", device())
        val (status, json) = try {
            call("POST", "http://${pc.address}/pair", body, null, TIMEOUT_MS)
        } catch (e: IOException) {
            return@withContext tr("Компьютер не отвечает: {причина}", "причина" to e.message)
        }
        when (status) {
            200 -> {
                val token = json?.optString("token").orEmpty()
                if (token.length < 16) return@withContext tr("Компьютер ответил странно")
                Settings.hubAddress = pc.address
                Settings.hubId = json?.optString("id").orEmpty().ifBlank { pc.id }
                Settings.hubName = json?.optString("name").orEmpty().ifBlank { pc.name }
                Settings.hubToken = token
                Settings.hubApplied = 0
                paired = true
                note = null
                Diag.i("сопряжён с компьютером «${Settings.hubName}»")
                soon(0, "сопряжение")
                null
            }
            403 -> tr("Код не тот — сверьте с экраном компьютера")
            409 -> tr("На компьютере не открыто сопряжение — нажмите там «Сопрячь телефон»")
            410 -> tr("Код устарел — возьмите на компьютере новый")
            NEWER -> tr("приложение на компьютере новее — обновите и это")
            429 -> tr("Слишком много неверных попыток — начните сопряжение на компьютере заново")
            else -> tr("Компьютер ответил {код ответа}", "код ответа" to status)
        }
    }

    fun unpair() {
        Settings.hubToken = ""
        Settings.hubApplied = 0
        paired = false
        note = null
        Diag.i("связь с компьютером снята")
    }

    // ── Сводка ───────────────────────────────────────────────────────────────

    /**
     * Одна сводка. Если, пока ждали ответа, библиотеку здесь поправили —
     * ответ не применяем (он затёр бы правку), а сводим ещё раз.
     */
    suspend fun sync(reason: String): Boolean = gate.withLock {
        if (!paired) return false
        busy = true
        try {
            repeat(2) {
                val revision = Settings.libraryRevision
                val body = JSONObject()
                    .put("peer", Settings.hubPeer)
                    .put("device", device())
                    .put("applied", Settings.hubApplied)
                    .put("library", Settings.libraryForSync())
                // Прослушивания — для общих «Итогов года»: свои, если
                // прибавилось, и отпечаток уже присланных компьютером
                val listened = Listening.revision
                if (listened != sentListening) body.put("listening", Listening.own(App.instance))
                body.put("listeningTag", Listening.othersTag(App.instance))
                // Подписки на подкасты и место в выпусках
                body.put("podcasts", Podcasts.forSync())
                // Правки «Мастерской»: рецепты у телефона и компьютера общие
                body.put("edits", withContext(Dispatchers.Main) { Edits.forSync() })
                val (status, json) = post(body) ?: run {
                    if (reason == MANUAL) note = tr("Компьютер не отвечает — он включён и в той же сети Wi-Fi?")
                    return false
                }
                when (status) {
                    200 -> {
                        if (body.has("listening")) sentListening = listened
                        json?.optJSONObject("listening")?.let { Listening.setOthers(App.instance, it) }
                        // Сводятся сами по себе, без ревизии библиотеки: правила
                        // такие, что повторная сводка ничего не портит
                        json?.optJSONObject("podcasts")?.let { p ->
                            withContext(Dispatchers.Main) { Podcasts.fromHub(p) }
                        }
                        json?.optJSONObject("edits")?.let { e ->
                            withContext(Dispatchers.Main) { Edits.fromHub(e); Edits.hubBack() }
                        }
                        val lib = json?.optJSONObject("library") ?: return false
                        // Новая правка отменяет сводку — но не на полпути:
                        // библиотека сменилась бы, а экран о том не узнал
                        val done = withContext(NonCancellable) {
                        val changed = Settings.replaceLibrary(lib, revision) ?: return@withContext false
                        Settings.hubApplied = json.optLong("rev")
                        val now = System.currentTimeMillis()
                        Settings.hubLastSync = now
                        lastSync = now
                        note = null
                        if (changed) {
                            Diag.i("сводка с компьютером ($reason): библиотека обновлена")
                            // Сердце в уведомлении трогает плеер, а тот живёт
                            // только в главном потоке — из фона он бросает
                            // исключение, и экран не узнавал о сводке
                            withContext(Dispatchers.Main) {
                                Likes.load()
                                applied++
                            }
                        }
                        true
                        }
                        if (done) return true
                    }
                    403 -> {
                        Settings.hubToken = ""
                        paired = false
                        note = tr("Компьютер не узнал этот телефон — сопрягите заново")
                        Diag.w("сводка: компьютер отказал в ключе")
                        return false
                    }
                    NEWER -> {
                        note = tr("приложение на компьютере новее — обновите и это")
                        return false
                    }
                    else -> {
                        note = tr("Компьютер ответил {код ответа}", "код ответа" to status)
                        return false
                    }
                }
            }
            false
        } finally {
            busy = false
        }
    }

    /**
     * Запрос сводки. Не достучались — возможно, роутер выдал компьютеру
     * другой адрес: ищем его в подсети по идентификатору и пробуем снова.
     */
    private suspend fun post(body: JSONObject): Pair<Int, JSONObject?>? {
        val headers = mapOf(TOKEN_HEADER to Settings.hubToken)
        try {
            return call("POST", "http://${Settings.hubAddress}/sync", body, headers, TIMEOUT_MS)
        } catch (e: IOException) {
            val now = System.currentTimeMillis()
            if (now - lastRediscover < REDISCOVER_EVERY_MS) return null
            lastRediscover = now
            val moved = find().firstOrNull { it.id == Settings.hubId } ?: return null
            Diag.i("компьютер нашёлся по новому адресу")
            Settings.hubAddress = moved.address
            return runCatching {
                call("POST", "http://${moved.address}/sync", body, headers, TIMEOUT_MS)
            }.getOrNull()
        }
    }

    // ── «Мастерская» ─────────────────────────────────────────────────────────

    /** Попросить компьютер разделить трек на части; null — не достучались. */
    suspend fun partsStart(id: String): JSONObject? = withContext(Dispatchers.IO) { parts("POST", id) }

    /** Разделён ли трек и насколько: `{done}`, `{progress}`, `{error}`, `{cancelled}`. Блокирует. */
    fun partsState(id: String): JSONObject? = parts("GET", id)

    fun partsCancel(id: String) { scope.launch { parts("DELETE", id) } }

    private fun parts(method: String, id: String): JSONObject? = runCatching {
        if (!paired) return null
        val (code, json) = call(method, "http://${Settings.hubAddress}/phone/parts/$id", null, mapOf(TOKEN_HEADER to Settings.hubToken), TIMEOUT_MS)
        when (code) {
            200 -> json
            404 -> JSONObject().put("error", tr("приложение на компьютере старое — обновите его"))
            else -> JSONObject().put("error", tr("Компьютер ответил {код ответа}", "код ответа" to code))
        }
    }.getOrNull()

    /** Часть трека — в файл. Блокирует. */
    fun stem(id: String, n: Int, to: File, progress: (Float) -> Unit) {
        download("/phone/stems/$id/$n", to, progress) ?: throw IOException(tr("компьютер не отвечает"))
    }

    /**
     * Готовый звук правки с компьютера: его части трека здесь не нужны.
     * Нет связи или он там не собран — null. Блокирует.
     */
    fun readyEdit(id: String, key: String, dir: File): EditFile.Ready? {
        if (!paired) return null
        val tmp = File(dir, "$id~$key.part")
        return try {
            val name = download("/phone/edit/$id~$key", tmp) {} ?: return null
            val r = EditFile.parse("$name.wav")?.takeIf { it.id == id && it.key == key } ?: return null
            // Имя обещает столько отсчётов — столько и должно приехать
            val whole = r.body == 0L || tmp.length() == EditFile.HEAD + (r.intro + r.body) * EditFile.FRAME
            if (whole && tmp.renameTo(r.file(dir))) r else null
        } catch (e: IOException) {
            Diag.w("$id — готовая правка с компьютера не приехала: ${Diag.cause(e)}")
            null
        } finally {
            tmp.delete()
        }
    }

    /** @return заголовок `x-lazy-name`; null — компьютера нет на связи или файла там нет */
    private fun download(path: String, to: File, progress: (Float) -> Unit): String? {
        val conn = (URL("http://${Settings.hubAddress}$path").openConnection() as HttpURLConnection).apply {
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS * 3
            setRequestProperty(TOKEN_HEADER, Settings.hubToken)
        }
        try {
            val code = try { conn.responseCode } catch (e: IOException) { return null }
            if (code != 200) return null
            val total = conn.contentLengthLong
            var got = 0L
            conn.inputStream.use { input ->
                to.outputStream().use { out ->
                    val buf = ByteArray(1 shl 16)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        got += n
                        if (total > 0) progress(got.toFloat() / total)
                    }
                }
            }
            if (total in 0 until got || got < total) throw IOException("приехало $got байт из $total")
            return conn.getHeaderField("x-lazy-name").orEmpty()
        } finally {
            conn.disconnect()
        }
    }

    private fun call(
        method: String,
        url: String,
        body: JSONObject?,
        headers: Map<String, String>?,
        timeout: Int
    ): Pair<Int, JSONObject?> {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = timeout
            readTimeout = timeout * 3
            headers?.forEach { (k, v) -> setRequestProperty(k, v) }
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
        }
        try {
            if (body != null) conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            val json = runCatching { JSONObject(text) }.getOrNull()
            if (code == 200 && json != null && json.optInt("version", WIRE) > WIRE) {
                return NEWER to null
            }
            return code to json
        } finally {
            conn.disconnect()
        }
    }

    /** Имя, которое увидит компьютер: «Galaxy S23», а не «SM-S911B». */
    private fun device(): String {
        val named = runCatching {
            android.provider.Settings.Global.getString(App.instance.contentResolver, "device_name")
        }.getOrNull()
        return named?.takeIf { it.isNotBlank() } ?: "${Build.MANUFACTURER} ${Build.MODEL}".trim()
    }
}

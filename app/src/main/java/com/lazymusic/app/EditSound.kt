package com.lazymusic.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.concurrent.thread
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Разбор звука штатным декодером — для сохранения в файл ([Export]) и «Мастерской». */
object AudioDecode {

    private const val TIMEOUT_US = 1_000L

    /**
     * @param format частота и число каналов — один раз, до первого звука
     * @param chunk отсчёты −1…1, каналы вперемежку, и доля пройденного 0…1
     */
    fun run(source: File, format: (Int, Int) -> Unit, chunk: (FloatArray, Float) -> Unit) {
        val ex = MediaExtractor()
        var dec: MediaCodec? = null
        try {
            ex.setDataSource(source.path)
            val ti = (0 until ex.trackCount).firstOrNull {
                ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty().startsWith("audio/")
            } ?: throw IOException(tr("в файле нет звука"))
            ex.selectTrack(ti)
            val inFmt = ex.getTrackFormat(ti)
            val durationUs = if (inFmt.containsKey(MediaFormat.KEY_DURATION)) inFmt.getLong(MediaFormat.KEY_DURATION) else 0L
            val d = MediaCodec.createDecoderByType(inFmt.getString(MediaFormat.KEY_MIME)!!).also { dec = it }
            d.configure(inFmt, null, null, 0)
            d.start()

            var floatPcm = false
            var fed = false
            var done = false
            var share = 0f
            val info = MediaCodec.BufferInfo()
            while (!done) {
                var moved = false
                while (!fed) {
                    val i = d.dequeueInputBuffer(0)
                    if (i < 0) break
                    val n = ex.readSampleData(d.getInputBuffer(i)!!, 0)
                    if (n < 0) {
                        d.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        fed = true
                    } else {
                        d.queueInputBuffer(i, 0, n, ex.sampleTime, 0)
                        ex.advance()
                    }
                    moved = true
                }
                while (!done) {
                    val o = d.dequeueOutputBuffer(info, if (moved) 0 else TIMEOUT_US)
                    if (o == MediaCodec.INFO_TRY_AGAIN_LATER) break
                    moved = true
                    if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val f = d.outputFormat
                        val channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        if (channels !in 1..2) throw IOException(tr("каналов {каналов} — так не умею", "каналов" to channels))
                        floatPcm = f.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                            f.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                        format(f.getInteger(MediaFormat.KEY_SAMPLE_RATE), channels)
                    }
                    if (o < 0) continue
                    val buf = d.getOutputBuffer(o)!!.order(ByteOrder.nativeOrder())
                    buf.position(info.offset)
                    buf.limit(info.offset + info.size)
                    val samples = info.size / (if (floatPcm) 4 else 2)
                    if (durationUs > 0) share = max(share, (info.presentationTimeUs.toFloat() / durationUs).coerceIn(0f, 1f))
                    if (samples > 0) {
                        val f = FloatArray(samples)
                        if (floatPcm) buf.asFloatBuffer().get(f)
                        else {
                            val sh = ShortArray(samples)
                            buf.asShortBuffer().get(sh)
                            for (k in 0 until samples) f[k] = sh[k] / 32768f
                        }
                        chunk(f, share)
                    }
                    d.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) done = true
                }
            }
        } finally {
            dec?.let { runCatching { it.stop() }; it.release() }
            ex.release()
        }
    }
}

/** Записи, с которыми работает «Мастерская»: файл с отсчётами, отображённый в память. */
object EditSound {

    /** Столько места телефону оставляем. */
    const val LEAVE = 300L shl 20

    /** Запись из файла отсчётов: 16 бит, стерео, 44,1 кГц; [skip] — заголовок. */
    fun map(file: File, skip: Long = 0): Pcm = RandomAccessFile(file, "r").use { f ->
        val len = (f.length() - skip) / 4 * 4
        if (len <= 0 || len > Int.MAX_VALUE) throw IOException(tr("звук не открылся"))
        // Отображение живёт и после закрытия файла, и после его удаления
        Pcm(f.channel.map(FileChannel.MapMode.READ_ONLY, skip, len).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer())
    }

    /**
     * Трек целиком — отсчётами во временный файл в [dir]: из скачанного,
     * запаса, а нет — из сети, как плеер. Файл сразу удаляется с глаз:
     * место освободится, когда запись станет не нужна.
     *
     * @param progress доля; вернёт false — бросаем
     */
    fun open(context: Context, id: String, dir: File, progress: (Float) -> Boolean): Pcm {
        dir.mkdirs()
        val mark = System.nanoTime()
        val fetched = File(dir, "source-$mark")
        val raw = File(dir, "raw-$mark.pcm")
        val even = File(dir, "even-$mark.pcm")
        fun go(share: Float) { if (!progress(share)) throw Stopped() }
        try {
            val source = Cache.find(context, id) ?: Stash.find(context, id)
                ?: fetched.also { f -> Export.fetch(context, id, f) { go(it * 0.4f) } }
            var rate = 0
            var channels = 2
            var turn = 0
            raw.outputStream().buffered(1 shl 16).use { out ->
                AudioDecode.run(source, { r, c -> rate = r; channels = c }) { f, share ->
                    val n = f.size / channels
                    val b = ByteBuffer.allocate(n * 4).order(ByteOrder.LITTLE_ENDIAN)
                    for (i in 0 until n) for (c in 0..1) {
                        val v = f[i * channels + if (channels > 1) c else 0]
                        b.putShort((v * 32768f).roundToInt().coerceIn(-32768, 32767).toShort())
                    }
                    out.write(b.array())
                    // Минута — 10 МБ: без места телефон портит уже не только наше
                    if (turn++ % 64 == 0 && dir.usableSpace < LEAVE) throw IOException(tr("на телефоне мало места"))
                    go(0.4f + share * 0.5f)
                }
            }
            val pcm = map(raw)
            if (rate == Recipe.RATE) return pcm.also { go(1f) }
            resample(pcm, rate, even) { go(0.9f + it * 0.1f) }
            return map(even)
        } finally {
            fetched.delete(); raw.delete(); even.delete()
        }
    }

    /** Всё считается в 44,1 кГц, а Opus с YouTube — всегда 48. */
    private fun resample(src: Pcm, rate: Int, out: File, progress: (Float) -> Unit) {
        val step = rate.toDouble() / Recipe.RATE
        val sinc = Sinc(step)
        val total = floor(src.frames / step).toInt()
        val block = 8192
        out.outputStream().use { o ->
            var at = 0
            while (at < total) {
                val n = min(block, total - at)
                val b = ByteBuffer.allocate(n * 4).order(ByteOrder.LITTLE_ENDIAN)
                for (k in 0 until n) {
                    val x = (at + k) * step
                    val i = floor(x).toInt()
                    val row = ((x - i) * Sinc.PHASES).roundToInt() * Sinc.TAPS
                    var l = 0f
                    var r = 0f
                    for (t in 0 until Sinc.TAPS) {
                        val c = sinc.table[row + t]
                        val f = i - Sinc.TAPS / 2 + 1 + t
                        l += c * src.get(f, 0)
                        r += c * src.get(f, 1)
                    }
                    b.putShort((l * 32768f).roundToInt().coerceIn(-32768, 32767).toShort())
                    b.putShort((r * 32768f).roundToInt().coerceIn(-32768, 32767).toShort())
                }
                o.write(b.array())
                at += n
                progress(at.toFloat() / total)
            }
        }
    }

    /** Огибающая волны с шагом в [STEP] отсчётов: мин, макс, мин, макс… */
    fun peaks(p: Pcm): FloatArray {
        val n = (p.frames + STEP - 1) / STEP
        val out = FloatArray(n * 2)
        for (i in 0 until n) {
            var lo = 0f
            var hi = 0f
            for (k in i * STEP until min(p.frames, (i + 1) * STEP)) {
                val v = (p.get(k, 0) + p.get(k, 1)) / 2
                if (v < lo) lo = v
                if (v > hi) hi = v
            }
            out[i * 2] = lo
            out[i * 2 + 1] = hi
        }
        return out
    }

    const val STEP = 256
}

/** Работу бросили: ушли со страницы или нажали «Отмена». */
class Stopped : IOException("остановлено")

/**
 * Живой звук «Мастерской»: играет цепочку [EditGraph] прямо из рецепта,
 * мимо плеера. Рецепт меняют на ходу — слышно через долю секунды.
 */
class EditPlayer(private val context: Context, private val onStop: () -> Unit) {

    /** Что звучит: поток, дорожка и цепочка — новые на каждый запуск. */
    private inner class Voice(val graph: EditGraph) {
        @Volatile var stop = false
        val rate = Recipe.RATE
        val track: AudioTrack = AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(
                AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build()
            )
            .setBufferSizeInBytes(
                max(EditGraph.BLOCK * 3 * 8, AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_FLOAT))
            )
            .build()

        /** Где в исходном треке начинался каждый кусок: кадр дорожки → секунды. */
        private val marks = ArrayDeque<Pair<Long, Double>>()

        fun mark(frame: Long, at: Double) = synchronized(marks) {
            marks.addLast(frame to at)
            while (marks.size > 64) marks.removeFirst()
        }

        /** Дорожку остановили доигрывать: сколько к тому времени прозвучало и когда это было. */
        @Volatile private var tail: Pair<Long, Long>? = null

        /** Сколько кадров прозвучало. У остановленной дорожки счётчик — ноль, дальше считаем по часам. */
        private fun head(): Long? = tail?.let { (n, t) -> n + (SystemClock.elapsedRealtime() - t) * rate / 1000 }
            ?: runCatching { track.playbackHeadPosition.toLong() and 0xffffffffL }.getOrNull()

        /** Место, которое сейчас слышно. */
        fun place(): Double? = synchronized(marks) {
            val head = head() ?: return null
            marks.lastOrNull { it.first <= head }?.let { (f, at) -> at + (head - f).toDouble() / rate * graph.recipe.speed }
        }

        /** Замолчать сразу, не дожидаясь, пока доиграет отданное дорожке. */
        fun hush() {
            stop = true
            runCatching { track.pause() }
        }

        fun start() {
            track.play()
            thread(name = "lazy-studio", priority = Thread.MAX_PRIORITY) {
                val block = FloatArray(EditGraph.BLOCK * 2)
                var frame = 0L
                var lost = false
                while (!stop && !lost) {
                    val at = graph.place()
                    val n = graph.next(block)
                    if (n == 0) break
                    mark(frame, at)
                    // Громче предела дорожка сама срежет; хрипеть при этом незачем
                    for (i in 0 until n * 2) block[i] = block[i].coerceIn(-1f, 1f)
                    var put = 0
                    while (put < n * 2 && !stop && !lost) {
                        val w = track.write(block, put, n * 2 - put, AudioTrack.WRITE_BLOCKING)
                        if (w <= 0) { lost = true; break }
                       
                        put += w
                    }
                    frame += n
                }
                // Устройство пропало (lost) — доигрывать не на чем
                if (stop || lost) runCatching { track.pause(); track.flush() }
                else {
                    // Доиграть то, что уже отдано
                    tail = (head() ?: frame) to SystemClock.elapsedRealtime()
                    runCatching { track.stop() }
                    while (!stop && (head() ?: frame) < frame) Thread.sleep(30)
                }
                track.release()
                if (!stop) main.post { if (voice === this@Voice) { halt(); onStop() } }
            }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
    private val audio = context.getSystemService(AudioManager::class.java)
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(attributes)
        // Звонок или другой плеер — замолкаем, как обычный плеер
        .setOnAudioFocusChangeListener({ if (it < 0 && it != AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) { halt(); onStop() } }, main)
        .build()

    /** Наушники выдернули. */
    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) { halt(); onStop() }
    }
    private var held = false
    private var voice: Voice? = null

    val playing: Boolean get() = voice != null
    fun place(): Double? = voice?.place()

    /** Рецепт поменяли: скорость, тон, эхо и громкость частей — на ходу. */
    fun retune(r: Recipe) { voice?.graph?.recipe = r }

    fun start(graph: EditGraph) {
        voice?.hush()
        if (!held) {
            if (audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) { voice = null; onStop(); return }
            ContextCompat.registerReceiver(
                context, noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), ContextCompat.RECEIVER_NOT_EXPORTED
            )
            held = true
        }
        voice = Voice(graph).also { it.start() }
    }

    fun halt() {
        voice?.hush()
        voice = null
        if (!held) return
        held = false
        audio.abandonAudioFocusRequest(focus)
        runCatching { context.unregisterReceiver(noisy) }
    }
}

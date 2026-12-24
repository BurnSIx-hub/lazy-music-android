package com.lazymusic.app

import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.systemGestureExclusion
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.ZoomOutMap
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Готовые настройки скорости: что меняют в рецепте. */
private class Preset(val title: String, val speed: Double, val tape: Boolean, val echo: Double) {
    fun on(r: Recipe) = Recipe.near(r.speed, speed) && r.tape == tape && Recipe.near(r.echo, echo) && (tape || Recipe.near(r.pitch, 0.0))
}

private val PRESETS = listOf(
    Preset(trKey("Обычная"), 1.0, false, 0.0),
    Preset("Slowed + reverb", 0.85, true, 0.35),
    Preset("Nightcore", 1.25, true, 0.0)
)

private val PARTS = listOf(trKey("Ударные"), trKey("Бас"), trKey("Остальное"), trKey("Голос"))

/** Минуты, секунды и сотые: 1:23.45. */
private fun stamp(s: Double): String {
    val c = (max(0.0, s) * 100).roundToInt()
    return "${c / 6000}:${(c / 100 % 60).toString().padStart(2, '0')}.${(c % 100).toString().padStart(2, '0')}"
}

private fun unstamp(text: String): Double? {
    val m = Regex("""\s*(?:(\d+):)?(\d+(?:[.,]\d+)?)\s*""").matchEntire(text) ?: return null
    return (m.groupValues[1].toDoubleOrNull() ?: 0.0) * 60 + m.groupValues[2].replace(',', '.').toDouble()
}

private fun percent(v: Double) = "${(v * 100).roundToInt()}%"

@Composable
private fun seconds(v: Double) = tr("{секунды} с", "секунды" to ((v * 10).roundToInt() / 10.0).let { if (it % 1 == 0.0) it.toInt() else it })

/** Страница «Мастерской» — поверх всего приложения. */
@UnstableApi
@Composable
fun StudioScreen(s: StudioSession, host: PlayerHost) {
    var asking by remember { mutableStateOf(false) }
    val leave = { if (!s.safe) asking = true else Studio.close() }
    BackHandler { leave() }

    // Включили плеер — мастерская замолкает
    LaunchedEffect(host.playing) { if (host.playing && s.live) s.pause() }
    LaunchedEffect(s.live) { while (s.live) withFrameNanos { s.follow() } }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding()) {
            Head(s, leave)
            when {
                s.error != null -> Notice(tr("Звук не открылся: {причина}", "причина" to s.error))
                s.sound == null -> Column(Modifier.fillMaxWidth().padding(24.dp)) {
                    Text(tr("Открываю звук…"), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    LinearProgressIndicator(progress = { s.opening }, modifier = Modifier.fillMaxWidth().padding(top = 10.dp))
                }
                else -> {
                    // Телефон лёг — высоты на всё не хватает: волна листается вместе с разделами
                    val low = LocalConfiguration.current.screenHeightDp < 480
                    if (!low) {
                        Wave(s)
                        Transport(s, host)
                    }
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                        if (low) {
                            // Пониже: за волну страницу не потянуть, под ней нужно место
                            Wave(s, 116.dp)
                            Transport(s, host)
                        }
                        Column(Modifier.padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Trim(s)
                            Loop(s, host)
                            Speed(s)
                            Parts(s)
                            Spacer(Modifier.height(4.dp))
                        }
                    }
                    Foot(s)
                }
            }
            PlaqueHost()
        }
    }

    if (asking) AlertDialog(
        onDismissRequest = { asking = false },
        title = { Text(tr("Сохранить правки?")) },
        text = { Text(s.track.title) },
        confirmButton = {
            TextButton(onClick = { asking = false; s.save { if (Studio.session === s && !s.dirty) Studio.close() } }) { Text(tr("Сохранить")) }
        },
        dismissButton = {
            Row {
                TextButton(onClick = { asking = false }) { Text(tr("Отмена")) }
                TextButton(onClick = { asking = false; Studio.close() }) { Text(tr("Не сохранять")) }
            }
        }
    )
}

@UnstableApi
@Composable
private fun Head(s: StudioSession, leave: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = leave) { Icon(Icons.Default.ArrowBack, contentDescription = tr("Назад")) }
        Column(Modifier.weight(1f)) {
            Text(tr("Мастерская"), style = MaterialTheme.typography.titleLarge)
            Text(
                listOf(artistOf(s.track.artist), s.track.title).filter { it.isNotBlank() }.joinToString(" — "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (s.sound != null) IconButton(onClick = s::export) { Icon(Icons.Default.Download, contentDescription = tr("Скачать M4A")) }
    }
}

@UnstableApi
@Composable
private fun Transport(s: StudioSession, host: PlayerHost) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        FilledIconButton(onClick = { s.toggle(host) }, modifier = Modifier.size(48.dp)) {
            Icon(
                if (s.live) Icons.Default.Pause else Icons.Default.PlayArrow,
                contentDescription = if (s.live) tr("Пауза") else tr("Играть")
            )
        }
        Text(
            "${stamp(s.at)} / ${stamp(if (s.recipe.loop) s.plan.lb else s.end)}",
            style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
            maxLines = 1,
            modifier = Modifier.weight(1f)
        )
        if (s.to - s.from < s.dur - 0.01) IconButton(onClick = { s.show(0.0, s.dur) }) {
            Icon(Icons.Default.ZoomOutMap, contentDescription = tr("Показать весь трек"))
        }
        // На узком экране подпись отбирала место у времени
        if (s.recipe.loop && !s.finding) if (LocalConfiguration.current.screenWidthDp < 400) IconButton(onClick = { s.seam(host) }) {
            Icon(Icons.Default.Repeat, contentDescription = tr("Послушать стык"))
        } else OutlinedButton(onClick = { s.seam(host) }) {
            Icon(Icons.Default.Repeat, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(tr("Послушать стык"), maxLines = 1)
        }
    }
}

/** Сохранить и «Вернуть как было» — всегда под рукой. */
@UnstableApi
@Composable
private fun Foot(s: StudioSession) {
    Surface(tonalElevation = 2.dp) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            val busy = s.saving
            if (busy == null && (s.saved != null || !s.recipe.blank)) TextButton(onClick = s::revert) {
                Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(tr("Вернуть как было"), maxLines = 1)
            }
            Spacer(Modifier.weight(1f))
            Button(onClick = { s.save() }, enabled = busy == null && s.dirty) {
                if (busy != null) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                else Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(if (busy != null) tr("Собираю… {проценты}", "проценты" to percent(busy.toDouble())) else tr("Сохранить"), maxLines = 1)
            }
        }
    }
}

// ── Разделы ──────────────────────────────────────────────────────────────────

@Composable
private fun Part(title: String, side: @Composable () -> Unit = {}, body: @Composable ColumnScope.() -> Unit) {
    Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp)) {
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                side()
            }
            body()
        }
    }
}

@Composable
private fun Tip(text: String) = Text(
    text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
    modifier = Modifier.padding(bottom = 6.dp)
)

@UnstableApi
@Composable
private fun Trim(s: StudioSession) = Part(tr("Обрезка"), { TextButton(onClick = s::cutSilence) { Text(tr("Убрать тишину")) } }) {
    val r = s.recipe
    TimeField(tr("Начало"), r.a) { s.trimStart(it); s.again() }
    TimeField(tr("Конец"), s.end) { s.trimEnd(it); s.again() }
    Spacer(Modifier.height(6.dp))
    Knob(tr("Нарастание"), r.fi, 0.0, 10.0, 0.1, 0.0, seconds(r.fi)) { v -> s.cut { copy(fi = v) } }
    Knob(tr("Затухание"), r.fo, 0.0, 10.0, 0.1, 0.0, seconds(r.fo)) { v -> s.cut { copy(fo = v) } }
    if (r.loop && r.fo > 0) Tip(tr("У петли нет конца: затухание будет только в скачанном файле."))
}

@UnstableApi
@Composable
private fun Loop(s: StudioSession, host: PlayerHost) = Part(tr("Петля"), {
    val name = tr("Играть по кругу")
    Switch(s.recipe.loop, onCheckedChange = s::loop, enabled = !s.finding, modifier = Modifier.semantics { contentDescription = name })
}) {
    val on = s.recipe.loop && !s.finding
    if (on) {
        Tip(tr("Круг {длина}, дальше — снова с начала петли, без щелчка.", "длина" to formatTime(s.plan.body * 1000 / Recipe.RATE)))
        TimeField(tr("Начало петли"), s.plan.la) { s.loopStart(it); if (s.live) s.again() }
        TimeField(tr("Конец петли"), s.plan.lb) { s.loopEnd(it); if (s.live) s.again() }
        Spacer(Modifier.height(6.dp))
    } else Tip(tr("Кусок трека играет без конца и без щелчка на стыке — для боя или сцены."))
    if (s.recipe.loop || s.finding) OutlinedButton(
        onClick = { if (s.loops.size > 1) s.nextLoop() else s.findLoops() }, enabled = !s.finding
    ) {
        when {
            s.finding -> CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            s.loops.size > 1 -> Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
            else -> Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(18.dp))
        }
        Spacer(Modifier.width(8.dp))
        Text(
            when {
                s.finding -> tr("Подбираю петлю…")
                s.loops.size > 1 -> tr("Другой вариант ({номер} из {всего})", "номер" to s.loopAt + 1, "всего" to s.loops.size)
                else -> tr("Подобрать петлю")
            }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@UnstableApi
@Composable
private fun Speed(s: StudioSession) = Part(tr("Скорость и тон")) {
    val r = s.recipe
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (p in PRESETS) FilterChip(
            selected = p.on(r),
            onClick = { s.tune { copy(speed = p.speed, pitch = 0.0, tape = p.tape, echo = p.echo) } },
            label = { Text(tr(p.title)) }
        )
    }
    Knob(tr("Скорость"), r.speed, 0.5, 1.5, 0.01, 1.0, percent(r.speed)) { v -> s.tune { copy(speed = v) } }
    val pitch = if (r.tape) 12 * log2(r.speed) else r.pitch
    Knob(tr("Тон"), pitch, -12.0, 12.0, 0.5, 0.0, Edits.signed(pitch)) { v -> s.tune { copy(tape = false, pitch = v) } }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(tr("Тон вместе со скоростью"), style = MaterialTheme.typography.bodyMedium)
            Tip(tr("Как у пластинки: медленнее — ниже"))
        }
        val name = tr("Тон вместе со скоростью")
        Switch(r.tape, onCheckedChange = { s.tune { copy(tape = it) } }, modifier = Modifier.semantics { contentDescription = name })
    }
    Knob(tr("Эхо"), r.echo, 0.0, 1.0, 0.01, 0.0, percent(r.echo)) { v -> s.tune { copy(echo = v) } }
}

@UnstableApi
@Composable
private fun Parts(s: StudioSession) = Part(tr("Части трека")) {
    val share = s.splitting
    val voice = tr("Убрать голос")
    Row(Modifier.padding(bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(voice, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Switch(
            s.voiceOff, onCheckedChange = s::voice, enabled = Hub.paired || s.parts != null || s.voiceOff,
            modifier = Modifier.semantics { contentDescription = voice }
        )
    }
    when {
        share != null -> {
            Tip(tr("Компьютер делит трек на части: {проценты}", "проценты" to percent(share.toDouble())))
            LinearProgressIndicator(progress = { share }, modifier = Modifier.fillMaxWidth())
            TextButton(onClick = s::cancelSplit) { Text(tr("Отмена")) }
        }
        s.parts != null -> PARTS.forEachIndexed { i, name ->
            val v = s.recipe.parts?.getOrNull(i) ?: 1.0
            Knob(tr(name), v, 0.0, 1.5, 0.01, 1.0, percent(v)) { s.part(i, it) }
        }
        !Hub.paired -> Tip(tr("Громкость ударных, баса, голоса и остального — по отдельности. Трек делит нейросеть на компьютере: сопрягите с ним телефон в «Настройки → Сопряжение»."))
        else -> {
            Tip(
                if (s.recipe.touchedParts != null) tr("Громкость частей сохранена, но самих частей на телефоне уже нет. Чтобы слышать и менять их здесь, разделите трек ещё раз.")
                else tr("Нейросеть на компьютере разделит трек на ударные, бас, голос и остальное — громкость каждой части можно менять отдельно. Компьютер должен быть включён и в той же сети. Занимает от полуминуты до нескольких минут.")
            )
            OutlinedButton(onClick = s::split) { Text(tr("Разделить на части")) }
        }
    }
}

// ── Ручки ────────────────────────────────────────────────────────────────────

/** Ползунок с подписью и числом; сдвинутый — с кнопкой «как было». */
@Composable
private fun Knob(label: String, value: Double, min: Double, max: Double, step: Double, zero: Double, text: String, set: (Double) -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.heightIn(min = 32.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            if (abs(value - zero) > step / 2) IconButton(onClick = { set(zero) }, modifier = Modifier.size(32.dp)) {
                Icon(Icons.Default.Refresh, contentDescription = tr("Как было"), modifier = Modifier.size(16.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Slider(
            value = value.toFloat().coerceIn(min.toFloat(), max.toFloat()),
            onValueChange = { set(((it / step).roundToInt() * step * 1000).roundToInt() / 1000.0) },
            valueRange = min.toFloat()..max.toFloat(),
            modifier = Modifier.height(36.dp).semantics { contentDescription = label }
        )
    }
}

/** Время: нажать и набрать или кнопками по сотой секунды (держать — быстрее). */
@Composable
private fun TimeField(label: String, value: Double, set: (Double) -> Unit) {
    var typing by remember { mutableStateOf(false) }
    val now by rememberUpdatedState(value)
    val put by rememberUpdatedState(set)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Nudge(Icons.Default.Remove, tr("Раньше")) { put(now - it) }
        Text(
            stamp(value),
            style = MaterialTheme.typography.bodyLarge.copy(fontFeatureSettings = "tnum"),
            modifier = Modifier.clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceContainerHighest)
                .clickable { typing = true }.padding(horizontal = 12.dp, vertical = 8.dp)
        )
        Nudge(Icons.Default.Add, tr("Позже")) { put(now + it) }
    }
    if (!typing) return
    var text by remember { mutableStateOf(stamp(value)) }
    val done = { unstamp(text)?.let { set(it); typing = false } ?: Unit }
    AlertDialog(
        onDismissRequest = { typing = false },
        title = { Text(label) },
        text = {
            OutlinedTextField(
                value = text, onValueChange = { text = it }, singleLine = true, isError = unstamp(text) == null,
                supportingText = { Text(tr("Минуты, секунды и сотые: 1:23.45")) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { done() })
            )
        },
        confirmButton = { TextButton(onClick = done, enabled = unstamp(text) != null) { Text(tr("Готово")) } },
        dismissButton = { TextButton(onClick = { typing = false }) { Text(tr("Отмена")) } }
    )
}

@Composable
private fun Nudge(icon: ImageVector, name: String, move: (Double) -> Unit) {
    val scope = rememberCoroutineScope()
    val go by rememberUpdatedState(move)
    // Держали — кнопка уже сработала сама, и отпускание не в счёт
    var ran by remember { mutableStateOf(false) }
    Box(
        Modifier.size(44.dp).clip(CircleShape).semantics { contentDescription = name }
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    ran = false
                    val held = scope.launch {
                        delay(400)
                        ran = true
                        var step = 0.01
                        while (true) {
                            go(step)
                            delay(60)
                            step = min(0.1, step * 1.06)
                        }
                    }
                    do {
                        val e = awaitPointerEvent()
                        // Начали листать страницу — это не нажатие. Страница забирает
                        // движение после нас, поэтому смотрим на последнем проходе
                        if (!ran && awaitPointerEvent(PointerEventPass.Final).changes.any { it.isConsumed }) break
                        // А держим — страница пусть стоит
                        if (ran) e.changes.forEach { if (it.positionChanged()) it.consume() }
                    } while (e.changes.any { it.pressed })
                    held.cancel()
                }
            }
            .clickable { if (!ran) go(0.01) },
        contentAlignment = Alignment.Center
    ) { Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp)) }
}

// ── Волна ────────────────────────────────────────────────────────────────────

private enum class Hold { START, END, LOOP_START, LOOP_END, PLACE, ZOOM }

/** Высота полоски сверху, где живут флажки петли, и снизу — где время. */
private val TOP = 28.dp
private val RULER = 18.dp

/** Столбики волны: мин и макс на каждый шаг экрана. */
private fun columns(s: StudioSession, from: Double, to: Double, n: Int): FloatArray {
    val out = FloatArray(n * 2)
    val pcm = s.sound ?: return out
    val per = (to - from) * Recipe.RATE / n
    for (x in 0 until n) {
        val start = from * Recipe.RATE + x * per
        var lo = 0f
        var hi = 0f
        if (per >= EditSound.STEP) {
            val i = floor(start / EditSound.STEP).toInt()
            for (k in i until min(s.peaks.size / 2, i + ceil(per / EditSound.STEP).toInt())) {
                lo = min(lo, s.peaks[k * 2]); hi = max(hi, s.peaks[k * 2 + 1])
            }
        } else {
            // Вблизи огибающей мало — берём сами отсчёты
            val i = start.toInt()
            for (k in i until i + max(1, ceil(per).toInt())) {
                val v = (pcm.get(k, 0) + pcm.get(k, 1)) / 2
                lo = min(lo, v); hi = max(hi, v)
            }
        }
        out[x * 2] = lo
        out[x * 2 + 1] = hi
    }
    return out
}

private fun DrawScope.strokes(c: FloatArray, y0: Float, h: Float, tone: (Float) -> Color) {
    val n = c.size / 2
    val w = size.width / n
    val mid = y0 + h / 2
    for (x in 0 until n) {
        val top = mid - c[x * 2 + 1] * h / 2
        drawRect(tone(x.toFloat() / n), Offset(x * w, top), Size(w * 0.7f, max(1f, (c[x * 2 + 1] - c[x * 2]) * h / 2)))
    }
}

@UnstableApi
@Composable
private fun Wave(s: StudioSession, tall: Dp = 168.dp) {
    val text = MaterialTheme.colorScheme.onSurface
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val faint = MaterialTheme.colorScheme.outlineVariant
    val accent = MaterialTheme.colorScheme.primary
    val measurer = rememberTextMeasurer()
    val label = TextStyle(fontSize = 10.sp, color = muted.copy(alpha = 0.8f), fontFamily = Fonts.text)
    var hold by remember { mutableStateOf<Hold?>(null) }
    val name = tr("Волна трека: ведите пальцем, чтобы перемотать, двумя — чтобы приблизить")

    val cache = remember(s) { Columns(s) }
    Canvas(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp).height(tall)
            .clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.surfaceContainer)
            .semantics { contentDescription = name }
            // Ручки стоят у краёв экрана, где система ждёт жест «Назад»
            .systemGestureExclusion()
            .pointerInput(s) {
                // Спрашиваем каждый раз: экран поворачивают
                fun w() = size.width.toFloat()
                fun high() = size.height
                val top = TOP.toPx()
                fun xOf(t: Double) = ((t - s.from) / (s.to - s.from) * w().toDouble()).toFloat()
                fun secOf(x: Float) = s.from + x.toDouble() / w() * (s.to - s.from)
                val reach = 28.dp.toPx()

                /** Что под пальцем: ближайшая ручка или просто место. */
                fun grab(o: Offset): Hold {
                    val near = buildList {
                        if (s.recipe.loop && !s.finding && o.y < top * 1.6f) {
                            add(Hold.LOOP_START to abs(o.x - xOf(s.plan.la) - 8.dp.toPx()))
                            add(Hold.LOOP_END to abs(o.x - xOf(s.plan.lb) + 8.dp.toPx()))
                        } else if (o.y > high() * 0.55f) {
                            add(Hold.START to abs(o.x - xOf(s.recipe.a) - 8.dp.toPx()))
                            add(Hold.END to abs(o.x - xOf(s.end) + 8.dp.toPx()))
                        }
                    }.minByOrNull { it.second }
                    return near?.takeIf { it.second < reach }?.first ?: Hold.PLACE
                }

                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    var mode = grab(down.position)
                    val first = mode
                    var dropped = false
                    hold = mode
                    val wasLive = s.live
                    // Палец накрывает ручку сбоку — тянем от того места, где взяли
                    val off = when (mode) {
                        Hold.START -> xOf(s.recipe.a) - down.position.x
                        Hold.END -> xOf(s.end) - down.position.x
                        Hold.LOOP_START -> xOf(s.plan.la) - down.position.x
                        Hold.LOOP_END -> xOf(s.plan.lb) - down.position.x
                        else -> 0f
                    }
                    fun move(x: Float) {
                        val v = secOf(x + off)
                        when (mode) {
                            Hold.START -> s.trimStart(v)
                            Hold.END -> s.trimEnd(v)
                            Hold.LOOP_START -> s.loopStart(v)
                            Hold.LOOP_END -> s.loopEnd(v)
                            Hold.PLACE -> { if (s.live) s.pause(); s.seek(v) }
                            Hold.ZOOM -> Unit
                        }
                    }
                    var moved = false
                    val was = s.at
                    while (true) {
                        val e = awaitPointerEvent()
                        val fingers = e.changes.count { it.pressed }
                        if (fingers == 0) {
                            // Жест забрала система — это не нажатие
                            dropped = e.changes.any { it.isConsumed }
                            break
                        }
                        if (fingers > 1) {
                            if (mode == Hold.PLACE && moved) s.seek(was)
                            mode = Hold.ZOOM
                            hold = mode
                            val span = s.to - s.from
                            val next = (span / e.calculateZoom()).coerceIn(min(0.5, s.dur), s.dur)
                            val c = e.calculateCentroid()
                            if (c != Offset.Unspecified) {
                                val under = secOf(c.x) - e.calculatePan().x / w() * span
                                s.show(under - c.x / w() * next, next)
                            }
                        } else if (mode != Hold.ZOOM) {
                            val x = e.changes.first { it.pressed }.position.x
                            if (moved || abs(x - down.position.x) > viewConfiguration.touchSlop / 2) { moved = true; move(x) }
                        }
                        e.changes.forEach { if (it.positionChanged()) it.consume() }
                    }
                    if (mode == Hold.PLACE && !moved && !dropped) move(down.position.x)
                    hold = null
                    // Тянули ручку, и лёг второй палец — ручку всё равно подвинули
                    when (if (mode == Hold.ZOOM && moved) first else mode) {
                        Hold.PLACE -> if (wasLive) s.start(null, s.at)
                        // Двигали петлю — интересен стык, двигали край — он сам
                        Hold.LOOP_START, Hold.LOOP_END -> if (s.live && moved) s.seam(null)
                        Hold.START, Hold.END -> if (moved) s.again(0)
                        Hold.ZOOM -> if (wasLive && !s.live) s.start(null, s.at)
                    }
                }
            }
    ) {
        val r = s.recipe
        val p = s.plan
        val looped = r.loop && !s.finding
        val top = TOP.toPx()
        val body = size.height - top - RULER.toPx()
        val span = s.to - s.from
        fun x(t: Double) = ((t - s.from) / span * size.width).toFloat()

        val stop = if (looped) p.lb else s.end
        if (looped) drawRect(accent.copy(alpha = 0.16f), Offset(x(p.la), 0f), Size(x(p.lb) - x(p.la), top + body))
        strokes(cache.get(s.from, s.to, (size.width / 2.5.dp.toPx()).toInt()), top, body) { k ->
            val t = s.from + k * span
            when {
                t < p.a || t > stop -> faint
                looped && t >= p.la -> accent
                else -> muted
            }
        }

        ruler(s.from, s.to, top + body, measurer, label, faint)

        // Нарастание и затухание — ломаной
        val len = (p.b - p.a) / r.speed
        val fi = min(r.fi, len)
        val fo = if (looped) 0.0 else min(r.fo, len - fi)
        val thin = 1.5.dp.toPx()
        if (fi > 0) drawLine(text, Offset(x(p.a), top + body), Offset(x(p.a + fi * r.speed), top), thin)
        if (fo > 0) drawLine(text, Offset(x(p.b - fo * r.speed), top), Offset(x(p.b), top + body), thin)

        // Ручки: обрезка — внизу, петля — флажками сверху
        fun edge(t: Double, dir: Int, on: Boolean) {
            val at = x(t)
            val w = (if (on) 14 else 11).dp.toPx()
            val h = 40.dp.toPx()
            drawRect(text, Offset(at - 1.dp.toPx(), top), Size(2.dp.toPx(), body))
            drawRoundRect(text, Offset(if (dir > 0) at else at - w, top + body - h), Size(w, h), CornerRadius(4.dp.toPx()))
        }
        edge(r.a, 1, hold == Hold.START)
        edge(s.end, -1, hold == Hold.END)
        if (looped) {
            fun flag(t: Double, dir: Int, on: Boolean) {
                val at = x(t)
                val w = (if (on) 24 else 20).dp.toPx() * dir
                val h = 22.dp.toPx()
                val y = 2.dp.toPx()
                drawRect(accent, Offset(at - 1.dp.toPx(), 0f), Size(2.dp.toPx(), top + body))
                drawPath(Path().apply {
                    moveTo(at, y); lineTo(at + w, y); lineTo(at + w * 0.65f, y + h / 2); lineTo(at + w, y + h); lineTo(at, y + h); close()
                }, accent)
            }
            flag(p.la, 1, hold == Hold.LOOP_START)
            flag(p.lb, -1, hold == Hold.LOOP_END)
        }
        drawRect(text, Offset(x(s.at) - 0.75.dp.toPx(), top - 4.dp.toPx()), Size(1.5.dp.toPx(), body + 8.dp.toPx()))
    }

    // Полоска «весь трек» нужна, только когда приблизили
    if (s.to - s.from < s.dur - 0.01) {
        val map = remember(s) { Columns(s) }
        val glass = text.copy(alpha = 0.18f)
        Canvas(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(top = 6.dp).height(30.dp)
                .clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceContainer)
                .systemGestureExclusion()
                .pointerInput(s) {
                    awaitEachGesture {
                        var e = awaitFirstDown(requireUnconsumed = false)
                        while (true) {
                            val span = s.to - s.from
                            s.show(e.position.x / size.width * s.dur - span / 2, span)
                            e.consume()
                            e = awaitPointerEvent().changes.firstOrNull { it.pressed } ?: break
                        }
                    }
                }
        ) {
            strokes(map.get(0.0, s.dur, (size.width / 2.5.dp.toPx()).toInt()), 0f, size.height) { faint }
            drawRect(
                glass, Offset((s.from / s.dur * size.width).toFloat(), 0f),
                Size(max(3f, ((s.to - s.from) / s.dur * size.width).toFloat()), size.height)
            )
        }
    }
}

/** Столбики считаются заново, только когда сдвинули или приблизили. */
private class Columns(private val s: StudioSession) {
    private var from = -1.0
    private var to = -1.0
    private var got = FloatArray(0)
    fun get(a: Double, b: Double, n: Int): FloatArray {
        if (a != from || b != to || got.size != n * 2) { from = a; to = b; got = columns(s, a, b, max(1, n)) }
        return got
    }
}

private fun DrawScope.ruler(from: Double, to: Double, y: Float, measurer: TextMeasurer, style: TextStyle, line: Color) {
    val span = to - from
    val step = listOf(0.1, 0.5, 1.0, 5.0, 10.0, 30.0, 60.0, 120.0, 300.0).firstOrNull { it / span * size.width > 64.dp.toPx() } ?: 600.0
    var t = ceil(from / step) * step
    while (t < to) {
        val x = ((t - from) / span * size.width).toFloat()
        drawRect(line, Offset(x, y), Size(1.dp.toPx(), 4.dp.toPx()))
        val word = if (step < 1) stamp(t).dropLast(1) else formatTime((t * 1000).roundToInt().toLong())
        if (x < size.width - 34.dp.toPx()) drawText(measurer, word, Offset(x + 4.dp.toPx(), y + 2.dp.toPx()), style)
        t += step
    }
}

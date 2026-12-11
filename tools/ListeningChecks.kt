package org.guitarcompanion

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/**
 * Desktop checks for live note listening. Pass the app's assets folder as the first argument.
 * Optional second and later arguments: folders of 16 kHz mono WAV speech (work/speech-checks/make_speech.py makes one).
 * Exits with an error when a gate fails.
 */
fun main(args: Array<String>) {
    val assets = File(args.getOrElse(0) { "/home/user/lgc/app/src/main/assets" })
    judgeRules()
    phraseRules()
    sessionFlow()
    val bank = GuitarAudio.SampleBank(File(assets, "guitar").listFiles()!!.associate { file ->
        val bytes = file.readBytes()
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        file.name.removeSuffix(".pcm").toInt() to ShortArray(buffer.remaining()).also { buffer.get(it) }
    })
    val swift = SwiftGuitarPitch(File(assets, "swift-f0/model.onnx").readBytes())
    signalChecks("SwiftF0", swift, bank)
    signalChecks("YIN", YinTracker(), bank)
    phraseStream(swift, bank)
    fastPhrases(swift, bank)
    voiceChecks(swift, bank, args.drop(1).map(::File))
    println("All listening checks passed")
}

private fun judgeRules() {
    val pos = Position(2, 3) // C4 = 60
    fun kind(midi: Double, conf: Double = .9, other: Double? = null) = NoteJudge.judge(60, pos, Heard(midi, conf, other)).kind
    check(kind(60.0) == NoteJudge.Kind.CORRECT)
    check(kind(60.3) == NoteJudge.Kind.CORRECT)
    check(kind(59.5) == NoteJudge.Kind.OUT_OF_TUNE)
    check(kind(61.0) == NoteJudge.Kind.CLOSE)
    check(NoteJudge.judge(60, pos, Heard(59.0, .9)).message == "That was B. One fret higher.")
    check(NoteJudge.judge(60, pos, Heard(62.0, .9)).message == "That was D. Two frets lower.")
    check(NoteJudge.judge(60, pos, Heard(55.0, .9)).message == "That was G. Play String 2, fret 3.")
    check(kind(48.0) == NoteJudge.Kind.OCTAVE)
    check(NoteJudge.judge(60, pos, Heard(48.0, .9)).message.startsWith("Right note, one octave too low"))
    check(kind(72.0, conf = .7) == NoteJudge.Kind.UNCLEAR)
    check(kind(55.0, other = 60.1) == NoteJudge.Kind.TWO_NOTES)
    check(NoteJudge.judge(60, pos, null).kind == NoteJudge.Kind.UNCLEAR)
    println("Note verdicts: correct, out of tune, fret direction, octave, two strings, unclear")
}

private fun phraseRules() {
    val notes = listOf(60, 62, 64, 65, 67).mapIndexed { i, p -> Note(p, i * 500, 450) }
    val positions = finger(notes).positions
    fun played(vararg pitches: Int, gapAt: Int = -1) = pitches.mapIndexed { i, p ->
        PhraseJudge.Played(p.toDouble(), i * 520 + if (gapAt in 0..i) 1600 else 0)
    }
    check(PhraseJudge.judge(notes, positions, played(60, 62, 64, 65, 67)).correct)
    val wrong = PhraseJudge.judge(notes, positions, played(60, 62, 64, 66, 67))
    check(!wrong.correct && wrong.firstError == 3 && wrong.message.startsWith("Notes 1 to 3 right. Note 4 should be F")) { wrong.message }
    val missing = PhraseJudge.judge(notes, positions, played(60, 64, 65, 67))
    check(missing.firstError == 1 && missing.message.startsWith("Note 1 right. You missed note 2")) { missing.message }
    val extra = PhraseJudge.judge(notes, positions, played(60, 62, 64, 65, 67, 69))
    check(!extra.correct && extra.message.contains("extra note at the end")) { extra.message }
    val pause = PhraseJudge.judge(notes, positions, played(60, 62, 64, 65, 67, gapAt = 3))
    check(pause.correct && pause.message.contains("paused before note 4")) { pause.message }
    val offset = PhraseJudge.judge(notes.drop(2), positions.drop(2), played(64, 66, 67), firstNumber = 3)
    check(offset.message.startsWith("Note 3 right. Note 4 should be F")) { offset.message }
    println("Phrase echo: exact, wrong note, missed note, extra note, pause, numbering within the melody")
}

private fun sessionFlow() {
    val notes = listOf(64, 64, 65, 67, 67, 65, 64, 62, 60, 60, 62, 64).mapIndexed { i, p -> Note(p, i * 500, 450) }
    val fingering = finger(notes)
    val session = ListeningSession(fingering.notes, fingering.positions)
    check(session.phrases.flatMap { it.toList() } == notes.indices.toList() && session.phrases.all { it.count() in 3..6 })
    var step = session.start()
    fun right(i: Int) = ListeningSession.Pluck(Heard(fingering.notes[i].pitch.toDouble(), .95), 0)
    var guard = 0
    while (!step.finished && guard++ < 200) {
        val listen = checkNotNull(step.listen)
        step = if (session.stage == ListeningSession.Stage.NOTE) session.heard(listOf(right(session.current)))
        else {
            val range = if (session.stage == ListeningSession.Stage.WHOLE) notes.indices else session.phrases[session.phrase]
            check(listen.notes == range.count())
            session.heard(range.map { ListeningSession.Pluck(Heard(fingering.notes[it].pitch.toDouble(), .95), (it - range.first) * 500) })
        }
    }
    check(step.finished && step.status.contains("12 of 12")) { step.status }

    val again = ListeningSession(fingering.notes, fingering.positions)
    again.start()
    val miss = again.heard(listOf(ListeningSession.Pluck(Heard(65.0, .95), 0)))
    check(again.current == 0 && miss.sounds.any { it is ListeningSession.Sound.Say && it.text == "That was F. One fret lower." })
    val second = again.heard(listOf(ListeningSession.Pluck(Heard(65.0, .95), 0)))
    check(second.sounds.any { it is ListeningSession.Sound.Notes }) // compares his note with the target
    again.silence(); again.silence()
    check(again.silence().listen == null && again.stage == ListeningSession.Stage.PAUSED)
    check(again.repeat().listen != null && again.stage == ListeningSession.Stage.NOTE)
    check(again.mistakes[0] == 2)
    // Voices and noise are ignored; lesson notes and clear wrong notes are judged.
    check(again.believable(Heard(64.0, .65)) && again.believable(Heard(65.0, .9)))
    check(again.believable(Heard(64.0, .9), true) && !again.believable(Heard(65.0, .9), true))
    check(!again.believable(Heard(58.0, .7)) && !again.believable(Heard(64.2, .86, null, .45)))
    println("Session: ${notes.size}-note melody through ${session.phrases.size} phrases and whole echo; misses, comparison, pause and resume")
}

/** Monophonic test signals at 16 kHz: the app's nylon samples and a steel-string-like Karplus-Strong pluck. */
private fun pluckSignal(bank: GuitarAudio.SampleBank?, pitch: Int, noise: Double, seed: Int, gain: Double = .5): ShortArray {
    val rate = MelodyAnalysis.SAMPLE_RATE
    val out = DoubleArray(rate * 3 / 2)
    val start = rate / 2
    if (bank != null) {
        val hi = FloatArray(GuitarAudio.SAMPLE_RATE)
        bank.mix(hi, Note(pitch, 0, 1000), gain.toFloat())
        for (i in 0 until rate) {
            val pos = i * GuitarAudio.SAMPLE_RATE.toDouble() / rate
            val l = pos.toInt().coerceAtMost(hi.size - 2)
            out[start + i] = hi[l] + (hi[l + 1] - hi[l]) * (pos - l)
        }
    } else {
        // Steel-string-like additive pluck: bright attack, slightly stretched partials, faster decay up high.
        val frequency = 440 * 2.0.pow((pitch - 69) / 12.0)
        val random = Random(seed)
        val phases = DoubleArray(16) { random.nextDouble(0.0, 2 * PI) }
        for (i in 0 until rate) {
            val t = i.toDouble() / rate
            var value = 0.0
            for (k in 1..16) {
                val f = k * frequency * kotlin.math.sqrt(1 + .00008 * k * k)
                if (f > rate / 2.2) break
                value += sin(2 * PI * f * t + phases[k - 1]) * exp(-t * (2.0 + .9 * k)) / k
            }
            val attack = if (i < 160) random.nextDouble(-.4, .4) * (1 - i / 160.0) else 0.0
            out[start + i] = (value + attack) * gain * .5
        }
    }
    val random = Random(seed + 99)
    // Room-like smearing and background noise.
    val wet = out.copyOf()
    for (i in 800 until wet.size) wet[i] += .25 * out[i - 800] + .12 * out[i - 1900.coerceAtMost(i)]
    return ShortArray(wet.size) { i -> ((wet[i] + random.nextDouble(-noise, noise)) * 32767).roundToInt().coerceIn(-32768, 32767).toShort() }
}

private fun detect(signal: ShortArray, windowMs: Int = 350, phrase: Boolean = false): List<Pluck> {
    val detector = PluckDetector(windowMs).also { it.phrase = phrase }
    val found = mutableListOf<Pluck>()
    for (start in signal.indices step 512) {
        val block = signal.copyOfRange(start, minOf(signal.size, start + 512))
        found += detector.push(block)
    }
    return found
}

private fun signalChecks(name: String, tracker: F0Tracker, bank: GuitarAudio.SampleBank) {
    val pitches = (40..76)
    var total = 0
    var correctCalledCorrect = 0
    var wrongCalledCorrect = 0
    var wrongTotal = 0
    var unclear = 0
    var plucksOk = 0
    var timeNs = 0L
    var calls = 0
    for (timbre in listOf("nylon", "steel")) for (noise in listOf(.002, .01, .03, .06)) for (pitch in pitches) {
        val signal = pluckSignal(if (timbre == "nylon") bank else null, pitch, noise, pitch * 7 + (noise * 1000).toInt())
        val plucks = detect(signal)
        if (plucks.size == 1 && abs(plucks[0].atSample - MelodyAnalysis.SAMPLE_RATE / 2) < 1200) plucksOk++
        val pluck = plucks.firstOrNull() ?: continue
        val began = System.nanoTime()
        val hearing = GuitarShape.hear(pluck, tracker, single = true)
        val heard = hearing.heard.takeIf { hearing.rejected == null }
        timeNs += System.nanoTime() - began
        calls++
        val position = finger(listOf(Note(pitch, 0, 500))).positions.first()
        total++
        val verdict = NoteJudge.judge(pitch, position, heard)
        if (verdict.correct) correctCalledCorrect++ else if (!verdict.counts) unclear++
        if (!verdict.correct && System.getenv("DEBUG") != null) println("  miss $name $timbre noise=$noise pitch=$pitch heard=$heard ${verdict.kind}")
        for (delta in listOf(-2, -1, 1, 2, 12)) {
            val target = pitch + delta
            if (target !in 40..88) continue
            wrongTotal++
            if (NoteJudge.judge(target, finger(listOf(Note(target, 0, 500))).positions.first(), heard).correct) wrongCalledCorrect++
        }
    }
    val cases = pitches.count() * 8
    val rightRate = correctCalledCorrect.toDouble() / cases
    val falseRate = wrongCalledCorrect.toDouble() / wrongTotal
    println("$name: plucks detected once ${plucksOk}/$cases, correct notes accepted ${"%.1f".format(rightRate * 100)}%, " +
        "unclear ${unclear}, wrong notes accepted ${"%.2f".format(falseRate * 100)}%, " +
        "pitch time ${"%.1f".format(timeNs / 1e6 / maxOf(1, calls))} ms per pluck")
    check(plucksOk >= cases * 97 / 100) { "$name pluck detection below 97%" }
    check(falseRate < .02) { "$name accepted wrong notes" }
    if (name == "SwiftF0") check(rightRate >= .97) { "$name accepted too few correct notes" }
}

private fun phraseStream(tracker: F0Tracker, bank: GuitarAudio.SampleBank) {
    // Ode to Joy opening at 100 BPM, quarter notes, played as one continuous take.
    val pitches = listOf(64, 64, 65, 67, 67, 65, 64, 62)
    val rate = MelodyAnalysis.SAMPLE_RATE
    val hi = FloatArray(GuitarAudio.SAMPLE_RATE * 6)
    pitches.forEachIndexed { i, p -> bank.mix(hi, Note(p, 500 + i * 600, 600), .5f) }
    val random = Random(5)
    val signal = ShortArray(rate * 6) { i ->
        val pos = i * GuitarAudio.SAMPLE_RATE.toDouble() / rate
        val l = pos.toInt().coerceAtMost(hi.size - 2)
        ((hi[l] + (hi[l + 1] - hi[l]) * (pos - l) + random.nextDouble(-.005, .005)) * 32767).roundToInt().coerceIn(-32768, 32767).toShort()
    }
    val plucks = detect(signal, phrase = true)
    val heard = plucks.map { GuitarShape.hear(it, tracker, single = false) }.filter { it.rejected == null }
        .map { it.heard?.midi?.roundToInt() }
    check(heard == pitches) { "Phrase stream heard $heard" }
    println("Phrase stream: 8 notes at 100 BPM detected and named in order, including repeated notes")
}

/** Eight-note tunes in eighth notes. Each note stops at the next pluck, or rings on for [overlapMs] when that is on another string. */
private fun phraseSignal(bank: GuitarAudio.SampleBank?, pitches: List<Int>, stepMs: Int, overlapMs: Int, noise: Double,
    gain: Double, seed: Int): ShortArray {
    val rate = MelodyAnalysis.SAMPLE_RATE
    val random = Random(seed)
    val length = 500 + pitches.size * stepMs + 1200
    val out = DoubleArray(rate * length / 1000)
    val hi = FloatArray(GuitarAudio.SAMPLE_RATE * length / 1000)
    val strings = finger(pitches.mapIndexed { i, pitch -> Note(pitch, i * stepMs, stepMs) }).positions.map { it.string }
    pitches.forEachIndexed { i, pitch ->
        val at = 500 + i * stepMs + random.nextInt(-8, 9)
        val level = gain * random.nextDouble(.75, 1.1)
        val next = pitches.getOrNull(i + 1)
        val ms = if (next == null) 900 else stepMs + if (strings[i + 1] == strings[i]) 0 else overlapMs
        if (bank != null) bank.mix(hi, Note(pitch, at, ms), level.toFloat())
        else {
            val frequency = 440 * 2.0.pow((pitch - 69) / 12.0)
            val start = at * rate / 1000
            val count = ms * rate / 1000
            for (k in 1..16) {
                val f = k * frequency * kotlin.math.sqrt(1 + .00008 * k * k)
                val phase = random.nextDouble(0.0, 2 * PI)
                if (f > rate / 2.2) break
                for (j in 0 until count) {
                    val t = j.toDouble() / rate
                    out[start + j] += sin(2 * PI * f * t + phase) * exp(-t * (2.0 + .9 * k)) / k * level * .5 * minOf(1.0, (count - j) / 240.0)
                }
            }
            for (j in 0 until 160) out[start + j] += random.nextDouble(-.4, .4) * (1 - j / 160.0) * level * .5
        }
    }
    if (bank != null) for (i in out.indices) {
        val position = i * GuitarAudio.SAMPLE_RATE.toDouble() / rate
        val left = position.toInt().coerceAtMost(hi.size - 2)
        out[i] = hi[left] + (hi[left + 1] - hi[left]) * (position - left)
    }
    val wet = out.copyOf()
    for (i in 1900 until wet.size) wet[i] += .25 * out[i - 800] + .12 * out[i - 1900]
    return ShortArray(wet.size) { ((wet[it] + random.nextDouble(-noise, noise)) * 32767).roundToInt().coerceIn(-32768, 32767).toShort() }
}

/** Correct notes in quick phrases must be heard, each once and under its own name. */
private fun fastPhrases(tracker: F0Tracker, bank: GuitarAudio.SampleBank) {
    val tunes = listOf(listOf(64, 64, 65, 67, 67, 65, 64, 62), listOf(60, 62, 64, 65, 67, 69, 71, 72), listOf(40, 43, 45, 47, 50, 52, 55, 57),
        listOf(52, 55, 59, 64, 59, 55, 52, 55), listOf(45, 45, 48, 50, 52, 50, 48, 45), listOf(76, 74, 72, 71, 69, 67, 65, 64),
        listOf(57, 60, 62, 64, 67, 64, 62, 60), listOf(43, 47, 50, 55, 50, 47, 43, 50), listOf(71, 69, 71, 74, 76, 74, 71, 67))
    var seed = 4000
    var allHeard = 0
    var allNotes = 0
    var allBefore = 0
    for (bpm in listOf(80, 100, 120, 140)) {
        val step = 30_000 / bpm
        var heard = 0; var before = 0; var notes = 0; var extra = 0; var quickest = 1.0
        for (timbre in listOf(bank, null)) for (overlap in listOf(0, 120)) {
            var part = 0; var partNotes = 0
            for (tune in tunes) for ((noise, gain) in listOf(.003 to .5, .015 to .2)) {
                val signal = phraseSignal(timbre, tune, step, overlap, noise, gain, seed++)
                fun played(phrase: Boolean) = detect(signal, phrase = phrase).mapNotNull { pluck ->
                    GuitarShape.hear(pluck, tracker, single = false).takeIf { it.rejected == null }?.heard?.let { it.midi to pluck.atSample * 1000 / MelodyAnalysis.SAMPLE_RATE } }
                fun matched(found: List<Pair<Double, Long>>): Int {
                    val left = found.toMutableList()
                    return tune.withIndex().count { (i, pitch) ->
                        left.firstOrNull { abs(it.first - pitch) <= .35 && abs(it.second + 16 - (500 + i * step)) < 75 }?.also { left.remove(it) } != null }
                }
                val now = played(true)
                val right = matched(now)
                part += right; partNotes += tune.size; extra += now.size - right
                before += matched(played(false))
            }
            heard += part; notes += partNotes
            quickest = minOf(quickest, part.toDouble() / partNotes)
        }
        println("  eighth notes at $bpm BPM: $heard/$notes correct notes heard (%.1f%%; worst kind of playing %.1f%%), $extra extra; with the note-by-note detector $before"
            .format(100.0 * heard / notes, 100 * quickest))
        check(heard >= notes * .95) { "Notes are missed at $bpm BPM" }
        check(extra <= notes * .03) { "Extra notes at $bpm BPM" }
        allHeard += heard; allNotes += notes; allBefore += before
    }
    println("Fast phrases: $allHeard/$allNotes correct notes heard (%.1f%%), with the note-by-note detector $allBefore".format(100.0 * allHeard / allNotes))
}

/** What a listening turn would do with [signal]: how many sounds it heard, and how many it would judge. */
private class Heeded(val sounds: Int, val judged: Int, val judgedBefore: Int, val reasons: List<String>)

/**
 * The strictest view: the lesson note is assumed to be whatever the sound is closest to, so nothing is saved by
 * simply being the wrong note. [judgedBefore] applies the 0.13.1 rules, without the guitar shape.
 */
private fun heed(signal: ShortArray, tracker: F0Tracker, single: Boolean): Heeded {
    val plucks = detect(signal, phrase = !single)
    fun believed(heard: Heard, mistake: Double, interrupted: Boolean = false): Boolean = heard.steadiness >= ListeningSession.MIN_STEADINESS &&
        (abs(heard.midi - heard.midi.roundToInt()) <= .35 ||
            !interrupted && heard.confidence >= ListeningSession.MIN_MISTAKE_CONFIDENCE && heard.steadiness >= mistake)
    val hearings = plucks.map { GuitarShape.hear(it, tracker, single) }
    return Heeded(plucks.size, hearings.count { it.rejected == null && believed(it.heard!!, ListeningSession.MIN_MISTAKE_STEADINESS, it.interrupted) },
        detect(signal, 220).count { pluck -> PitchSummary.summarize(tracker.frames(pluck.samples))?.let { believed(it, .7) } == true },
        hearings.map { it.rejected ?: "string" })
}

/** A voice-like sound: harmonics of a gliding or wavering pitch under a loudness envelope, with vowel resonances. */
private fun voice(pitch: Double, ms: Int, level: Double, seed: Int, glide: Double = 0.0, vibratoCents: Double = 0.0,
    vibratoHz: Double = 5.5, hum: Boolean = false, envelope: (Int) -> Double): ShortArray {
    val rate = MelodyAnalysis.SAMPLE_RATE
    val random = Random(seed)
    val lead = rate / 2
    val out = DoubleArray(lead + rate * ms / 1000 + rate / 2)
    val formants = if (hum) listOf(250.0 to 120.0) else listOf(listOf(700.0 to 130.0, 1200.0 to 150.0, 2600.0 to 200.0),
        listOf(350.0 to 100.0, 2000.0 to 180.0, 2700.0 to 200.0), listOf(450.0 to 110.0, 900.0 to 140.0, 2400.0 to 200.0))[seed.mod(3)]
    var phase = 0.0
    for (i in 0 until rate * ms / 1000) {
        val t = i.toDouble() / rate
        val midi = pitch + glide * t * 1000 / ms + vibratoCents / 100 * sin(2 * PI * vibratoHz * t)
        val hz = 440 * 2.0.pow((midi - 69) / 12)
        phase += 2 * PI * hz / rate
        var value = 0.0
        for (k in 1..24) {
            val f = k * hz
            if (f > 5000) break
            val shape = formants.sumOf { (center, width) -> 1 / (1 + ((f - center) / width).pow(2)) } + .03
            value += sin(k * phase) * shape / k
        }
        out[lead + i] = value * envelope(i * 1000 / rate) * level
    }
    return ShortArray(out.size) { ((out[it] + random.nextDouble(-.004, .004)) * 32767).roundToInt().coerceIn(-32768, 32767).toShort() }
}

private fun syllable(at: Int, length: Int, rise: Int = 80) =
    if (at !in 0 until length) 0.0 else minOf(1.0, at / rise.toDouble(), (length - at) / 60.0)

private fun voiceChecks(tracker: F0Tracker, bank: GuitarAudio.SampleBank, speech: List<File>) {
    val kinds = linkedMapOf<String, List<ShortArray>>()
    val pitches = listOf(43, 47, 52, 55, 59, 62, 64, 67)
    val levels = listOf(.06, .2, .5)
    fun all(make: (Int, Double, Int) -> ShortArray) = levels.flatMap { l -> pitches.mapIndexed { i, p -> make(p, l, i * 3 + (l * 100).toInt()) } }
    for (semitones in listOf(1.0, 2.0, 3.0)) for (sign in listOf(1, -1))
        kinds["spoken glide ${if (sign > 0) "up" else "down"} ${semitones.toInt()}"] =
            all { p, l, s -> voice(p.toDouble(), 450, l, s, glide = sign * semitones) { syllable(it, 450) } }
    kinds["hum with vibrato"] = all { p, l, s -> voice(p.toDouble(), 1200, l, s, vibratoCents = 45.0, vibratoHz = 5.0 + s % 2, hum = true) { syllable(it, 1200) } }
    kinds["straight hum"] = all { p, l, s -> voice(p.toDouble(), 1200, l, s, hum = true) { syllable(it, 1200) } }
    kinds["flat syllables"] = all { p, l, s -> voice(p.toDouble(), 1200, l, s) { syllable(it % 240, 200) } }
    kinds["hard-start gliding word"] = all { p, l, s -> voice(p.toDouble(), 400, l, s, glide = -2.0) { syllable(it, 400, rise = 15) } }
    kinds["noise bursts"] = levels.flatMap { l -> (0 until 8).map { seed ->
        val random = Random(seed)
        ShortArray(16000) { i -> val t = (i - 8000) / 16000.0
            val burst = if (t < 0) 0.0 else random.nextDouble(-1.0, 1.0) * exp(-t * (6 + seed * 6)) * l
            ((burst + random.nextDouble(-.004, .004)) * 32767).toInt().toShort() }
    } }
    var sounds = 0; var now = 0; var before = 0; var phraseNow = 0
    for ((kind, signals) in kinds) {
        val results = signals.map { heed(it, tracker, single = true) }
        val judged = results.count { it.judged > 0 }
        phraseNow += signals.sumOf { heed(it, tracker, single = false).judged }
        val old = results.count { it.judgedBefore > 0 }
        sounds += signals.size; now += judged; before += old
        println("  $kind: judged ${old}/${signals.size} before, $judged now; " + results.flatMap { it.reasons }
            .groupingBy { it.replace(Regex(" -?[0-9.]+.*"), "") }.eachCount())
    }
    println("Voice and noise: judged $before/$sounds (${"%.1f".format(100.0 * before / sounds)}%) before, " +
        "$now/$sounds (${"%.1f".format(100.0 * now / sounds)}%) now; while a whole phrase is expected $phraseNow")
    check(now < sounds * .05) { "Voices and noise are judged too often" }

    for (folder in speech) {
        val files = folder.listFiles()!!.filter { it.extension == "wav" }.sorted()
        val signals = files.map { file ->
            val buffer = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN).position(44) as ByteBuffer
            val samples = buffer.asShortBuffer()
            ShortArray(samples.remaining()).also { samples.get(it) }
        }
        val results = signals.map { heed(it, tracker, single = true) }
        val onsets = results.sumOf { it.sounds }
        println("Speech recordings (${folder.name}): ${files.size} clips, $onsets sounds; judged ${results.sumOf { it.judgedBefore }} sounds in " +
            "${results.count { it.judgedBefore > 0 }} clips before, ${results.sumOf { it.judged }} in ${results.count { it.judged > 0 }} now")
        val phrase = signals.map { heed(it, tracker, single = false) }
        val phraseJudged = phrase.sumOf { it.judged }
        val phraseSounds = phrase.sumOf { it.sounds }
        println("  while a whole phrase is expected: $phraseJudged of $phraseSounds sounds (%.1f%%) in ${phrase.count { it.judged > 0 }} clips now"
            .format(100.0 * phraseJudged / phraseSounds))
        // Also measured against the single-note count, which the phrase detector does not inflate.
        check(phraseJudged < onsets * .03) { "Recorded speech counts as notes of a phrase too often" }
        check(results.sumOf { it.judged } < onsets * .05) { "Recorded speech is judged too often" }
    }

    // A pluck straight after talking must still be accepted.
    var accepted = 0; var total = 0
    for (pitch in 40..76 step 2) for (timbre in listOf(bank, null)) {
        val talk = voice(52.0, 900, .2, pitch, glide = 2.0) { syllable(it % 220, 180) }
        val signal = talk + pluckSignal(timbre, pitch, .01, pitch)
        total++
        val heard = detect(signal).map { GuitarShape.hear(it, tracker, single = true) }
            .filter { it.rejected == null && (!it.interrupted || abs(it.heard!!.midi - pitch) <= .35) }
        if (heard.size == 1 && abs(heard[0].heard!!.midi - pitch) <= .35) accepted++
    }
    println("Pluck after talking: $accepted/$total judged, and only the pluck")
    check(accepted >= total * 95 / 100) { "Plucks after talking are missed" }
}

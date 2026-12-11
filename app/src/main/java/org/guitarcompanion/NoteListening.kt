package org.guitarcompanion

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.roundToInt
import kotlin.math.sin

/** One pitch estimate per 16 ms hop (256 samples at 16 kHz). */
internal data class F0Frame(val hz: Double, val confidence: Double)

internal fun interface F0Tracker {
    fun frames(samples: ShortArray): List<F0Frame>
}

/**
 * The note heard in one pluck: [midi] is fractional so tuning can be judged. [steadiness] is the share of the
 * pluck that held that note: close to 1 for a string, lower for a voice gliding past.
 */
internal data class Heard(val midi: Double, val confidence: Double, val otherMidi: Double? = null, val steadiness: Double = 1.0)

/** A short window of audio that starts just before a detected pluck. */
internal class Pluck(val samples: ShortArray, val atSample: Long, val peakDb: Double, val clipped: Boolean,
    /** False when another sound started before the window was full. */
    val whole: Boolean = true)

/**
 * Streaming pluck (onset) detector for a single guitar at 16 kHz.
 * Feed microphone blocks of any size to [push]; it returns each pluck once its window is complete,
 * or earlier when the next pluck starts.
 */
internal class PluckDetector(windowMs: Int = 350, private val minimumDb: Double = -52.0) {
    /**
     * Set while a phrase is expected. The next note then often starts while the last string still rings, so the sound
     * barely gets louder; new tones appearing in the spectrum count as a pluck too.
     */
    @Volatile var phrase = false
    private val flux = NewTones()
    private val recentFlux = ArrayDeque<Double>()
    private val window = MelodyAnalysis.SAMPLE_RATE * windowMs / 1000
    private val history = ShortArray(MelodyAnalysis.SAMPLE_RATE * 2)
    private var total = 0L
    private var hopFill = 0
    private var hopPower = 0.0
    private var hopClipped = 0
    private val recent = ArrayDeque<Double>()
    private var hopsSinceOnset = Int.MAX_VALUE / 2
    private var captureStart = -1L
    private var capturePeak = -120.0
    private var captureClipped = 0

    /** The quietest recent level, useful for telling the learner the room is too loud. */
    var noiseDb = -120.0
        private set

    fun reset() {
        total = 0; hopFill = 0; hopPower = 0.0; hopClipped = 0
        flux.reset(); recentFlux.clear()
        recent.clear(); hopsSinceOnset = Int.MAX_VALUE / 2
        captureStart = -1; capturePeak = -120.0; captureClipped = 0; noiseDb = -120.0
    }

    fun push(samples: ShortArray, count: Int = samples.size): List<Pluck> {
        val found = mutableListOf<Pluck>()
        for (i in 0 until count) {
            val value = samples[i]
            history[(total % history.size).toInt()] = value
            total++
            hopPower += value.toDouble() * value
            if (abs(value.toInt()) >= 32000) hopClipped++
            if (++hopFill == HOP) {
                endHop(found)
                hopFill = 0; hopPower = 0.0; hopClipped = 0
            }
            if (captureStart >= 0 && total - captureStart >= window) found += emit(total)
        }
        return found
    }

    private fun endHop(found: MutableList<Pluck>) {
        val db = 10 * log10(maxOf(hopPower / HOP, 1e-3) / (32768.0 * 32768.0))
        val floor = recent.minOrNull() ?: db
        val previous = recent.lastOrNull() ?: db
        hopsSinceOnset++
        if (captureStart >= 0) {
            capturePeak = maxOf(capturePeak, db)
            captureClipped += hopClipped
        }
        val louder = db - floor >= RISE_DB && db - previous >= 2.0
        val newTones = phrase && newTones(db - previous)
        val onset = db >= minimumDb && (louder || newTones) && hopsSinceOnset >= MIN_GAP_HOPS
        if (onset) {
            val start = total - HOP * 2
            if (captureStart >= 0 && start - captureStart >= SHORTEST) found += emit(start)
            captureStart = maxOf(0L, start)
            capturePeak = db
            captureClipped = hopClipped
            hopsSinceOnset = 0
        }
        recent.addLast(db)
        if (recent.size > FLOOR_HOPS) recent.removeFirst()
        noiseDb = recent.minOrNull() ?: db
    }

    private fun newTones(rise: Double): Boolean {
        val amount = flux.next { history[Math.floorMod(total - NewTones.SIZE + it, history.size.toLong()).toInt()].toDouble() }
        val ready = recentFlux.size == FLUX_HOPS
        val usual = if (ready) recentFlux.sorted()[FLUX_HOPS / 2] else 0.0
        recentFlux.addLast(amount)
        if (recentFlux.size > FLUX_HOPS) recentFlux.removeFirst()
        return ready && amount >= usual * FLUX_RATIO + FLUX_RISE && rise >= FLUX_LEAST_DB
    }

    private fun emit(end: Long): Pluck {
        val start = captureStart
        val size = (end - start).toInt().coerceIn(0, history.size)
        val out = ShortArray(size) { history[((start + it) % history.size).toInt()] }
        val pluck = Pluck(out, start, capturePeak, captureClipped > 8, size >= window)
        captureStart = -1
        return pluck
    }

    companion object {
        const val HOP = 256
        /** A pluck cut short by the next one is kept if at least 110 ms of it was heard. */
        private const val SHORTEST = MelodyAnalysis.SAMPLE_RATE * 110 / 1000
        private const val RISE_DB = 8.0
        private const val FLOOR_HOPS = 6
        private const val MIN_GAP_HOPS = 5
        private const val FLUX_HOPS = 8
        private const val FLUX_RATIO = 1.3
        private const val FLUX_RISE = 0.04
        private const val FLUX_LEAST_DB = -1.0
    }
}

/**
 * How strongly tones appear that were not there two hops earlier. Each is compared with its neighbours as well,
 * so a voice sliding from one pitch to the next adds little.
 */
private class NewTones {
    private val before = Array(2) { DoubleArray(SIZE / 2) }
    private var turn = 0
    private val real = DoubleArray(SIZE)
    private val imaginary = DoubleArray(SIZE)

    fun reset() {
        before.forEach { it.fill(0.0) }
    }

    fun next(sample: (Int) -> Double): Double {
        for (i in 0 until SIZE) {
            real[i] = sample(i) * (0.5 - 0.5 * cos(2 * PI * i / SIZE))
            imaginary[i] = 0.0
        }
        fourier()
        val old = before[turn]
        val now = DoubleArray(SIZE / 2) { ln(1 + hypot(real[it], imaginary[it]) / QUIET) }
        var sum = 0.0
        for (bin in LOWEST_BIN..HIGHEST_BIN) sum += maxOf(0.0, now[bin] - maxOf(old[bin - 1], old[bin], old[bin + 1]))
        before[turn] = now
        turn = 1 - turn
        return sum / (HIGHEST_BIN - LOWEST_BIN + 1)
    }

    private fun fourier() {
        var j = 0
        for (i in 1 until SIZE) {
            var bit = SIZE shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j or bit
            if (i < j) { val swap = real[i]; real[i] = real[j]; real[j] = swap }
        }
        var length = 2
        while (length <= SIZE) {
            for (k in 0 until length / 2) {
                val c = cos(2 * PI * k / length)
                val s = -sin(2 * PI * k / length)
                var a = k
                while (a < SIZE) {
                    val b = a + length / 2
                    val x = real[b] * c - imaginary[b] * s
                    val y = real[b] * s + imaginary[b] * c
                    real[b] = real[a] - x; imaginary[b] = imaginary[a] - y
                    real[a] += x; imaginary[a] += y
                    a += length
                }
            }
            length *= 2
        }
    }

    companion object {
        const val SIZE = 512
        private const val QUIET = 3000.0
        private const val LOWEST_BIN = 3
        private const val HIGHEST_BIN = 160
    }
}

/**
 * Tells a plucked string from a voice or room noise. A string jumps to its loudest within a few milliseconds,
 * then only fades, at one steady pitch. Syllables swell up, come back, and glide.
 */
internal object GuitarShape {
    /** [riseMs]: time from 12 dB below the peak to 3 dB below it. [reboundDb]: how much it grew again after fading. */
    data class Envelope(val riseMs: Int, val reboundDb: Double)

    /**
     * What one sound turned out to be. [rejected] says why it can't be a plucked string; null when it can.
     * An [interrupted] note was drowned out early by another sound: trust it to confirm a note, never to fault one.
     */
    data class Hearing(val heard: Heard?, val rejected: String?, val interrupted: Boolean = false)

    // Measured limits: test plucks rise within 32 ms, regrow at most 2 dB and vary at most 9 cents; speech
    // typically varies by 30 cents and is broken up by its next syllable within 350 ms.
    private const val MAX_RISE_MS = 36
    private const val MAX_REBOUND_DB = 4.0
    private const val MAX_SPREAD_CENTS = 20.0
    private const val CLEAR_RISE_MS = 20
    private const val CLEAR_STEADINESS = .8
    private const val CLEAR_CONFIDENCE = .85
    private const val MIN_RINGING = .55
    private const val MIN_FADE_DB = .5
    // While a phrase is expected, the next note may cut this one off before its ringing and fading can be checked, so
    // its pitch must hold stiller. Measured on test phrases: notes vary 2 cents and drift 2; speech varies 11 and drifts 21.
    private const val PHRASE_RISE_MS = 40
    private const val PHRASE_SPREAD_CENTS = 10.0
    private const val PHRASE_DRIFT_CENTS = 14.0
    private const val PHRASE_STEADINESS = .7
    private const val PHRASE_FADE_DB = 16.0
    /** The end of a whole window may hold the start of the next note, so only this much of it is judged. */
    private const val PHRASE_MS = 290
    /** The note is named from about the first 220 ms, as before; the rest of the window only checks the shape. */
    private const val NOTE_FRAMES = 13
    private const val SETTLE_FRAMES = 3

    /**
     * Names the note in [pluck] and checks that it sounds like a string. Set [single] when one note is expected:
     * it should then ring alone for the whole window. In a phrase the next note may cut it short.
     */
    fun hear(pluck: Pluck, tracker: F0Tracker, single: Boolean): Hearing {
        val samples = if (single) pluck.samples
            else pluck.samples.copyOf(minOf(pluck.samples.size, MelodyAnalysis.SAMPLE_RATE * PHRASE_MS / 1000))
        val frames = tracker.frames(samples)
        val heard = PitchSummary.summarize(frames.take(NOTE_FRAMES)) ?: return Hearing(null, "no steady pitch")
        val interrupted = single && !pluck.whole
        if (interrupted && (heard.steadiness < CLEAR_STEADINESS || heard.confidence < CLEAR_CONFIDENCE))
            return Hearing(heard, "cut short")
        val shape = envelope(samples)
        val slowest = if (interrupted) CLEAR_RISE_MS else if (single) MAX_RISE_MS else PHRASE_RISE_MS
        if (shape.riseMs > slowest) return Hearing(heard, "slow rise ${shape.riseMs} ms")
        if (shape.reboundDb > MAX_REBOUND_DB) return Hearing(heard, "grew again %.1f dB".format(shape.reboundDb))
        val spread = pitchSpread(frames, heard.midi)
        if (spread > if (single) MAX_SPREAD_CENTS else PHRASE_SPREAD_CENTS) return Hearing(heard, "pitch moved %.0f cents".format(spread))
        if (!single) {
            if (spread <= 0.0) return Hearing(heard, "too short to tell")
            if (heard.steadiness < PHRASE_STEADINESS) return Hearing(heard, "unsteady")
            val drift = abs(pitchDrift(frames, heard.midi))
            if (drift > PHRASE_DRIFT_CENTS) return Hearing(heard, "pitch slid %.0f cents".format(drift))
            val fade = fade(samples)
            if (fade > PHRASE_FADE_DB) return Hearing(heard, "died away %.0f dB".format(fade))
        }
        if (pluck.whole) {
            val later = frames.drop(SETTLE_FRAMES)
            val ringing = later.count { it.confidence >= .6 && it.hz > 0 && abs(hzToMidi(it.hz) - heard.midi) < .5 }
            if (ringing < later.size * MIN_RINGING) return Hearing(heard, "stopped ringing")
            val fade = fade(samples)
            if (fade < MIN_FADE_DB) return Hearing(heard, "didn't fade %.1f dB".format(fade))
        }
        return Hearing(heard, null, interrupted)
    }

    /** How much quieter the last fifth of the window is than its middle. */
    private fun fade(samples: ShortArray): Double {
        fun level(from: Int, to: Int): Double {
            var sum = 1.0
            for (i in from until to) sum += samples[i].toDouble() * samples[i]
            return 10 * log10(sum / (to - from))
        }
        val n = samples.size
        return level(n * 3 / 10, n / 2) - level(n * 4 / 5, n)
    }

    private const val BLOCK = MelodyAnalysis.SAMPLE_RATE * 4 / 1000
    private const val PEAK_WITHIN_MS = 160

    private fun envelope(samples: ShortArray): Envelope {
        val blocks = samples.size / BLOCK
        if (blocks < 8) return Envelope(0, 0.0)
        val power = DoubleArray(blocks) { b ->
            var sum = 0.0
            for (i in b * BLOCK until (b + 1) * BLOCK) sum += samples[i].toDouble() * samples[i]
            sum / BLOCK
        }
        fun level(from: Int, to: Int): Double {
            var sum = 0.0
            val a = from.coerceAtLeast(0)
            val z = to.coerceAtMost(blocks)
            for (b in a until z) sum += power[b]
            return 10 * log10(maxOf(sum / (z - a), 1.0))
        }
        // 12 ms smoothing covers one cycle of the low E string.
        val fast = DoubleArray(blocks) { level(it - 1, it + 2) }
        val peak = (0 until minOf(blocks, PEAK_WITHIN_MS / 4)).maxBy { fast[it] }
        val top = fast[peak]
        var high = peak
        while (high > 0 && fast[high - 1] >= top - 3) high--
        // Over a still-ringing string or a noisy room there may not be 12 dB to climb.
        val floor = minOf(maxOf(top - 12, minOf(fast[0], fast[1], fast[2]) + 2), top - 4)
        var low = high
        while (low > 0 && fast[low] > floor) low--
        // 40 ms smoothing hides the slow beating of a real string.
        var quietest = Double.MAX_VALUE
        var rebound = 0.0
        for (b in peak..blocks - 10) {
            val slow = level(b, b + 10)
            quietest = minOf(quietest, slow)
            rebound = maxOf(rebound, slow - quietest)
        }
        return Envelope((high - low) * 4, rebound)
    }

    /** How far in cents the pitch went from the first half of the sound to the second. */
    private fun pitchDrift(frames: List<F0Frame>, midi: Double): Double {
        val near = frames.drop(2).filter { it.confidence >= .6 && it.hz > 0 }.map { hzToMidi(it.hz) }.filter { abs(it - midi) < 1.2 }
        if (near.size < 4) return 0.0
        return 100 * (near.takeLast(near.size / 2).average() - near.take(near.size / 2).average())
    }

    /** Spread of the pitch in cents around the main note; frames far from it belong to another string. */
    private fun pitchSpread(frames: List<F0Frame>, midi: Double): Double {
        val near = frames.drop(SETTLE_FRAMES).filter { it.confidence >= .6 && it.hz > 0 }.map { hzToMidi(it.hz) }.filter { abs(it - midi) < 2.5 }
        if (near.size < 3) return 0.0
        val mean = near.average()
        return 100 * kotlin.math.sqrt(near.sumOf { (it - mean) * (it - mean) } / near.size)
    }
}

internal fun hzToMidi(hz: Double) = 69 + 12 * log2(hz / 440.0)

internal object PitchSummary {
    /** Summarizes a pluck's pitch frames, skipping the noisy attack. Returns null when no steady pitch was found. */
    fun summarize(frames: List<F0Frame>, skipFrames: Int = 2, minConfidence: Double = .6): Heard? {
        val steady = frames.drop(skipFrames)
            .filter { it.confidence >= minConfidence && it.hz in 70.0..1400.0 }
            .map { hzToMidi(it.hz) to it.confidence }
        if (steady.size < 3) return null
        // Fold each frame to the nearest semitone class to find the main note, then look for a second note.
        val byNote = steady.groupBy { it.first.roundToInt() }
        val mainNote = byNote.maxBy { (_, list) -> list.sumOf { it.second } }.key
        val main = steady.filter { abs(it.first - mainNote) < .6 }
        if (main.size < 3) return null
        val others = steady.filter { abs(it.first - mainNote) >= .8 }
        val other = others.groupBy { it.first.roundToInt() }.maxByOrNull { it.value.size }
            ?.takeIf { it.value.size >= maxOf(3, steady.size * 35 / 100) }?.value
        val midi = main.map { it.first }.sorted()[main.size / 2]
        return Heard(midi, main.sumOf { it.second } / main.size, other?.map { it.first }?.sorted()?.let { it[it.size / 2] },
            main.size.toDouble() / (frames.size - skipFrames).coerceAtLeast(1))
    }
}

/** Pure-Kotlin YIN pitch tracker. Used as a fallback and for desktop checks. */
internal class YinTracker(private val threshold: Double = .15) : F0Tracker {
    override fun frames(samples: ShortArray): List<F0Frame> {
        val rate = MelodyAnalysis.SAMPLE_RATE
        val size = 1024
        val minTau = rate / 1400
        val maxTau = rate / 70
        val result = mutableListOf<F0Frame>()
        var start = 0
        val diff = DoubleArray(maxTau + 2)
        while (start + size + maxTau <= samples.size || (start == 0 && samples.size > size)) {
            val length = minOf(size, samples.size - maxTau - start).coerceAtLeast(256)
            if (start + length + maxTau > samples.size) break
            diff.fill(0.0)
            for (tau in 1..maxTau) {
                var sum = 0.0
                for (i in start until start + length) {
                    val d = (samples[i] - samples[i + tau]).toDouble()
                    sum += d * d
                }
                diff[tau] = sum
            }
            var running = 0.0
            val cmnd = DoubleArray(maxTau + 1) { 1.0 }
            for (tau in 1..maxTau) {
                running += diff[tau]
                cmnd[tau] = if (running == 0.0) 1.0 else diff[tau] * tau / running
            }
            var tau = minTau
            var found = -1
            while (tau < maxTau) {
                if (cmnd[tau] < threshold) {
                    while (tau + 1 < maxTau && cmnd[tau + 1] < cmnd[tau]) tau++
                    found = tau
                    break
                }
                tau++
            }
            if (found < 0) {
                result += F0Frame(0.0, 0.0)
            } else {
                val a = cmnd[found - 1]; val b = cmnd[found]; val c = cmnd[found + 1]
                val shift = (a - c) / (2 * (a - 2 * b + c)).let { if (it == 0.0) 1.0 else it }
                val refined = found + shift.coerceIn(-1.0, 1.0)
                result += F0Frame(rate / refined, (1 - b).coerceIn(0.0, 1.0))
            }
            start += PluckDetector.HOP
        }
        return result
    }
}

/** Decides whether one played note matches the lesson note and what to say if it doesn't. */
internal object NoteJudge {
    enum class Kind { CORRECT, OUT_OF_TUNE, CLOSE, FAR, OCTAVE, TWO_NOTES, UNCLEAR }
    data class Verdict(val kind: Kind, val heardPitch: Int?, val message: String) {
        val correct get() = kind == Kind.CORRECT
        val counts get() = kind != Kind.UNCLEAR
    }

    fun judge(target: Int, position: Position, heard: Heard?): Verdict {
        val where = position.instructions()
        if (heard == null) return Verdict(Kind.UNCLEAR, null, "I couldn't hear a clear note. Pluck once and let it ring.")
        val offset = heard.midi - target
        val nearest = offset.roundToInt()
        val heardPitch = target + nearest
        if (abs(offset) <= .35) return Verdict(Kind.CORRECT, target, "")
        if (abs(offset) < .65) return Verdict(Kind.OUT_OF_TUNE, null,
            "Close, but out of tune. Check your tuning, then play $where.")
        val other = heard.otherMidi
        if (other != null && abs(other - target) <= .35)
            return Verdict(Kind.TWO_NOTES, heardPitch, "I heard two strings. Mute the others and pluck $where again.")
        if (nearest % 12 == 0) {
            val octaves = abs(nearest) / 12
            val direction = if (nearest > 0) "high" else "low"
            if (heard.confidence < .85) return Verdict(Kind.UNCLEAR, null,
                "I couldn't confirm the octave. Play $where.")
            val amount = if (octaves == 1) "one octave" else "$octaves octaves"
            return Verdict(Kind.OCTAVE, heardPitch, "Right note, $amount too $direction. Play $where.")
        }
        val name = noteName(heardPitch)
        if (abs(nearest) <= 2) {
            val frets = if (abs(nearest) == 1) "One fret" else "Two frets"
            val direction = if (nearest < 0) "higher" else "lower"
            return Verdict(Kind.CLOSE, heardPitch, "That was $name. $frets $direction.")
        }
        return Verdict(Kind.FAR, heardPitch, "That was $name. Play $where.")
    }
}

/** Compares a played-back phrase with the lesson phrase and reports the first mistake only. */
internal object PhraseJudge {
    data class Played(val midi: Double, val atMs: Int)
    data class Result(val correct: Boolean, val matched: Int, val firstError: Int?, val message: String)

    fun judge(target: List<Note>, positions: List<Position>, played: List<Played?>, firstNumber: Int = 1): Result {
        val heard = played.filterNotNull()
        if (heard.isEmpty()) return Result(false, 0, 0, "I didn't hear the phrase. Play it after the last note ends.")
        val n = target.size
        val m = heard.size
        fun same(i: Int, j: Int) = abs(heard[j].midi - target[i].pitch) <= .45
        // Edit distance alignment: substitution, missing note, extra note.
        val cost = Array(n + 1) { IntArray(m + 1) }
        for (i in 0..n) cost[i][0] = i
        for (j in 0..m) cost[0][j] = j
        for (i in 1..n) for (j in 1..m) {
            cost[i][j] = minOf(cost[i - 1][j - 1] + if (same(i - 1, j - 1)) 0 else 1,
                cost[i - 1][j] + 1, cost[i][j - 1] + 1)
        }
        data class Op(val kind: Char, val i: Int, val j: Int)
        val ops = ArrayDeque<Op>()
        var i = n
        var j = m
        while (i > 0 || j > 0) {
            if (i > 0 && j > 0 && cost[i][j] == cost[i - 1][j - 1] + if (same(i - 1, j - 1)) 0 else 1) {
                ops.addFirst(Op(if (same(i - 1, j - 1)) 'M' else 'S', i - 1, j - 1)); i--; j--
            } else if (i > 0 && cost[i][j] == cost[i - 1][j] + 1) {
                ops.addFirst(Op('D', i - 1, j)); i--
            } else {
                ops.addFirst(Op('I', i, j - 1)); j--
            }
        }
        val matched = ops.count { it.kind == 'M' }
        val error = ops.firstOrNull { it.kind != 'M' }
        if (error == null) {
            val pause = pauseBefore(target, heard)
            val message = if (pause == null) "The whole phrase was right."
                else "All notes right. You paused before note ${pause + firstNumber}."
            return Result(true, matched, null, message)
        }
        val before = when (error.i) {
            0 -> ""
            1 -> "Note $firstNumber right. "
            else -> "Notes $firstNumber to ${error.i + firstNumber - 1} right. "
        }
        val number = error.i + firstNumber
        val message = when (error.kind) {
            'S' -> {
                val wanted = target[error.i].pitch
                val got = (wanted + (heard[error.j].midi - wanted).roundToInt())
                before +
                    "Note $number should be ${noteName(wanted)}, ${positions[error.i].instructions()}. You played ${noteName(got)}."
            }
            'D' -> before +
                "You missed note $number, ${noteName(target[error.i].pitch)}, ${positions[error.i].instructions()}."
            else -> if (error.i >= n) "All notes right, then I heard an extra note at the end."
                else before +
                    "I heard an extra note before note $number."
        }
        return Result(false, matched, error.i.coerceAtMost(n - 1), message)
    }

    /** Index of a note that came after a gap more than twice as long as written, at the learner's own tempo. */
    private fun pauseBefore(target: List<Note>, heard: List<Played>): Int? {
        if (target.size < 3 || heard.size != target.size) return null
        val written = (1 until target.size).map { (target[it].startMs - target[it - 1].startMs).coerceAtLeast(80) }
        val played = (1 until heard.size).map { heard[it].atMs - heard[it - 1].atMs }
        val ratio = played.zip(written).map { (p, w) -> p.toDouble() / w }.sorted()[played.size / 2]
        val index = played.indices.firstOrNull { played[it] > maxOf(2.0 * ratio * written[it], written[it] * ratio + 900.0) }
        return index?.plus(1)
    }
}

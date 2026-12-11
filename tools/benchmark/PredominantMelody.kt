package org.guitarcompanion

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

/** Tracks the predominant pitch, then uses onset evidence to segment that path. */
internal class PredominantMelody(private val model: GuitarTranscription) {
    data class Estimate(val notes: List<Note>, val frequencyHz: DoubleArray, val frameMs: Double)
    private data class Pitch(val midi: Double, val clarity: Double)

    fun analyze(samples: ShortArray, mixed: Boolean, checkpoint: (Int) -> Unit = {}): Estimate {
        if (samples.size < 8000 || samples.none { abs(it.toInt()) >= 400 }) {
            return Estimate(emptyList(), DoubleArray(0), 10.0)
        }
        val features = model.features(samples, includeContour = true, checkpoint = checkpoint)
        val yin = Array(features.frames) { frame ->
            if (frame % 64 == 0) checkpoint(76 + frame * 9 / features.frames)
            pitchAt(samples, (frame * features.frameMs * 16).roundToInt())
        }
        val tuning = tuningOffset(yin)
        val contour = checkNotNull(features.contour)
        val strengths = DoubleArray(features.frames * BINS)
        val continuous = DoubleArray(strengths.size)
        for (frame in yin.indices) {
            for (index in 1 until BINS) {
                val note = FIRST + index - 1
                val offset = frame * BINS + index
                val center = ((note + tuning - 21) * 3).roundToInt()
                val start = frame * 264
                val best = (center - 1..center + 1).maxBy { contour[start + it] }
                val local = contour[start + best]
                val activation = features.notes[frame * 88 + note - 21]
                val tracked = yin[frame]
                val candidate = 21 + best / 3.0
                val agreement = if (tracked != null && abs(tracked.midi - candidate) <= 0.55) {
                    (tracked.clarity - 0.65).coerceAtLeast(0.0)
                } else 0.0
                val subharmonic = if (note >= FIRST + 12) {
                    contour[start + best - 36] * 0.18
                } else 0.0
                val register = if (mixed) ((note - 54) * .0025).coerceIn(-.075, .065) else 0.0
                strengths[offset] = .59 * local + .41 * activation + agreement * (if (mixed) .12 else .55) -
                    subharmonic + register
                continuous[offset] = if (agreement > .12) tracked!!.midi else candidate
            }
        }
        val path = decode(strengths, features, mixed, checkpoint)
        val pitches = DoubleArray(path.size) { frame ->
            if (path[frame] == 0) 0.0 else 440 * 2.0.pow((continuous[frame * BINS + path[frame]] - 69) / 12)
        }
        checkpoint(96)
        val notes = segment(path, strengths, features, samples, mixed)
        checkpoint(100)
        return Estimate(notes, pitches, features.frameMs)
    }

    private fun decode(strengths: DoubleArray, features: GuitarTranscription.Features, mixed: Boolean,
                       checkpoint: (Int) -> Unit): IntArray {
        val links = ByteArray(strengths.size)
        val movement = Array(BINS) { to ->
            DoubleArray(BINS) { from ->
                val jump = abs(to - from)
                when {
                    to == from -> 0.0
                    to == 0 || from == 0 -> .18
                    else -> .21 + jump * .023 + if (jump in 11..13) .17 else 0.0
                }
            }
        }
        var previous = DoubleArray(BINS) { if (it == 0) 0.0 else Double.NEGATIVE_INFINITY }
        var scores = DoubleArray(BINS)
        for (frame in 0 until features.frames) {
            if (frame % 64 == 0) checkpoint(86 + frame * 9 / features.frames)
            for (to in 0 until BINS) {
                var best = Double.NEGATIVE_INFINITY
                var parent = 0
                val onset = if (to == 0) 0f else features.onsets[frame * 88 + FIRST + to - 22]
                for (from in 0 until BINS) {
                    val cost = movement[to][from] * if (to != 0 && to != from) 1 - onset * .55 else 1.0
                    val score = previous[from] - cost
                    if (score > best) {
                        best = score
                        parent = from
                    }
                }
                val emission = if (to == 0) 0.0 else strengths[frame * BINS + to] - if (mixed) .35 else .29
                scores[to] = best + emission
                links[frame * BINS + to] = parent.toByte()
            }
            val swap = previous
            previous = scores
            scores = swap
        }
        var state = previous.indices.maxBy { previous[it] }
        val path = IntArray(features.frames)
        for (frame in path.indices.reversed()) {
            path[frame] = state
            state = links[frame * BINS + state].toInt()
        }
        return path
    }

    private fun segment(path: IntArray, strengths: DoubleArray, features: GuitarTranscription.Features,
                        samples: ShortArray, mixed: Boolean): List<Note> {
        val attacks = AcousticAttacks(samples, path.size, FIRST..LAST, features.frameMs)
        val notes = mutableListOf<Note>()
        val limit = samples.size / 16
        var begin = 0
        while (begin < path.size) {
            val state = path[begin]
            var end = begin + 1
            while (end < path.size && path[end] == state) end++
            if (state != 0) {
                val pitch = FIRST + state - 1
                var start = begin
                for (frame in begin + MIN_FRAMES until end - MIN_FRAMES + 1) {
                    if (frame - start < MIN_FRAMES) continue
                    fun onset(at: Int) = features.onsets[at * 88 + pitch - 21]
                    val value = onset(frame)
                    if (value >= .56f && (frame - 2 until frame).all { onset(it) < value } &&
                        (frame + 1..frame + 2).all { onset(it) <= value } &&
                        attacks.reattack(pitch, frame) >= if (end - begin >= 80) .48 else .16) {
                        addNote(notes, strengths, features.frameMs, attacks, limit, state, start, frame, mixed)
                        start = frame
                    }
                }
                addNote(notes, strengths, features.frameMs, attacks, limit, state, start, end, mixed)
            }
            begin = end
        }
        return notes.mapIndexed { index, note ->
            val next = notes.getOrNull(index + 1)?.startMs ?: limit
            note.copy(lengthMs = minOf(note.lengthMs, next - note.startMs).coerceAtLeast(1))
        }
    }

    private fun addNote(notes: MutableList<Note>, strengths: DoubleArray, step: Double, attacks: AcousticAttacks,
                        limit: Int, state: Int, start: Int, end: Int, mixed: Boolean) {
        val frames = end - start
        if (frames < MIN_FRAMES) return
        val strength = (start until end).sumOf { strengths[it * BINS + state] } / frames
        if (frames == MIN_FRAMES && strength < if (mixed) .51 else .43) return
        val pitch = FIRST + state - 1
        val attack = attacks.alignedStart(pitch, start, start, end)
        val onset = (attack * step).roundToInt().coerceAtLeast((notes.lastOrNull()?.startMs ?: -1) + 1)
        val offset = ((end + 1) * step).roundToInt().coerceAtMost(limit)
        if (offset > onset) notes.add(Note(pitch, onset, offset - onset, uncertain = mixed || strength < .55))
    }

    private fun tuningOffset(pitches: Array<Pitch?>): Double {
        val offsets = pitches.mapNotNull { pitch ->
            pitch?.takeIf { it.clarity >= .90 }?.let { it.midi - it.midi.roundToInt() }
        }.sorted()
        if (offsets.size < 20) return 0.0
        val middle = offsets[offsets.size / 2]
        val support = offsets.count { abs(it - middle) < .15 }
        return if (support * 10 >= offsets.size * 6) middle.coerceIn(-.45, .45) else 0.0
    }

    private fun pitchAt(samples: ShortArray, center: Int): Pitch? {
        // Downsample by two for YIN. Compare a fixed 32 ms window at each lag.
        val length = 256
        val offset = center - length
        if (offset < 0 || offset + (length + 112) * 2 >= samples.size) return null
        val window = DoubleArray(length + 112) { index ->
            (samples[offset + index * 2].toInt() + samples[offset + index * 2 + 1]) / 2.0
        }
        if (window.maxOf { abs(it) } < 300) return null
        val differences = DoubleArray(113) { 1.0 }
        var sum = 0.0
        for (lag in 1..112) {
            var difference = 0.0
            for (i in 0 until length) {
                val delta = window[i] - window[i + lag]
                difference += delta * delta
            }
            sum += difference
            if (sum > 0) differences[lag] = difference * lag / sum
        }
        var lag = (5..111).firstOrNull { differences[it] < .23 } ?: return null
        while (lag < 111 && differences[lag + 1] < differences[lag]) lag++
        val left = differences[lag - 1]
        val right = differences[lag + 1]
        val bottom = differences[lag]
        val curvature = left + right - 2 * bottom
        val period = lag + if (curvature > 0) (left - right) / (2 * curvature) else 0.0
        return Pitch(69 + 12 * ln(8000 / period / 440) / ln(2.0), 1 - bottom)
    }

    private companion object {
        const val FIRST = 40
        const val LAST = 100
        const val BINS = LAST - FIRST + 2
        const val MIN_FRAMES = 5
    }
}

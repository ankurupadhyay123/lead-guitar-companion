package org.guitarcompanion

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Runs Spotify's Basic Pitch model to detect overlapping pitches and note attacks,
 * then selects one continuous line for guitar practice.
 */
class GuitarTranscription(private val model: ByteArray) {
    fun analyze(samples: ShortArray, fullSong: Boolean, keepSourceTiming: Boolean = false,
                checkpoint: (Int) -> Unit = {}): MelodyAnalysis.Result {
        val sourceRate = MelodyAnalysis.SAMPLE_RATE
        if (samples.size < sourceRate / 2) return MelodyAnalysis.Result.TooShort
        if (samples.none { abs(it.toInt()) >= 400 }) return MelodyAnalysis.Result.NoAudio

        val prediction = features(samples, checkpoint = checkpoint)
        val (notes, onsets, frameCount) = prediction

        if (notes.none { it >= 0.43f }) return MelodyAnalysis.Result.Unclear
        checkpoint(76)
        val attacks = AcousticAttacks(samples, frameCount, LOWEST_PITCH..HIGHEST_PITCH, FRAME_MS)
        val events = findEvents(frameCount, notes, onsets, attacks)
        val line = selectLead(events, frameCount, notes, attacks, fullSong)
        checkpoint(100)
        if (line.size < 2 || line.sumOf { it.lengthMs } < 280) return MelodyAnalysis.Result.Unclear
        val origin = if (keepSourceTiming) 0 else line.first().startMs
        val shifted = line.map { it.copy(startMs = it.startMs - origin) }
        return MelodyAnalysis.Result.Lead(shifted, shifted.last().let { it.startMs + it.lengthMs })
    }

    internal data class Features(val notes: FloatArray, val onsets: FloatArray, val frames: Int,
                                 val contour: FloatArray?, val frameMs: Double)

    internal fun features(samples: ShortArray, includeContour: Boolean = false,
                          checkpoint: (Int) -> Unit = {}): Features {
        val sourceRate = MelodyAnalysis.SAMPLE_RATE
        val signal = FloatArray((samples.size.toLong() * SAMPLE_RATE / sourceRate).toInt()) { index ->
            val position = index * (sourceRate.toDouble() / SAMPLE_RATE)
            val left = position.toInt()
            val right = (left + 1).coerceAtMost(samples.lastIndex)
            ((samples[left] + (samples[right] - samples[left]) * (position - left)) / 32768.0).toFloat()
        }
        val frameCount = ((signal.size.toLong() * KEPT_FRAMES + HOP_SAMPLES - 1) / HOP_SAMPLES).toInt()
        val notes = FloatArray(frameCount * PITCH_BINS)
        val onsets = FloatArray(notes.size)
        val contour = if (includeContour) FloatArray(frameCount * CONTOUR_BINS) else null
        predict(signal, frameCount, notes, onsets, contour, checkpoint)
        return Features(notes, onsets, frameCount, contour, FRAME_MS)
    }

    /** Sustained note evidence before the single-lead selection step. Indexed by MIDI pitch. */
    internal fun pitchEvidence(samples: ShortArray): FloatArray {
        val result = features(samples)
        val evidence = FloatArray(128)
        for (pitch in LOWEST_PITCH..HIGHEST_PITCH) {
            val bin = pitch - MIDI_OFFSET
            for (frame in 0 until result.frames - 2) {
                val strength = minOf(result.notes[frame * PITCH_BINS + bin],
                    result.notes[(frame + 1) * PITCH_BINS + bin], result.notes[(frame + 2) * PITCH_BINS + bin])
                evidence[pitch] = maxOf(evidence[pitch], strength)
            }
        }
        return evidence
    }

    private fun predict(signal: FloatArray, frameCount: Int, notes: FloatArray, onsets: FloatArray,
                        contour: FloatArray?, checkpoint: (Int) -> Unit) {
        val environment = OrtEnvironment.getEnvironment()
        OrtSession.SessionOptions().use { options ->
            options.setIntraOpNumThreads(2)
            options.setInterOpNumThreads(1)
            environment.createSession(model, options).use { session ->
                val input = FloatArray(WINDOW_SAMPLES)
                val outputs = if (contour == null) setOf(NOTE_OUTPUT, ONSET_OUTPUT)
                    else setOf(NOTE_OUTPUT, ONSET_OUTPUT, CONTOUR_OUTPUT)
                var destination = 0
                for (offset in signal.indices step HOP_SAMPLES) {
                    checkpoint(destination * 75 / frameCount)
                    input.fill(0f)
                    val inputStart = offset - EDGE_FRAMES * FRAME_SAMPLES
                    val from = inputStart.coerceAtLeast(0)
                    val to = (inputStart + WINDOW_SAMPLES).coerceAtMost(signal.size)
                    signal.copyInto(input, from - inputStart, from, to)
                    val shape = longArrayOf(1, WINDOW_SAMPLES.toLong(), 1)
                    val frames = (frameCount - destination).coerceAtMost(KEPT_FRAMES)
                    OnnxTensor.createTensor(environment, FloatBuffer.wrap(input), shape).use { tensor ->
                        session.run(mapOf(INPUT to tensor), outputs).use { result ->
                            copyFrames(result, NOTE_OUTPUT, frames, notes, destination, PITCH_BINS)
                            copyFrames(result, ONSET_OUTPUT, frames, onsets, destination, PITCH_BINS)
                            if (contour != null) {
                                copyFrames(result, CONTOUR_OUTPUT, frames, contour, destination, CONTOUR_BINS)
                            }
                        }
                    }
                    destination += frames
                }
            }
        }
    }

    private fun copyFrames(result: OrtSession.Result, name: String, frames: Int, output: FloatArray,
                           offset: Int, bins: Int) {
        val tensor = result.get(name).orElseThrow() as OnnxTensor
        val buffer = tensor.floatBuffer
        buffer.position(EDGE_FRAMES * bins)
        buffer.get(output, offset * bins, frames * bins)
    }

    private data class Event(
        val pitch: Int,
        val start: Int,
        val end: Int,
        val strength: Double,
        val attack: Double,
        val modelOnset: Float,
    )

    private data class Selected(val event: Event, val start: Int, val end: Int)

    private fun findEvents(frameCount: Int, notes: FloatArray, onsets: FloatArray,
                           attacks: AcousticAttacks): List<Event> {
        val events = mutableListOf<Event>()
        for (pitch in LOWEST_PITCH..HIGHEST_PITCH) {
            val bin = pitch - MIDI_OFFSET
            var cursor = 0
            while (cursor < frameCount) {
                if (notes[cursor * PITCH_BINS + bin] < ACTIVE_NOTE) {
                    cursor++
                    continue
                }
                val first = cursor
                var last = cursor
                cursor++
                while (cursor < frameCount && cursor - last <= SUSTAIN_GAP + 1) {
                    if (notes[cursor * PITCH_BINS + bin] >= ACTIVE_NOTE) last = cursor
                    cursor++
                }
                val end = last + 1
                var start = first
                // A long run needs stronger evidence to distinguish repeated picks from a ringing note.
                val minimumAttack = if (end - first >= LONG_SUSTAIN_FRAMES) 0.50 else 0.18
                for (frame in first + MIN_NOTE_FRAMES until end - MIN_NOTE_FRAMES + 1) {
                    if (frame - start < MIN_NOTE_FRAMES || !isAttack(onsets, bin, frame, frameCount)) continue
                    // A model onset during a ringing note needs evidence of a new pick in the WAV.
                    if (attacks.reattack(pitch, frame) < minimumAttack) continue
                    addEvent(events, notes, onsets, attacks, pitch, start, frame)
                    start = frame
                }
                addEvent(events, notes, onsets, attacks, pitch, start, end)
            }
        }
        return events
    }

    private fun isAttack(onsets: FloatArray, bin: Int, frame: Int, frameCount: Int): Boolean {
        val attack = onsets[frame * PITCH_BINS + bin]
        if (attack < ATTACK_THRESHOLD) return false
        val left = (frame - 3).coerceAtLeast(0)
        val right = (frame + 3).coerceAtMost(frameCount - 1)
        return (left until frame).all { onsets[it * PITCH_BINS + bin] < attack } &&
            (frame + 1..right).all { onsets[it * PITCH_BINS + bin] <= attack }
    }

    private fun addEvent(events: MutableList<Event>, notes: FloatArray, onsets: FloatArray,
                         attacks: AcousticAttacks, pitch: Int, start: Int, end: Int) {
        if (end - start < MIN_NOTE_FRAMES) return
        val bin = pitch - MIDI_OFFSET
        var peak = 0f
        var sum = 0.0
        for (frame in start until end) {
            val strength = notes[frame * PITCH_BINS + bin]
            peak = maxOf(peak, strength)
            sum += strength
        }
        val mean = sum / (end - start)
        val short = end - start == MIN_NOTE_FRAMES
        if (peak >= (if (short) 0.50f else 0.43f) && mean >= (if (short) 0.38 else 0.33)) {
            val lastFrame = notes.size / PITCH_BINS - 1
            val onset = ((start - 3).coerceAtLeast(0)..(start + 4).coerceAtMost(lastFrame))
                .maxOf { onsets[it * PITCH_BINS + bin] }
            events.add(Event(pitch, start, end, mean, attacks.reattack(pitch, start), onset))
        }
    }

    private fun selectLead(events: List<Event>, frameCount: Int, notes: FloatArray, attacks: AcousticAttacks,
                           fullSong: Boolean): List<Note> {
        val chordCosts = if (fullSong) chordEntryCosts(events) else emptyMap()
        val candidates = Array(frameCount) { mutableListOf<Event?>(null) }
        for (event in events) {
            for (frame in event.start until event.end) candidates[frame].add(event)
        }
        val links = Array(frameCount) { frame -> IntArray(candidates[frame].size) }
        var previousEvents = listOf<Event?>(null)
        var previousScores = doubleArrayOf(0.0)
        for (frame in candidates.indices) {
            val current = candidates[frame]
            val scores = DoubleArray(current.size)
            for ((index, event) in current.withIndex()) {
                var predecessor = 0
                var best = Double.NEGATIVE_INFINITY
                val chordCost = chordCosts[event] ?: 0.0
                for (prior in previousEvents.indices) {
                    val score = previousScores[prior] - transition(previousEvents[prior], event, frame, chordCost)
                    if (score > best) {
                        best = score
                        predecessor = prior
                    }
                }
                links[frame][index] = predecessor
                val strength = if (event == null) 0.0 else {
                    val activation = notes[frame * PITCH_BINS + event.pitch - MIDI_OFFSET]
                    val register = if (fullSong) (event.pitch - 52).coerceIn(0, 32) * 0.008 else 0.0
                    activation * 0.65 + event.strength * 0.35 - 0.32 + register
                }
                scores[index] = best + strength
            }
            previousEvents = current
            previousScores = scores
        }

        var choice = previousScores.indices.maxBy { previousScores[it] }
        val path = arrayOfNulls<Event>(frameCount)
        for (frame in path.indices.reversed()) {
            path[frame] = candidates[frame][choice]
            choice = links[frame][choice]
        }
        val selected = buildList {
            var start = 0
            while (start < path.size) {
                val event = path[start]
                var end = start + 1
                while (end < path.size && path[end] === event) end++
                if (event != null && end - start >= MIN_NOTE_FRAMES) add(Selected(event, start, end))
                start = end
            }
        }
        val starts = selected.map { segment ->
            val onset = attacks.alignedStart(segment.event.pitch, segment.event.start, segment.start, segment.end)
            timeMs(onset)
        }
        return selected.mapIndexed { index, segment ->
            val startMs = starts[index]
            val endMs = minOf(timeMs(segment.end.toDouble()), starts.getOrElse(index + 1) { Int.MAX_VALUE })
            Note(segment.event.pitch, startMs, (endMs - startMs).coerceAtLeast(1),
                uncertain = fullSong || segment.event.strength < 0.5)
        }
    }

    private fun chordEntryCosts(events: List<Event>): Map<Event, Double> {
        val byStart = events.sortedBy { it.start }
        val costs = mutableMapOf<Event, Double>()
        var first = 0
        for (event in byStart) {
            while (byStart[first].start < event.start - CHORD_WINDOW) first++
            val simultaneous = mutableSetOf<Int>()
            var index = first
            while (index < byStart.size && byStart[index].start <= event.start + CHORD_WINDOW) {
                val other = byStart[index++]
                if (other.pitch != event.pitch) simultaneous.add(other.pitch)
            }
            // Three attacks can be a strum. Let its top note compete as melody.
            if (simultaneous.size >= 2 && simultaneous.any { it > event.pitch }) {
                costs[event] = (simultaneous.size - 1).coerceAtMost(3) * 0.15
            }
        }
        return costs
    }

    private fun transition(from: Event?, to: Event?, frame: Int, chordCost: Double): Double {
        if (from === to) return 0.0
        if (to == null) return 0.23
        // A note that is already ringing cannot be picked again midway through its tail.
        if (frame > to.start + ATTACK_WINDOW) return Double.POSITIVE_INFINITY
        val movement = if (from == null) 0.0 else abs(from.pitch - to.pitch) * 0.028
        val overlap = if (from != null && from.end > frame + 4 && to.start < frame - 1) 0.20 else 0.0
        val weakOnset = if (to.modelOnset < 0.42f) 0.25 else 0.0
        val weakAttack = if (to.attack < 0.10) 0.16 else 0.0
        return 0.30 + movement + overlap + weakOnset + weakAttack + chordCost -
            to.attack.coerceIn(0.0, 1.0) * 0.35
    }

    private fun timeMs(frame: Double) = (frame * FRAME_MS).roundToInt()

    private companion object {
        const val SAMPLE_RATE = 22050
        const val FRAME_SAMPLES = 256
        const val WINDOW_SAMPLES = 43844
        const val WINDOW_FRAMES = 172
        const val EDGE_FRAMES = 15
        const val HOP_SAMPLES = WINDOW_SAMPLES - 2 * EDGE_FRAMES * FRAME_SAMPLES
        const val KEPT_FRAMES = WINDOW_FRAMES - 2 * EDGE_FRAMES
        const val PITCH_BINS = 88
        const val CONTOUR_BINS = PITCH_BINS * 3
        const val MIDI_OFFSET = 21
        const val LOWEST_PITCH = 40
        const val HIGHEST_PITCH = 94
        const val ACTIVE_NOTE = 0.30f
        const val ATTACK_THRESHOLD = 0.58f
        const val SUSTAIN_GAP = 3
        const val LONG_SUSTAIN_FRAMES = 90
        const val ATTACK_WINDOW = 6
        const val CHORD_WINDOW = 4
        const val MIN_NOTE_FRAMES = 5
        const val FRAME_MS = HOP_SAMPLES * 1000.0 / (KEPT_FRAMES * SAMPLE_RATE)
        const val INPUT = "serving_default_input_2:0"
        const val NOTE_OUTPUT = "StatefulPartitionedCall:1"
        const val ONSET_OUTPUT = "StatefulPartitionedCall:2"
        const val CONTOUR_OUTPUT = "StatefulPartitionedCall:0"
    }
}

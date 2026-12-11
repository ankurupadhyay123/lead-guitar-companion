package org.guitarcompanion

import kotlin.math.abs
import kotlin.math.sqrt

internal class ChordCheck(private val transcription: GuitarTranscription) {
    enum class Verdict { MATCH, DIFFERENT, UNCLEAR }
    data class Result(val verdict: Verdict, val message: String)

    fun check(samples: ShortArray, chord: Chord?, string: Position?): Result {
        fun unclear(message: String) = Result(Verdict.UNCLEAR, message)
        val block = MelodyAnalysis.SAMPLE_RATE / 50
        val levels = (0 until samples.size step block).map { start ->
            val end = minOf(start + block, samples.size)
            sqrt((start until end).sumOf { samples[it].toDouble() * samples[it] } / (end - start))
        }
        val peak = levels.maxOrNull() ?: 0.0
        if (peak < 140) return unclear("That was too quiet. Move the phone closer to the guitar and try again.")
        if (samples.count { abs(it.toInt()) >= 32700 } > samples.size / 100)
            return unclear("The recording was too loud. Move the phone farther away and try again.")
        val noise = levels.sorted()[levels.size / 10]
        if (noise > maxOf(90.0, peak * .25))
            return unclear("I couldn't separate the guitar from the background. Try again somewhere quieter.")
        val onset = levels.indexOfFirst { it >= maxOf(110.0, noise * 3, peak * .15) }
        if (onset < 0) return unclear("I couldn't hear a clear attack. Play once and let it ring.")
        val start = onset * block
        val end = minOf(samples.size, start + MelodyAnalysis.SAMPLE_RATE)
        if (end - start < MelodyAnalysis.SAMPLE_RATE / 4)
            return unclear("That note ended too soon for me to check. Try again and let it ring.")

        val evidence = transcription.pitchEvidence(samples.copyOfRange(start, end))
        if (string != null) {
            val expected = string.pitch()
            val strongest = evidence.indices.maxBy { evidence[it] }
            if (evidence[strongest] < .55f) return unclear("I couldn't hear a clear note. Pluck only string ${string.string} and let it ring.")
            val capo = chord?.capo ?: 0
            val fret = string.fret - capo
            val placement = (if (fret == 0) "Leave it open" else "Hold fret $fret") +
                (if (capo > 0) " relative to capo $capo" else "")
            return if (evidence[expected] >= .52f && evidence[strongest] <= evidence[expected] + .15f) {
                Result(Verdict.MATCH, "String ${string.string} matches ${noteName(expected)}.")
            } else if (abs(strongest - expected) % 12 == 0) {
                unclear("I couldn't confirm the octave on string ${string.string}. $placement and try again.")
            } else {
                Result(Verdict.DIFFERENT, "String ${string.string} should sound ${noteName(expected)}. I heard ${noteName(strongest)}. $placement and try again.")
            }
        }

        val expected = checkNotNull(chord).positions().map { it.pitch() }.toSet()
        val missing = expected.filter { evidence[it] < .57f }
        val extra = evidence.indices.filter { it !in expected && evidence[it] >= .67f }
        if (extra.isEmpty() && expected.none { evidence[it] >= .55f })
            return unclear("I couldn't hear the expected chord clearly. Try one steady strum, or check string by string.")
        if (missing.isEmpty() && extra.isEmpty()) return Result(Verdict.MATCH, "The notes match this ${chord.name} shape.")
        val feedback = mutableListOf<String>()
        if (missing.isNotEmpty()) {
            feedback += "I couldn't confirm " + missing.distinctBy { it % 12 }.joinToString(", ", transform = ::noteName) + "."
        }
        if (extra.isNotEmpty()) {
            feedback += "I also heard " + extra.sortedByDescending { evidence[it] }.distinctBy { it % 12 }
                .take(2).joinToString(", ", transform = ::noteName) + "."
        }
        val verdict = if (extra.isNotEmpty()) Verdict.DIFFERENT else Verdict.UNCLEAR
        return Result(verdict, feedback.joinToString(" ", postfix = " Try checking string by string."))
    }
}

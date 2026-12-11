package org.guitarcompanion

import kotlin.math.sqrt

/**
 * Estimates the home note of a song. Adds up how strongly each of the twelve notes sounds,
 * then compares that with the note balance expected in each major and minor key.
 */
internal object KeyFinder {
    data class Key(val tonic: Int, val major: Boolean) {
        val name get() = "${noteName(tonic)} ${if (major) "major" else "minor"}"
        /** The key that uses the same seven notes. */
        val relative get() = if (major) Key((tonic + 9) % 12, false) else Key((tonic + 3) % 12, true)
        val scale get() = (if (major) MAJOR_STEPS else MINOR_STEPS).map { (tonic + it) % 12 }.toSet()
        /** The four chords to try first. */
        val chords get() = (if (major) listOf(0 to "", 5 to "", 7 to "", 9 to "m")
            else listOf(0 to "m", 5 to "m", 8 to "", 10 to "")).map { (step, quality) ->
                ChordLibrary.ROOTS[(tonic + step) % 12] + quality
            }
        /** A low octave of the base note and the octave above it. */
        val lowPitch get() = 40 + Math.floorMod(tonic - 4, 12)
        val highPitch get() = lowPitch + 12
    }

    /** [confidence] is how far the best key leads the second best one. */
    data class Result(val key: Key, val confidence: Double, val other: Key, val change: Key? = null) {
        val certain get() = confidence >= CERTAIN
    }

    /** Settings the desktop checks compare. The defaults are the ones the app uses. */
    data class Tuning(val major: DoubleArray = POP_MAJOR, val minor: DoubleArray = POP_MINOR,
                      val bass: Double = 0.4, val floor: Float = 0.25f, val power: Double = 0.5,
                      val chordWeight: Double = 0.5, val sectionLead: Double = 0.1)

    /** What was heard over a stretch of the song: note balance and chord balance. */
    private class Evidence(val notes: DoubleArray, val chords: DoubleArray)

    fun find(features: GuitarTranscription.Features, tuning: Tuning = Tuning()): Result? {
        val whole = evidence(features, 0, features.frames, tuning)
        // A few stray detections in speech or room noise are not a song.
        if (whole.notes.sum() * features.frameMs < MIN_NOTE_MS) return null
        val (best, second) = rank(whole, tuning)
        // A song that moves between two keys can look like a third one, so name the two keys instead.
        change(features, tuning)?.let { (before, after) ->
            return Result(before[0].first, before[0].second - before[1].second, before[1].first, after)
        }
        return Result(best.first, best.second - second.second, second.first)
    }

    private fun evidence(features: GuitarTranscription.Features, from: Int, to: Int, tuning: Tuning): Evidence {
        val total = DoubleArray(12)
        val chords = DoubleArray(24)
        val window = (CHORD_MS / features.frameMs).toInt()
        for (start in from until to step window) {
            val local = DoubleArray(12)
            val lowest = DoubleArray(12)
            for (frame in start until minOf(start + window, to)) {
                var foundLowest = false
                for (pitch in LOWEST..HIGHEST) {
                    val strength = features.notes[frame * BINS + pitch - FIRST_PITCH].toDouble()
                    if (strength < tuning.floor) continue
                    if (!foundLowest && pitch < BASS_BELOW) {
                        foundLowest = true
                        lowest[pitch % 12] += strength
                    }
                    local[pitch % 12] += strength * (if (pitch < BASS_BELOW) tuning.bass else 1.0)
                }
            }
            for (index in 0 until 12) {
                total[index] += local[index]
            }
            if (local.sum() <= 0) continue
            val chord = (0 until 24).maxBy { index ->
                val root = index % 12
                val tones = local[root] + local[(root + if (index < 12) 4 else 3) % 12] + local[(root + 7) % 12]
                tones + lowest[root] * 0.5
            }
            chords[chord] += local.sum()
        }
        val sum = chords.sum()
        return Evidence(total, if (sum > 0) DoubleArray(24) { chords[it] / sum } else chords)
    }

    private fun rank(evidence: Evidence, tuning: Tuning): List<Pair<Key, Double>> {
        val values = DoubleArray(12) { Math.pow(evidence.notes[it], tuning.power) }
        return (0 until 24).map { index ->
            val key = Key(index % 12, index < 12)
            val profile = if (key.major) tuning.major else tuning.minor
            key to correlation(values, profile, key.tonic) + tuning.chordWeight * chordFit(evidence.chords, key)
        }.sortedByDescending { it.second }
    }

    /** How usual the chords that were heard are in [key], from 0 to 1. */
    private fun chordFit(chords: DoubleArray, key: Key): Double {
        val usual = if (key.major) MAJOR_CHORDS else MINOR_CHORDS
        return (0 until 24).sumOf { chord ->
            chords[chord] * (usual[(if (chord < 12) 0 else 12) + Math.floorMod(chord % 12 - key.tonic, 12)])
        }
    }

    /** The earlier ranking and the later key, when the song clearly settles in two keys that do not share their notes. */
    private fun change(features: GuitarTranscription.Features, tuning: Tuning): Pair<List<Pair<Key, Double>>, Key>? {
        val window = (SECTION_MS / features.frameMs).toInt()
        return (window..features.frames - window step window / 2).mapNotNull { split ->
            val before = rank(evidence(features, 0, split, tuning), tuning)
            val after = rank(evidence(features, split, features.frames, tuning), tuning)
            val lead = minOf(before[0].second - before[1].second, after[0].second - after[1].second)
            val differ = before[0].first.scale.intersect(after[0].first.scale).size <= 5
            if (differ && lead >= tuning.sectionLead) Triple(lead, before, after[0].first) else null
        }.maxByOrNull { it.first }?.let { it.second to it.third }
    }

    private fun correlation(values: DoubleArray, profile: DoubleArray, tonic: Int): Double {
        val valueMean = values.average()
        val profileMean = profile.average()
        var product = 0.0
        var valueSquare = 0.0
        var profileSquare = 0.0
        for (step in 0 until 12) {
            val value = values[(tonic + step) % 12] - valueMean
            val expected = profile[step] - profileMean
            product += value * expected
            valueSquare += value * value
            profileSquare += expected * expected
        }
        val scale = sqrt(valueSquare * profileSquare)
        return if (scale == 0.0) 0.0 else product / scale
    }

    private val MAJOR_STEPS = listOf(0, 2, 4, 5, 7, 9, 11)
    private val MINOR_STEPS = listOf(0, 2, 3, 5, 7, 8, 10)
    internal val KRUMHANSL_MAJOR = doubleArrayOf(6.35, 2.23, 3.48, 2.33, 4.38, 4.09, 2.52, 5.19, 2.39, 3.66, 2.29, 2.88)
    internal val KRUMHANSL_MINOR = doubleArrayOf(6.33, 2.68, 3.52, 5.38, 2.60, 3.53, 2.54, 4.75, 3.98, 2.69, 3.34, 3.17)
    internal val TEMPERLEY_MAJOR = doubleArrayOf(5.0, 2.0, 3.5, 2.0, 4.5, 4.0, 2.0, 4.5, 2.0, 3.5, 1.5, 4.0)
    internal val TEMPERLEY_MINOR = doubleArrayOf(5.0, 2.0, 3.5, 4.5, 2.0, 4.0, 2.0, 4.5, 3.5, 2.0, 1.5, 4.0)
    // Note balance in Western songs (Albrecht and Shanahan, 2013), with the minor seventh that popular songs prefer.
    internal val POP_MAJOR = doubleArrayOf(.238, .006, .111, .006, .137, .094, .016, .214, .009, .080, .008, .081)
    internal val POP_MINOR = doubleArrayOf(.220, .006, .104, .123, .012, .103, .012, .214, .075, .016, .085, .030)
    /** The two above, averaged. Each copes with songs the other gets wrong. */
    internal val BLEND_MAJOR = blend(POP_MAJOR, KRUMHANSL_MAJOR)
    internal val BLEND_MINOR = blend(POP_MINOR, KRUMHANSL_MINOR)

    private fun blend(one: DoubleArray, two: DoubleArray): DoubleArray {
        fun scaled(values: DoubleArray): DoubleArray {
            val mean = values.average()
            val size = sqrt(values.sumOf { (it - mean) * (it - mean) })
            return DoubleArray(12) { (values[it] - mean) / size }
        }
        val first = scaled(one)
        val second = scaled(two)
        return DoubleArray(12) { first[it] + second[it] }
    }

    // How usual each chord is in a key: twelve major chords by distance above the base note, then twelve minor ones.
    private val MAJOR_CHORDS = doubleArrayOf(1.0, .0, .2, .1, .15, .9, .0, .9, .1, .1, .3, .0,
                                             .1, .0, .6, .0, .5, .2, .0, .1, .0, .8, .0, .1)
    private val MINOR_CHORDS = doubleArrayOf(.1, .1, .0, .7, .0, .2, .0, .6, .8, .0, .8, .0,
                                             1.0, .0, .2, .0, .0, .8, .0, .7, .0, .0, .2, .0)
    private const val FIRST_PITCH = 21
    private const val BINS = 88
    private const val LOWEST = 33
    private const val HIGHEST = 88
    private const val BASS_BELOW = 55
    private const val MIN_NOTE_MS = 2000
    private const val CHORD_MS = 1000
    private const val SECTION_MS = 10_000
    private const val CERTAIN = 0.12
}

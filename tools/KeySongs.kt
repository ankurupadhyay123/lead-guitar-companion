package org.guitarcompanion

import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.random.Random

/** Test songs for KeyChecks. The key finder's settings were chosen on [song], not on [freshSong]. */
private const val SONG_RATE = GuitarAudio.SAMPLE_RATE

/** Thirty seconds of guitar: bass, strummed chords and a wandering tune, or the tune alone. */
internal fun song(bank: GuitarAudio.SampleBank, key: KeyFinder.Key, progression: List<Int>, random: Random, band: Boolean): FloatArray {
    val out = FloatArray(SONG_RATE * 31)
    val steps = if (key.major) listOf(0, 2, 4, 5, 7, 9, 11) else listOf(0, 2, 3, 5, 7, 8, 10)
    val beat = random.nextInt(450, 700)
    // The phone starts listening anywhere in a song.
    val firstBar = random.nextInt(4)
    // The chords keep their own time, so every bar has one whatever the tune does.
    if (band) for (bar in 0 until (29_000 + beat * 4 - 1) / (beat * 4)) {
        val start = bar * beat * 4
        val chord = progression[(bar + firstBar) % progression.size]
        val root = key.tonic + chord
        val minorChord = if (key.major) chord in listOf(2, 4, 9) else chord in listOf(0, 5, 7)
        bank.mix(out, Note(40 + Math.floorMod(root - 4, 12), start, beat * 4), .5f)
        for (hit in 0 until 4) for ((index, third) in listOf(0, if (minorChord) 3 else 4, 7, 12).withIndex()) {
            bank.mix(out, Note(50 + Math.floorMod(root - 2, 12) + third, start + hit * beat + index * 9, beat), .22f)
        }
    }
    var degree = listOf(0, 2, 4).random(random)
    var time = 0
    while (time < 29_000) {
        val bar = time / (beat * 4)
        val chord = if (band) progression[(bar + firstBar) % progression.size] else null
        // Tunes come to rest on the home note: over the home chord as the loop comes round, or every four bars when alone.
        val phraseEnd = if (chord == null) time / beat % 16 >= 14
            else (bar + firstBar) % progression.size == 0 && time % (beat * 4) == 0 && random.nextDouble() < .75
        if (phraseEnd) degree = 0
        else if (chord != null && time % (beat * 2) == 0 && random.nextDouble() < .6) {
            degree = steps.indices.filter { Math.floorMod(steps[it] - chord, 12) in listOf(0, 3, 4, 7) }.random(random)
        } else if (chord == null && time % (beat * 2) == 0 && random.nextDouble() < .5) degree = listOf(0, 0, 2, 4).random(random)
        else degree = Math.floorMod(degree + listOf(-2, -1, -1, 1, 1, 2).random(random), 7)
        val length = if (phraseEnd) beat * 2 else beat
        bank.mix(out, Note(60 + Math.floorMod(key.tonic, 12) + steps[degree], time, length), .5f)
        time += length
    }
    return out
}

/** A small speaker loses the bass; add room noise and a short echo. */
internal fun room(samples: FloatArray, random: Random): FloatArray {
    val out = FloatArray(samples.size)
    var low = 0.0
    var low2 = 0.0
    val alpha = 1 - kotlin.math.exp(-2 * PI * 220 / SONG_RATE)
    for (i in samples.indices) {
        low += alpha * (samples[i] - low)
        val high = samples[i] - low
        low2 += alpha * (high - low2)
        out[i] = (high - low2).toFloat()
    }
    for (i in out.indices) if (i >= SONG_RATE / 20) out[i] += out[i - SONG_RATE / 20] * .3f
    val level = sqrt(out.sumOf { (it * it).toDouble() } / out.size)
    val source = java.util.Random(random.nextLong())
    for (i in out.indices) out[i] += (source.nextGaussian() * level * 10.0.pow(-15 / 20.0)).toFloat()
    return out
}

/**
 * A song unlike the tuning ones: other tempos (72 to 83 or 136 to 167 beats a minute), other chord loops, whole guitar
 * chord shapes, picked or alternating-bass patterns, and tunes with dotted rhythms that may rest on the third or fifth.
 */
internal fun freshSong(bank: GuitarAudio.SampleBank, key: KeyFinder.Key, progression: List<Int>, random: Random): FloatArray {
    val out = FloatArray(SONG_RATE * 31)
    val steps = if (key.major) listOf(0, 2, 4, 5, 7, 9, 11) else listOf(0, 2, 3, 5, 7, 8, 10)
    val beat = if (random.nextBoolean()) random.nextInt(360, 441) else random.nextInt(720, 831)
    val pattern = random.nextInt(3)
    val firstBar = random.nextInt(4)
    val bars = 29_000 / (beat * 4)
    for (bar in 0 until bars) {
        if (progression.isEmpty()) break
        val start = bar * beat * 4
        val step = progression[(bar + firstBar) % progression.size]
        val root = Math.floorMod(key.tonic + step, 12)
        val minorChord = if (key.major) step in listOf(2, 4, 9) else step in listOf(0, 5, 7)
        val chord = ChordLibrary.chord(ChordLibrary.ROOTS[root] + if (minorChord) "m" else "")
        val pitches = chord.positions().map { it.pitch() }.sorted()
        when (pattern) {
            0 -> for ((half, up) in listOf(0 to false, 2 to false, 3 to true, 5 to true, 6 to false, 7 to true)) {
                val at = start + half * beat / 2
                for ((index, pitch) in (if (up) pitches.reversed().take(4) else pitches).withIndex())
                    bank.mix(out, Note(pitch, at + index * 12, beat), if (up) .14f else .2f)
            }
            1 -> for (half in 0 until 8) {
                val pitch = if (half == 0) pitches.first() else pitches[1 + listOf(1, 2, 3, 2, 1, 2, 0)[half - 1].coerceAtMost(pitches.size - 2)]
                bank.mix(out, Note(pitch, start + half * beat / 2, beat * 2), if (half == 0) .45f else .3f)
            }
            else -> for (count in 0 until 4) {
                val at = start + count * beat
                if (count % 2 == 0) bank.mix(out, Note(40 + Math.floorMod(root + (if (count == 2) 7 else 0) - 4, 12), at, beat * 2), .5f)
                else for ((index, pitch) in pitches.takeLast(4).withIndex()) bank.mix(out, Note(pitch, at + index * 10, beat), .2f)
            }
        }
    }
    // Two-bar phrases. Every second one, where the loop comes round or after eight bars, comes to rest on the home note.
    val rhythms = listOf(listOf(3, 1, 2, 2), listOf(2, 1, 1, 4), listOf(2, 2, 2, 2), listOf(1, 1, 2, 4), listOf(4, 2, 2))
    val octave = if (random.nextBoolean()) 60 else 55
    var degree = listOf(0, 2, 4).random(random)
    for (bar in 0 until bars) {
        val phraseBar = Math.floorMod(bar + firstBar, 4)
        var half = 0
        val chordStep = progression.getOrNull(Math.floorMod(bar + firstBar, maxOf(1, progression.size)))
        // With chords the tune arrives as the loop returns home; alone it arrives in the last bar.
        val home = if (chordStep != null) phraseBar == 0 && random.nextDouble() < .75 else phraseBar == 3
        val rhythm = if (home) listOf(4, 4) else rhythms.random(random)
        for ((index, length) in rhythm.withIndex()) {
            degree = when {
                home -> 0
                chordStep != null && index == 0 && random.nextDouble() < .6 ->
                    steps.indices.filter { Math.floorMod(steps[it] - chordStep, 12) in listOf(0, 3, 4, 7) }.random(random)
                phraseBar == 1 && index == rhythm.lastIndex -> listOf(0, 2, 4, 4).random(random)
                else -> Math.floorMod(degree + listOf(-2, -1, -1, 1, 1, 2, 3).random(random), 7)
            }
            if (!(home && index == 1)) {
                val sounding = if (home) beat * 3 else length * beat / 2
                bank.mix(out, Note(octave + Math.floorMod(key.tonic - octave, 12) + steps[degree], bar * beat * 4 + half * beat / 2, sounding), .5f)
            }
            half += length
        }
    }
    return out
}

internal val FRESH_USUAL_MAJOR = listOf(listOf(0, 5, 7, 9), listOf(0, 9, 5, 7), listOf(0, 5, 0, 7), listOf(0, 7, 5, 5))
internal val FRESH_USUAL_MINOR = listOf(listOf(0, 5, 7, 8), listOf(0, 5, 0, 7), listOf(0, 7, 5, 0), listOf(0, 8, 5, 7))
internal val FRESH_OTHER_MAJOR = listOf(listOf(0, 7, 9, 5), listOf(0, 4, 5, 7), listOf(0, 2, 7, 0), listOf(0, 9, 2, 7))
internal val FRESH_OTHER_MINOR = listOf(listOf(0, 8, 3, 10), listOf(0, 10, 8, 10), listOf(0, 3, 10, 5), listOf(0, 5, 10, 0))

package org.guitarcompanion

import kotlin.math.roundToInt

internal object PracticeExercises {
    const val MIN_BPM = 30
    const val MAX_BPM = 240

    data class Pattern(val title: String, val counts: String, val strokes: String) {
        val arpeggio get() = strokes == "arp"
    }

    val patterns = listOf(
        Pattern("Quarter-note downstrokes", "One down, two down, three down, four down.", "D-D-D-D-"),
        Pattern("Alternating eighth notes", "One down and up, two down and up, three down and up, four down and up.", "DUDUDUDU"),
        Pattern("Folk strum", "One down, two down and up, and up after three, four down and up.", "D-DU-UDU"),
        Pattern("Four-note arpeggio", "One bass, two next string, three next string, four next string. Pick one string at a time.", "arp"),
    )

    fun strumCues(pattern: Pattern, tempos: List<Int>): List<Pair<Int, String>> = buildList {
        if (pattern.arpeggio) return@buildList
        var barStart = 0
        for (bpm in tempos) {
            for ((step, stroke) in pattern.strokes.withIndex()) {
                val direction = when (stroke) {
                    'D' -> "Down"
                    'U' -> "Up"
                    else -> continue
                }
                add(barStart + beatMs(bpm, step / 2.0) to direction)
            }
            barStart += beatMs(bpm, 4.0)
        }
    }

    fun arpeggio(chord: Chord, bpm: Int): Piece {
        require(bpm in MIN_BPM..MAX_BPM)
        val positions = chord.positions()
        val order = positions + positions.drop(1).dropLast(1).asReversed()
        val notes = order.mapIndexed { index, position ->
            Note(position.pitch(), beatMs(bpm, index.toDouble()), beatMs(bpm, .9))
        }
        return Piece("${chord.name} arpeggio", "Chord practice", "Up and down", beatMs(bpm, order.size.toDouble()), notes)
    }

    fun pattern(input: String): Pattern {
        val value = input.trim()
        patterns.firstOrNull { it.title.equals(value, true) || it.strokes.equals(value, true) }?.let { return it }
        val strokes = value.uppercase().filterNot(Char::isWhitespace)
        require(strokes.length == 8 && strokes.all { it in "DU-" } && strokes.any { it != '-' }) {
            "Enter eight positions using D for down, U for up, and a dash for a rest, or type arp."
        }
        val counts = strokes.mapIndexed { index, stroke ->
            val beat = if (index % 2 == 0) "${index / 2 + 1}" else "and after ${index / 2 + 1}"
            "$beat ${when (stroke) { 'D' -> "down"; 'U' -> "up"; else -> "rest" }}"
        }
        return Pattern("Custom strum", counts.joinToString(", ", postfix = "."), strokes)
    }

    fun chords(input: String, capo: Int = 0): List<Chord> {
        val tokens = input.trim().split(Regex("[\\s,|]+")).filter(String::isNotEmpty)
        require(tokens.size in 1..16) { "Enter one to sixteen chord symbols, for example Cdim7 Em9 C/E." }
        return tokens.map { ChordLibrary.chord(it, capo) }
    }

    private fun root(letter: String, accidental: String): Int {
        val degree = mapOf("C" to 0, "D" to 2, "E" to 4, "F" to 5, "G" to 7, "A" to 9, "B" to 11)
        return Math.floorMod(degree.getValue(letter.uppercase()) + when (accidental) {
            "#", "♯" -> 1
            "b", "♭" -> -1
            else -> 0
        }, 12)
    }

    fun scale(key: String, minor: Boolean) = scale(key, if (minor) 1 else 0)

    fun scale(key: String, mode: Int): List<Note> {
        val match = Regex("([A-Ga-g])([#b♯♭]?)").matchEntire(key.trim())
            ?: throw IllegalArgumentException("Enter a key such as C, F#, or Bb.")
        val (letter, accidental) = match.destructured
        val tonic = 48 + root(letter, accidental)
        val intervals = when (mode) {
            0 -> listOf(0, 2, 4, 7, 9, 12)
            1 -> listOf(0, 3, 5, 7, 10, 12)
            2 -> listOf(0, 2, 4, 5, 7, 9, 11, 12)
            else -> listOf(0, 2, 3, 5, 7, 8, 10, 12)
        }
        return intervals.mapIndexed { index, interval -> Note(tonic + interval, index * 500, 430) }
    }

    fun beatMs(bpm: Int, beat: Double): Int = (beat * 60_000 / bpm).roundToInt()
}

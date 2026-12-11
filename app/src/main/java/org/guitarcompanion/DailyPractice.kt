package org.guitarcompanion

internal object DailyPractice {
    data class Routine(
        val warmup: Chord,
        val changes: List<Chord>,
        val rhythmChord: Chord,
        val rhythm: PracticeExercises.Pattern,
        val arpeggio: Chord,
        val scaleTitle: String,
        val scale: List<Note>,
        val bpm: Int,
    )

    private val openChords by lazy { PracticeExercises.chords("Em C G Am D A Dm") }
    private val transitions = listOf("C G", "Am Em", "D G", "A D", "C Am", "Em G")
    private val keys = listOf("A", "C", "E", "D", "G", "B", "F", "A", "D", "E", "C", "G")
    private val tempos = listOf(60, 65, 70, 55, 75)

    fun routine(number: Long): Routine {
        fun <T> List<T>.pick() = this[Math.floorMod(number, size.toLong()).toInt()]
        val keyIndex = Math.floorMod(number, keys.size.toLong()).toInt()
        val minor = keyIndex % 2 == 0
        val key = keys[keyIndex]
        val scale = PracticeExercises.scale(key, minor)
        return Routine(
            warmup = openChords.pick(),
            changes = PracticeExercises.chords(transitions.pick()),
            rhythmChord = openChords[(Math.floorMod(number, openChords.size.toLong()).toInt() + 1) % openChords.size],
            rhythm = listOf(1, 2, 0).pick().let(PracticeExercises.patterns::get),
            arpeggio = PracticeExercises.chords(listOf("Am", "G", "C", "Dm", "D").pick()).single(),
            scaleTitle = "$key ${if (minor) "minor" else "major"} pentatonic",
            scale = scale,
            bpm = tempos.pick(),
        )
    }
}

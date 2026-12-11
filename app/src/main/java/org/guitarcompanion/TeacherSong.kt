package org.guitarcompanion

internal object TeacherSong {
    const val CAPO = 4
    enum class Pattern(val spoken: String, val beats: Double) {
        INTRO("Pick strings six, four, three, two, three, four", 3.0),
        INTRO_C("Pick strings five, four, three, two, three, four", 3.0),
        VERSE_C("Pick strings five, three, two, one, two, three", 3.0),
        VERSE_D("Pick strings four, three, two, one, two, three", 3.0),
        SWEEP("Sweep down across the sounding strings", 3.0),
        SWEEP_PICK("Sweep down, then pick strings three, one, two, three", 3.0),
        STRUM("Down, down up, down up", 3.0),
        LONG_STRUM("Down, down up, down up, down, down up, down up", 6.0),
    }
    data class Step(val symbol: String, val pattern: Pattern)
    data class Section(val title: String, val steps: List<Step>)
    data class Prepared(val piece: Piece, val cues: List<Pair<Int, String>>)

    private fun intro() = listOf(
        Step("Gmaj7", Pattern.INTRO), Step("Em9", Pattern.INTRO),
        Step("Gmaj7", Pattern.INTRO), Step("Em9", Pattern.INTRO),
    ) + List(4) { Step("Cadd#11", Pattern.INTRO_C) }
    private fun verse() = listOf("Cadd9", "Dadd11", "A7sus4", "Cadd9", "Dadd11", "A7sus4", "Cadd9").map {
        Step(it, if (it == "Dadd11") Pattern.VERSE_D else Pattern.VERSE_C)
    } + Step("Cmaj7sus2", Pattern.SWEEP)
    private fun refrain() = listOf("G", "Em7", "G", "Em7", "Cadd9", "Cadd9", "Cadd9", "Cadd9")
        .map { Step(it, Pattern.LONG_STRUM) }

    val sections = listOf(
        Section("Intro arpeggios", intro() + intro()),
        Section("Kiven karaan", verse()),
        Section("Arpeggios after Kiven karaan", intro()),
        Section("First strumming section", List(3) {
            listOf("Cadd9", "Cadd9", "G5maj7", "G5maj7").map { Step(it, Pattern.STRUM) }
        }.flatten()),
        Section("Arpeggio return", intro() + intro()),
        Section("Ishq-e-di galiyon", listOf("Cadd9", "Dmaj7sus4", "A7sus4", "Cadd9",
            "Dmaj7sus4", "A7sus4", "Cadd9").map { Step(it, Pattern.SWEEP_PICK) } +
            Step("Cmaj7sus2", Pattern.SWEEP)),
        Section("G and E minor seven strumming", refrain() + refrain()),
        Section("C add nine and G five major seven strumming",
            List(2) { listOf(Step("Cadd9", Pattern.LONG_STRUM), Step("G5maj7", Pattern.LONG_STRUM)) }.flatten()),
        Section("Final arpeggio return", intro() + intro()),
        Section("Outro strumming", listOf("G", "Em7", "G", "Em7", "Cadd9", "Cadd9", "Cadd9", "Cadd9", "G")
            .map { Step(it, Pattern.STRUM) }),
    )
    val symbols = sections.flatMap { it.steps }.map { it.symbol }.distinct()

    fun chord(text: String): Chord {
        val symbol = ChordLibrary.parse(text)
        val frets = when (text) {
            "Gmaj7" -> listOf(3,-1,4,0,0,-1)
            "Cadd#11" -> listOf(-1,3,4,0,5,-1)
            "Cadd9" -> listOf(-1,3,0,0,3,0)
            else -> return ChordLibrary.chord(text, CAPO)
        }
        val fingers = if (text == "Cadd9") listOf(0,2,0,0,3,0) else checkNotNull(ChordLibrary.fingers(frets))
        val classes = frets.mapIndexedNotNull { index, fret ->
            if (fret < 0) null else Position(6 - index, fret).pitch() % 12
        }.toSet()
        val chord = Chord(symbol.name, frets, symbol, fingers, CAPO,
            omitted = symbol.allowed - classes)
        check(symbol.allowed.containsAll(classes) && classes.containsAll(symbol.required))
        return chord
    }

    fun prepare(section: Section, bpm: Int, countIn: Boolean = true): Prepared {
        require(bpm in PracticeExercises.MIN_BPM..PracticeExercises.MAX_BPM)
        val notes = mutableListOf<Note>()
        val cues = mutableListOf<Pair<Int, String>>()
        var beat = if (countIn) 3.0 else 0.0
        for (step in section.steps) {
            val chord = chord(step.symbol)
            val positions = chord.positions()
            val duration = PracticeExercises.beatMs(bpm, step.pattern.beats)
            val start = PracticeExercises.beatMs(bpm, beat)
            if (countIn || beat > 0) cues += maxOf(0, start - PracticeExercises.beatMs(bpm, .85)) to chord.name
            fun pick(string: Int, offset: Double) {
                val position = positions.firstOrNull { it.string == string }
                    ?: error("The ${step.symbol} shape does not sound string $string.")
                notes += Note(position.pitch(), start + PracticeExercises.beatMs(bpm, offset),
                    PracticeExercises.beatMs(bpm, .45))
            }
            fun sweep(offset: Double, up: Boolean = false) {
                val order = if (up) positions.asReversed() else positions
                for ((index, position) in order.withIndex()) {
                    val time = start + PracticeExercises.beatMs(bpm, offset) + index * 9
                    notes += Note(position.pitch(), time, minOf(PracticeExercises.beatMs(bpm, .8), start + duration - time))
                }
            }
            when (step.pattern) {
                Pattern.INTRO -> listOf(6,4,3,2,3,4).forEachIndexed { i, string -> pick(string, i * .5) }
                Pattern.INTRO_C -> listOf(5,4,3,2,3,4).forEachIndexed { i, string -> pick(string, i * .5) }
                Pattern.VERSE_C -> listOf(5,3,2,1,2,3).forEachIndexed { i, string -> pick(string, i * .5) }
                Pattern.VERSE_D -> listOf(4,3,2,1,2,3).forEachIndexed { i, string -> pick(string, i * .5) }
                Pattern.SWEEP -> sweep(0.0)
                Pattern.SWEEP_PICK -> {
                    sweep(0.0)
                    listOf(3,1,2,3).forEachIndexed { i, string -> pick(string, 1.0 + i * .5) }
                }
                Pattern.STRUM, Pattern.LONG_STRUM -> repeat(if (step.pattern == Pattern.LONG_STRUM) 2 else 1) { bar ->
                    for ((offset, up) in listOf(0.0 to false, 1.0 to false, 1.5 to true, 2.0 to false, 2.5 to true)) {
                        sweep(bar * 3.0 + offset, up)
                    }
                }
            }
            beat += step.pattern.beats
        }
        val length = PracticeExercises.beatMs(bpm, beat)
        return Prepared(Piece(section.title, "Teacher practice sheet", "Capo four", length, notes.sortedBy { it.startMs }), cues)
    }
}

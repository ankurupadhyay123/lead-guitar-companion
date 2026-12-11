package org.guitarcompanion

import kotlin.math.abs

private val openStrings = intArrayOf(64, 59, 55, 50, 45, 40)
private val noteNames = listOf("C", "C sharp", "D", "D sharp", "E", "F", "F sharp", "G", "G sharp", "A", "A sharp", "B")

fun noteName(pitch: Int): String = noteNames[Math.floorMod(pitch, 12)]

data class Position(val string: Int, val fret: Int) {
    fun instructions() = if (fret == 0) "String $string, open" else "String $string, fret $fret"
    fun pitch() = openStrings[string - 1] + fret
}

data class Note(val pitch: Int, val startMs: Int, val lengthMs: Int, val uncertain: Boolean = false)
data class Chord(val name: String, val frets: List<Int>,
                 internal val symbol: ChordLibrary.Symbol? = null, val fingers: List<Int>? = null,
                 val capo: Int = 0, val omitted: Set<Int> = emptySet()) {
    fun positions() = frets.mapIndexedNotNull { index, fret ->
        if (fret < 0) null else Position(6 - index, fret + capo)
    }

    fun instructions(): String {
        val fingering = fingers ?: Catalog.chordFingers(this)
        val names = listOf("", "Index finger", "Middle finger", "Ring finger", "Pinky")
        val steps = mutableListOf<String>()
        if (capo > 0) steps += "Capo at fret $capo. Fret numbers are measured from the capo"
        if (symbol?.provisional == true) steps += "Provisional G five major seven interpretation. Major seventh with the third omitted"
        if (omitted.isNotEmpty()) steps += "This shape omits " + omitted.sorted().joinToString(", ", transform = ::noteName)
        if (fingering != null) {
            for (finger in 1..4) {
                val strings = frets.indices.filter { fingering[it] == finger }
                if (strings.isEmpty()) continue
                val fret = frets[strings.first()]
                val placement = if (strings.size == 1) "on string ${6 - strings.first()}, fret $fret"
                    else "barre across strings ${6 - strings.first()} through ${6 - strings.last()} at fret $fret"
                steps += "${names[finger]} $placement"
            }
        } else {
            steps += frets.mapIndexedNotNull { index, fret ->
                if (fret > 0) Position(6 - index, fret).instructions() else null
            }
        }
        frets.forEachIndexed { index, fret ->
            if (fret == 0) steps += "Leave string ${6 - index} open"
            if (fret < 0) steps += "Skip string ${6 - index}"
        }
        val lowest = 6 - frets.indexOfFirst { it >= 0 }
        if (lowest in 1..6) steps += "Strum from string $lowest toward string 1, skipping any muted strings"
        return steps.joinToString(". ", postfix = ".")
    }
}
data class Change(val chord: Chord, val startMs: Int, val upstroke: Boolean = false)
data class Piece(
    val title: String,
    val credit: String,
    val section: String,
    val lengthMs: Int,
    val notes: List<Note> = emptyList(),
    val chords: List<Change> = emptyList(),
    val detail: String = "",
    val technique: Technique? = null,
    val maxFret: Int = 22,
) {
    fun fingering() = if (technique == null) {
        finger(notes, maxFret)
    } else {
        Fingering(notes, notes.map { Position(2, it.pitch - 59) }, 0)
    }

    fun chordAt(timeMs: Int) = chords.lastOrNull { it.startMs <= timeMs }?.chord
}

enum class Technique(val label: String) {
    HAMMER_ON("Hammer-on"), PULL_OFF("Pull-off"), SLIDE("Slide"), BEND("Bend"), VIBRATO("Vibrato")
}

enum class Part(val label: String) { LEAD("Lead"), CHORDS("Chords"), BOTH("Both") }

data class Fingering(val notes: List<Note>, val positions: List<Position>, val octaveShift: Int)

fun finger(notes: List<Note>, maxFret: Int = 22): Fingering {
    if (notes.isEmpty()) return Fingering(emptyList(), emptyList(), 0)
    val range = 40..(openStrings.first() + maxFret)
    val shifts = listOf(0, -12, 12, -24, 24, -36, 36)
    val shift = shifts.firstOrNull { candidate -> notes.all { it.pitch + candidate in range } }
        ?: shifts.maxBy { candidate -> notes.count { it.pitch + candidate in range } }
    val playable = notes.map { it.copy(pitch = it.pitch + shift) }.filter { it.pitch in range }
    if (playable.isEmpty()) return Fingering(emptyList(), emptyList(), shift)
    val options = playable.map { note ->
        openStrings.indices.mapNotNull { index ->
            val open = openStrings[index]
            val fret = note.pitch - open
            if (fret in 0..maxFret) Position(index + 1, fret) else null
        }
    }
    fun positionCost(position: Position) = position.fret * 0.11 + if (position.fret == 0) 0.65 else 0.0
    fun movementCost(from: Position, to: Position): Double {
        val distance = if (from.fret == 0 || to.fret == 0) 0 else abs(from.fret - to.fret)
        return distance * 0.75 + (distance - 4).coerceAtLeast(0) * 2.0 + abs(from.string - to.string) * 0.85
    }
    var costs = options.first().map(::positionCost)
    val backtrack = mutableListOf<List<Int>>()
    for (index in 1 until options.size) {
        val previous = options[index - 1]
        val predecessors = options[index].map { to ->
            previous.indices.minBy { from -> costs[from] + movementCost(previous[from], to) }
        }
        val nextCosts = options[index].mapIndexed { next, position ->
            val from = predecessors[next]
            costs[from] + movementCost(previous[from], position) + positionCost(position)
        }
        backtrack.add(predecessors)
        costs = nextCosts
    }
    var choice = costs.indices.minBy { costs[it] }
    val positions = options.indices.reversed().map { index ->
        val position = options[index][choice]
        if (index > 0) choice = backtrack[index - 1][choice]
        position
    }.reversed()
    return Fingering(playable, positions, shift)
}

object Catalog {
    private val c = Chord("C major", listOf(-1, 3, 2, 0, 1, 0))
    private val g = Chord("G major", listOf(3, 2, 0, 0, 0, 3))
    private val f = Chord("F major", listOf(-1, -1, 3, 2, 1, 1))
    private val am = Chord("A minor", listOf(-1, 0, 2, 2, 1, 0))
    private val em = Chord("E minor", listOf(0, 2, 2, 0, 0, 0))

    private val a = Chord("A major", listOf(-1, 0, 2, 2, 2, 0))
    private val d = Chord("D major", listOf(-1, -1, 0, 2, 3, 2))
    private val dm = Chord("D minor", listOf(-1, -1, 0, 2, 3, 1))

    private fun melody(vararg pitches: Int) = pitches.mapIndexed { index, pitch -> Note(pitch, index * 550, 490) }
    val songs = listOf(
        Piece("First Lead Study", "Original practice exercise", "Eight-note phrase", 4400,
            melody(69, 72, 74, 72, 71, 67, 69, 64), listOf(Change(am, 0), Change(em, 2200))),
        Piece("Twinkle, Twinkle, Little Star", "Traditional melody", "Opening", 4400,
            melody(60, 60, 67, 67, 69, 69, 67), listOf(Change(c, 0), Change(f, 2200), Change(c, 3300))),
        Piece("Ode to Joy", "Ludwig van Beethoven", "Opening phrase", 4400,
            melody(64, 64, 65, 67, 67, 65, 64, 62), listOf(Change(c, 0), Change(g, 3850))),
    )

    private val chordShapes = mapOf(
        "major" to listOf(0, 2, 2, 1, 0, 0),
        "minor" to listOf(0, 2, 2, 0, 0, 0),
        "dominant seventh" to listOf(0, 2, 0, 1, 0, 0),
        "major seventh" to listOf(0, 2, 1, 1, 0, 0),
        "minor seventh" to listOf(0, 2, 0, 0, 0, 0),
    )
    private val openFingers = mapOf(
        c.frets to listOf(0, 3, 2, 0, 1, 0),
        g.frets to listOf(2, 1, 0, 0, 0, 3),
        f.frets to listOf(0, 0, 3, 2, 1, 1),
        am.frets to listOf(0, 0, 2, 3, 1, 0),
        em.frets to listOf(0, 2, 3, 0, 0, 0),
        a.frets to listOf(0, 0, 1, 2, 3, 0),
        d.frets to listOf(0, 0, 0, 1, 3, 2),
        dm.frets to listOf(0, 0, 0, 2, 3, 1),
    )
    private val shapeFingers = mapOf(
        "major" to listOf(1, 3, 4, 2, 1, 1),
        "minor" to listOf(1, 3, 4, 1, 1, 1),
        "dominant seventh" to listOf(1, 3, 1, 2, 1, 1),
        "major seventh" to listOf(1, 4, 2, 3, 1, 1),
        "minor seventh" to listOf(1, 3, 1, 1, 1, 1),
    )

    internal fun chordFingers(chord: Chord): List<Int>? {
        openFingers[chord.frets]?.let { return it }
        val root = chord.frets.firstOrNull()?.takeIf { it >= 0 } ?: return null
        val quality = chordShapes.entries.firstOrNull { (_, shape) -> shape.map { it + root } == chord.frets }?.key
            ?: return null
        val fingers = shapeFingers.getValue(quality)
        return if (root > 0) fingers else fingers.map { if (it == 1) 0 else it }
    }

    private val openChords = listOf(c, f, g, am, em, a, d, dm).associateBy { it.name }
    val chords = noteNames.flatMapIndexed { root, name ->
        val rootFret = Math.floorMod(root - 4, 12)
        chordShapes.map { (quality, frets) ->
            val chordName = "$name $quality"
            openChords[chordName] ?: Chord(chordName, frets.map { it + rootFret })
        }
    }

    val techniques = listOf(
        technique(Technique.HAMMER_ON, "Fret string 2 at fret 5 and pick it once. While it rings, bring another fretting finger down firmly at fret 7 on the same string. Aim for a clear second note.", 64, 66),
        technique(Technique.PULL_OFF, "Fret string 2 at frets 5 and 7 with two fingers. Pick fret 7, then gently pull that finger sideways and off the string. Keep fret 5 held so the lower note rings.", 66, 64),
        technique(Technique.SLIDE, "Fret string 2 at fret 5. Pick the note and maintain pressure as you slide the same finger to fret 7.", 64, 66),
        technique(Technique.BEND, "Fret string 2 at fret 7. Pick the note, then push the string sideways to raise its pitch. Start by matching the sound of one fret higher.", 66, 67),
        technique(Technique.VIBRATO, "Fret string 2 at fret 5 and pick once. Rock the fretting finger gently and evenly so the pitch pulses while the note rings.", 64),
    )

    private fun technique(kind: Technique, detail: String, vararg pitches: Int) =
        Piece(kind.label, "Technique lesson", "Practice example", 1500,
            notes = melody(*pitches), detail = detail, technique = kind)
}

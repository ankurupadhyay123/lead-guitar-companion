package org.guitarcompanion

import kotlin.random.Random

internal object EarQuiz {
    enum class Topic(val prompt: String) {
        QUALITY("What is the chord quality?"),
        PROGRESSION("Which progression did you hear? One is the home chord."),
        INTERVAL("Which direction did the second note move?"),
        STRUM("Which strumming pattern did you hear?"),
    }

    data class Option(val label: String, val clip: Piece)
    data class Question(val topic: Topic, val skill: String, val options: List<Option>, val answer: Option) {
        fun comparison(choice: Option): Piece {
            val first = choice.clip
            val offset = first.lengthMs + 750
            return Piece("Answer comparison", "", "", offset + answer.clip.lengthMs,
                first.notes + answer.clip.notes.map { it.copy(startMs = it.startMs + offset) },
                first.chords + answer.clip.chords.map { it.copy(startMs = it.startMs + offset) })
        }
    }

    class Progress(level: Int = 1, recent: List<Boolean> = emptyList(), val misses: MutableMap<String, Int> = mutableMapOf()) {
        var level = level.coerceIn(1, MAX_LEVEL)
            private set
        var recent = recent.takeLast(10)
            private set

        fun record(question: Question, correct: Boolean): Boolean {
            val skill = question.skill
            if (correct) {
                val remaining = (misses[skill] ?: 0) - 1
                if (remaining > 0) misses[skill] = remaining else misses.remove(skill)
            } else {
                misses[skill] = ((misses[skill] ?: 0) + 2).coerceAtMost(6)
            }
            recent = (recent + correct).takeLast(10)
            if (level < MAX_LEVEL && recent.size == 10 && recent.count { it } >= 8) {
                level++
                recent = emptyList()
                return true
            }
            return false
        }
    }

    private const val MAX_LEVEL = 3
    private const val LEAD_IN_MS = 320
    private val qualities = listOf("Major", "Minor", "Dominant seventh", "Minor seventh",
        "Diminished", "Augmented", "Diminished seventh", "Half diminished seventh")
    private val progressions = listOf(listOf(0, 5, 7, 0), listOf(0, 7, 5, 0), listOf(0, 7, 9, 5), listOf(0, 9, 5, 7))
    private val degrees = mapOf(0 to "one", 5 to "four", 7 to "five", 9 to "six minor")
    private val directions = listOf("Up", "Down", "Stayed the same")
    private val rhythms = listOf(
        "Four even downstrokes" to "D-D-D-D-",
        "Eight alternating strums" to "DUDUDUDU",
        "Folk strum" to "D-DU-UDU",
        "Two even downstrokes" to "D---D---",
    )
    private val roots = Catalog.chords.filter { it.name.endsWith(" major") }

    fun question(progress: Progress, previousSkill: String? = null, random: Random = Random.Default): Question {
        val optionCount = progress.level + 1
        fun skill(topic: Topic, index: Int) = "${topic.name}.$index"
        val candidates = Topic.entries.flatMap { topic ->
            val count = if (topic == Topic.INTERVAL) minOf(optionCount, directions.size) else optionCount
            val indices = if (topic == Topic.QUALITY && progress.level >= 2)
                (0 until count).toList() + if (progress.level == 2) listOf(4, 5) else listOf(4, 5, 6, 7)
                else (0 until count).toList()
            indices.map { topic to it }
        }.filter { (topic, index) -> skill(topic, index) != previousSkill }
        val weighted = candidates.flatMap { (topic, index) ->
            List(1 + (progress.misses[skill(topic, index)] ?: 0).coerceIn(0, 6)) { topic to index }
        }
        val (topic, correct) = weighted.random(random)
        val root = random.nextInt(12)
        val voicing = random.nextInt(4)
        val options = when (topic) {
            Topic.QUALITY -> {
                val others = qualities.indices.filter { it != correct &&
                    (if (progress.level == 1) it < 2 else progress.level == 3 || it < 6) }.shuffled(random).take(optionCount - 1)
                (listOf(correct) + others).map { qualities[it] }.map { quality ->
                Option(quality, chordClip(listOf(chord(root, quality.lowercase(), voicing)), 1250))
                }
            }
            Topic.PROGRESSION -> progressions.take(optionCount).map { progression ->
                val chords = progression.map { offset -> chord(root + offset, if (offset == 9) "minor" else "major", voicing) }
                Option(progression.joinToString(", ", transform = degrees::getValue), chordClip(chords, 680))
            }
            Topic.INTERVAL -> {
                val first = random.nextInt(53, 68)
                val distance = if (progress.level == 3) random.nextInt(1, 4) else random.nextInt(3, 8)
                directions.take(optionCount).zip(listOf(first + distance, first - distance, first)).map { (label, second) ->
                    Option(label, notes(first, second))
                }
            }
            Topic.STRUM -> rhythms.take(optionCount).map { (label, strokes) ->
                val guitar = chord(root, "major", voicing)
                val beat = if (progress.level == 1) 800 else 680
                val strums = strokes.mapIndexedNotNull { index, stroke ->
                    if (stroke == '-') null else Change(guitar, LEAD_IN_MS + index * beat / 2, upstroke = stroke == 'U')
                }
                Option(label, Piece("Rhythm example", "", "", LEAD_IN_MS + beat * 4, chords = strums))
            }
        }
        return Question(topic, skill(topic, correct), options.shuffled(random), options[if (topic == Topic.QUALITY) 0 else correct])
    }

    private fun chord(root: Int, quality: String, voicing: Int): Chord {
        val name = "${roots[root % 12].name.removeSuffix(" major")} $quality"
        val standard = ChordLibrary.shapes(ChordLibrary.parse(name)).first()
        val positions = standard.positions()
        val pitchClasses = positions.map { it.pitch() % 12 }.toSet()
        val compact = (pitchClasses.size until positions.size).flatMap { size ->
            positions.windowed(size).filter { window -> window.map { it.pitch() % 12 }.toSet() == pitchClasses }
        }
        val selected = if (voicing == 0 || compact.isEmpty()) positions else compact[(voicing - 1) % compact.size]
        val frets = List(6) { index ->
            selected.firstOrNull { it.string == 6 - index }?.fret ?: -1
        }
        return standard.copy(frets = frets, fingers = ChordLibrary.fingers(frets))
    }

    fun chordClip(chords: List<Chord>, interval: Int = 1250) = Piece(
        "Guitar example", "", "", LEAD_IN_MS + interval * chords.size,
        chords = chords.mapIndexed { index, chord -> Change(chord, LEAD_IN_MS + index * interval) },
    )

    fun notes(vararg pitches: Int) = Piece("Guitar example", "", "", LEAD_IN_MS + pitches.size * 750,
        notes = pitches.mapIndexed { index, pitch -> Note(pitch, LEAD_IN_MS + index * 750, 620) })

    fun practicePhrase(previousRoot: Int, random: Random = Random.Default): Piece {
        val root = (55..66).filter { it != previousRoot }.random(random)
        val scale = listOf(0, 2, 4, 7, 9, 12)
        val middle = List(6) { root + scale.random(random) }
        return Piece("Practice phrase", "Original practice exercise", "Eight-note phrase", 4400,
            notes = (listOf(root) + middle + root).mapIndexed { index, pitch -> Note(pitch, index * 550, 490) })
    }
}

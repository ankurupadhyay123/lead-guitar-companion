package org.guitarcompanion

/**
 * Turn-taking lesson that listens to the learner. The app plays and speaks, then listens; this class only
 * decides what happens next, so it can be checked on a desktop without a phone.
 *
 * Flow: each phrase is learned note by note, then echoed as a whole phrase. After the last phrase the
 * whole melody is echoed when it is short enough.
 */
internal class ListeningSession(notes: List<Note>, positions: List<Position>, private val sayYes: Boolean = false) {
    sealed interface Sound {
        /** Lesson notes with their timing relative to the first one. */
        data class Notes(val notes: List<Note>) : Sound
        data class Say(val text: String) : Sound
        data class Chime(val good: Boolean) : Sound
    }

    data class Listen(val notes: Int, val timeoutMs: Int)

    /** What the app should do now: make these sounds in order, then listen (or wait, when [listen] is null). */
    data class Step(val sounds: List<Sound>, val listen: Listen?, val status: String, val finished: Boolean = false)

    enum class Stage { NOTE, ECHO, WHOLE, PAUSED, DONE }

    val notes: List<Note> = notes.mapIndexed { index, note ->
        val next = notes.getOrNull(index + 1)
        note.copy(lengthMs = note.lengthMs.coerceIn(150, next?.let { it.startMs - note.startMs }?.coerceAtLeast(150) ?: 1500))
    }
    val positions = positions
    val phrases: List<IntRange> = splitPhrases(this.notes)

    var stage = Stage.NOTE
        private set
    private var resumeStage = Stage.NOTE
    var phrase = 0
        private set
    var current = 0
        private set
    private var missesHere = 0
    private var echoFailures = 0
    private var silentRepeats = 0
    private var tuningStreak = 0
    private val firstTry = BooleanArray(this.notes.size) { true }
    /** Mistakes per lesson note, kept for the teacher summary. */
    val mistakes = IntArray(this.notes.size)

    init {
        require(this.notes.isNotEmpty() && this.notes.size == positions.size)
    }

    fun start(): Step {
        val intro = "Listening practice. ${notes.size} notes in ${phrases.size} " +
            (if (phrases.size == 1) "phrase" else "phrases") + ". I play each note, then you play it."
        return noteStep(listOf(Sound.Say(intro)))
    }

    /** A pluck heard while listening: its pitch summary (null when unclear) and time from the first pluck. */
    data class Pluck(val heard: Heard?, val atMs: Int)

    /**
     * False for sounds that are probably a voice or noise rather than a string. A sound matching a lesson note
     * needs only a fairly steady pitch; anything else must be a confident, steady note before it is called a mistake.
     */
    fun believable(heard: Heard, interrupted: Boolean = false): Boolean {
        if (heard.steadiness < MIN_STEADINESS) return false
        val expected = if (stage == Stage.NOTE) current..current else echoRange()
        return expected.any { kotlin.math.abs(heard.midi - notes[it].pitch) <= .35 } ||
            !interrupted && heard.confidence >= MIN_MISTAKE_CONFIDENCE && heard.steadiness >= MIN_MISTAKE_STEADINESS
    }

    /** Called with the plucks heard in one listening turn, or with a level problem to read out. */
    fun heard(plucks: List<Pluck>, quality: String? = null): Step {
        silentRepeats = 0
        if (quality != null) return listenAgain(listOf(Sound.Say(quality)))
        return when (stage) {
            Stage.NOTE -> heardNote(plucks.firstOrNull()?.heard)
            Stage.ECHO, Stage.WHOLE -> heardPhrase(plucks.map { pluck -> pluck.heard?.let { PhraseJudge.Played(it.midi, pluck.atMs) } })
            Stage.PAUSED, Stage.DONE -> pausedStep()
        }
    }

    private fun heardNote(heard: Heard?): Step {
        val verdict = NoteJudge.judge(notes[current].pitch, positions[current], heard)
        if (verdict.kind == NoteJudge.Kind.OUT_OF_TUNE) {
            tuningStreak++
            if (tuningStreak >= 2) {
                return listenAgain(listOf(Sound.Chime(false), Sound.Say("Your guitar may be out of tune. " +
                    "Tune with GuitarTuna, then press Repeat. ${positions[current].instructions()}.")))
            }
        } else if (verdict.counts) tuningStreak = 0
        if (verdict.correct) {
            missesHere = 0
            current++
            val sounds = mutableListOf<Sound>(Sound.Chime(true))
            if (sayYes) sounds += Sound.Say("Yes.")
            if (current > phrases[phrase].last) {
                stage = Stage.ECHO
                echoFailures = 0
                return echoStep(sounds + Sound.Say(echoIntro()))
            }
            return noteStep(sounds)
        }
        if (!verdict.counts) return listenAgain(listOf(Sound.Say(verdict.message)))
        mistakes[current]++
        firstTry[current] = false
        missesHere++
        val sounds = mutableListOf<Sound>(Sound.Chime(false), Sound.Say(verdict.message))
        if (missesHere >= 2 && verdict.heardPitch != null) {
            sounds += Sound.Say("Your note, then the lesson note.")
            sounds += Sound.Notes(listOf(Note(verdict.heardPitch, 0, 700), Note(notes[current].pitch, 900, 900)))
            missesHere = 0
        }
        return listenAgain(sounds)
    }

    private fun heardPhrase(plucks: List<PhraseJudge.Played?>): Step {
        val range = if (stage == Stage.WHOLE) notes.indices else phrases[phrase]
        val target = notes.slice(range)
        val result = PhraseJudge.judge(target, positions.slice(range), plucks, range.first + 1)
        if (result.correct) {
            echoFailures = 0
            val sounds = mutableListOf<Sound>(Sound.Chime(true), Sound.Say(result.message))
            if (stage == Stage.WHOLE || phrase == phrases.lastIndex) {
                if (stage == Stage.ECHO && phrases.size > 1 && notes.size <= WHOLE_LIMIT) {
                    stage = Stage.WHOLE
                    return echoStep(sounds + Sound.Say("Now the whole melody, ${notes.size} notes."))
                }
                stage = Stage.DONE
                return Step(sounds + Sound.Say(summary()), null, summary(), finished = true)
            }
            phrase++
            current = phrases[phrase].first
            stage = Stage.NOTE
            return noteStep(sounds + Sound.Say("Next phrase."))
        }
        result.firstError?.let { mistakes[range.first + it]++ }
        echoFailures++
        if (echoFailures >= 2 && result.firstError != null) {
            // Go back to note-by-note from the first missed note.
            echoFailures = 0
            stage = Stage.NOTE
            current = range.first + result.firstError
            phrase = phrases.indexOfFirst { current in it }
            return noteStep(listOf(Sound.Chime(false), Sound.Say(result.message + " Let's go note by note from there.")))
        }
        return echoStep(listOf(Sound.Chime(false), Sound.Say(result.message + " Listen again.")))
    }

    /** No clear note heard before the listening timeout; [unclear] when there were only sounds without a pitch. */
    fun silence(unclear: Boolean = false): Step {
        val hint = if (unclear) listOf(Sound.Say("I couldn't hear a clear note. Pluck once and let it ring.")) else emptyList()
        silentRepeats++
        if (silentRepeats >= 3) {
            resumeStage = stage
            stage = Stage.PAUSED
            return pausedStep()
        }
        return when (stage) {
            Stage.NOTE -> noteStep(hint)
            Stage.ECHO, Stage.WHOLE -> echoStep(hint)
            Stage.PAUSED, Stage.DONE -> pausedStep()
        }
    }

    fun repeat(): Step {
        silentRepeats = 0
        if (stage == Stage.PAUSED) stage = resumeStage
        return when (stage) {
            Stage.NOTE -> noteStep(emptyList())
            Stage.ECHO, Stage.WHOLE -> echoStep(emptyList())
            else -> pausedStep()
        }
    }

    fun skip(): Step {
        silentRepeats = 0
        if (stage == Stage.PAUSED) stage = resumeStage
        when (stage) {
            Stage.NOTE -> {
                firstTry[current] = false
                current++
                if (current > phrases[phrase].last) {
                    stage = Stage.ECHO
                    return echoStep(listOf(Sound.Say("Skipped. " + echoIntro())))
                }
                return noteStep(listOf(Sound.Say("Skipped.")))
            }
            Stage.ECHO, Stage.WHOLE -> {
                if (stage == Stage.WHOLE || phrase == phrases.lastIndex) {
                    stage = Stage.DONE
                    return Step(listOf(Sound.Say(summary())), null, summary(), finished = true)
                }
                phrase++
                current = phrases[phrase].first
                stage = Stage.NOTE
                return noteStep(listOf(Sound.Say("Skipped to the next phrase.")))
            }
            else -> return pausedStep()
        }
    }

    fun pause(): Step {
        if (stage != Stage.PAUSED && stage != Stage.DONE) {
            resumeStage = stage
            stage = Stage.PAUSED
        }
        return pausedStep()
    }

    fun summary(): String {
        val clean = firstTry.count { it }
        return "Melody complete. $clean of ${notes.size} notes right the first time."
    }

    private fun pausedStep() = if (stage == Stage.DONE) Step(emptyList(), null, summary(), finished = true)
        else Step(listOf(Sound.Say("Paused. Press Repeat or the headset button to continue.")), null,
            "Paused. Press Repeat or the headset button to continue.")

    private fun echoIntro(): String {
        val range = phrases[phrase]
        return "Now play notes ${range.first + 1} to ${range.last + 1} together, after you hear them."
    }

    private fun noteLabel(index: Int) = "Note ${index + 1}. ${noteName(notes[index].pitch)}. ${positions[index].instructions()}."

    private fun noteStep(before: List<Sound>): Step {
        val note = notes[current]
        return Step(before + Sound.Notes(listOf(Note(note.pitch, 0, 900))) + Sound.Say(noteLabel(current)),
            Listen(1, NOTE_TIMEOUT_MS), noteLabel(current))
    }

    private fun listenAgain(before: List<Sound>) = Step(before,
        Listen(if (stage == Stage.NOTE) 1 else echoRange().count(), if (stage == Stage.NOTE) NOTE_TIMEOUT_MS else echoTimeout()),
        if (stage == Stage.NOTE) noteLabel(current) else "Play notes ${echoRange().first + 1} to ${echoRange().last + 1}.")

    private fun echoRange() = if (stage == Stage.WHOLE) notes.indices else phrases[phrase]

    private fun echoTimeout(): Int {
        val range = echoRange()
        val length = notes[range.last].startMs + notes[range.last].lengthMs - notes[range.first].startMs
        return NOTE_TIMEOUT_MS + length * 2
    }

    private fun echoStep(before: List<Sound>): Step {
        val range = echoRange()
        val origin = notes[range.first].startMs
        val phraseNotes = notes.slice(range).map { it.copy(startMs = it.startMs - origin) }
        return Step(before + Sound.Notes(phraseNotes), Listen(range.count(), echoTimeout()),
            "Play notes ${range.first + 1} to ${range.last + 1}.")
    }

    companion object {
        const val NOTE_TIMEOUT_MS = 8000
        const val MIN_STEADINESS = .5
        const val MIN_MISTAKE_CONFIDENCE = .8
        const val MIN_MISTAKE_STEADINESS = .85
        const val WHOLE_LIMIT = 24

        /** Phrases of 3 to 6 notes, split at the longest gap so musical phrases stay together. */
        fun splitPhrases(notes: List<Note>): List<IntRange> {
            val result = mutableListOf<IntRange>()
            var start = 0
            while (start < notes.size) {
                val remaining = notes.size - start
                if (remaining <= 6) {
                    result += start until notes.size
                    break
                }
                // Choose the end (3rd to 6th note) with the largest gap after it, preferring 4 to 5 notes.
                val end = (start + 2..start + 5).filter { notes.size - (it + 1) >= 3 || it + 1 == notes.size }
                    .maxByOrNull { index ->
                        val gap = notes[index + 1].startMs - (notes[index].startMs + notes[index].lengthMs)
                        val ioi = notes[index + 1].startMs - notes[index].startMs
                        gap * 2 + ioi + if (index - start + 1 in 4..5) 120 else 0
                    } ?: (start + 3)
                result += start..end
                start = end + 1
            }
            return result
        }
    }
}

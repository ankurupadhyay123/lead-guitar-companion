package org.guitarcompanion

import java.text.Normalizer
import java.util.Locale

internal object EarSongCatalog {
    data class Song(val piece: Piece, val bpm: Int, val aliases: String = "")

    private const val TRADITIONAL = "Traditional"
    private val pitches = mapOf('C' to 0, 'D' to 2, 'E' to 4, 'F' to 5, 'G' to 7, 'A' to 9, 'B' to 11)

    // Single-note guitar arrangements of familiar openings and refrains.
    val songs = listOf(
        melody("Amazing Grace", TRADITIONAL, 86,
            "G3:2 C4:4 E4 C4 E4:4 D4:2 C4:4 A3:2 G3:4 G3:2 C4:4 E4 C4 E4:4 D4 E4 G4:8",
            aliases = "New Britain"),
        melody("Auld Lang Syne", TRADITIONAL, 92,
            "G3:2 C4:3 C4 C4:2 E4:2 D4:3 C4 D4:2 E4:2 C4:3 C4 E4:2 G4:2 A4:6",
            aliases = "New Year"),
        melody("Beethoven's Fifth Symphony", "Ludwig van Beethoven", 108,
            "G4 G4 G4 Eb4:8 F4 F4 F4 D4:10", aliases = "Symphony No 5 C minor"),
        melody("Brahms' Lullaby", "Johannes Brahms", 80,
            "E4 E4 G4:4 E4 E4 G4:4 E4 G4 C5:2 B4:2 A4:2 A4:2 G4:4",
            aliases = "Wiegenlied Cradle Song"),
        melody("Deck the Halls", TRADITIONAL, 104,
            "G4:3 F4 E4:2 D4:2 C4:2 D4:2 E4:2 C4:2 D4 E4 F4 D4 E4:3 D4 C4:2 B3:2 C4:4"),
        melody("Frère Jacques", TRADITIONAL, 96,
            "C4:2 D4:2 E4:2 C4:2 C4:2 D4:2 E4:2 C4:2 E4:2 F4:2 G4:4 E4:2 F4:2 G4:4 G4 A4 G4 F4 E4:2 C4:2 G4 A4 G4 F4 E4:2 C4:2 C4:2 G3:2 C4:4",
            aliases = "Brother John Are You Sleeping"),
        melody("Für Elise", "Ludwig van Beethoven", 82,
            "E4 D#4 E4 D#4 E4 B3 D4 C4 A3:4", aliases = "Fur Elise WoO 59", subdivision = 3),
        melody("Greensleeves", TRADITIONAL, 96,
            "A3:2 C4:4 D4:2 E4:3 F4 E4:2 D4:4 B3:2 G3:3 A3 B3:2 C4:4 A3:2 A3:3 G#3 A3:2 B3:4 G#3:2 E3:4",
            aliases = "What Child Is This"),
        melody("Happy Birthday to You", "Mildred J. Hill", 92,
            "G3 G3 A3:2 G3:2 C4:2 B3:4 G3 G3 A3:2 G3:2 D4:2 C4:4 G3 G3 G4:2 E4:2 C4:2 B3:2 A3:4 F4 F4 E4:2 C4:2 D4:2 C4:6",
            aliases = "Good Morning to All"),
        melody("Hot Cross Buns", TRADITIONAL, 92,
            "E4:2 D4:2 C4:4 E4:2 D4:2 C4:4 C4 C4 C4 C4 D4 D4 D4 D4 E4:2 D4:2 C4:4"),
        melody("Jingle Bells", "James Lord Pierpont", 100,
            "E4:2 E4:2 E4:4 E4:2 E4:2 E4:4 E4:2 G4:2 C4:3 D4 E4:8",
            section = "Refrain"),
        melody("London Bridge Is Falling Down", TRADITIONAL, 98,
            "G4:3 A4 G4:2 F4:2 E4:2 F4:2 G4:4 D4:2 E4:2 F4:4 E4:2 F4:2 G4:4 G4:3 A4 G4:2 F4:2 E4:2 F4:2 G4:4 D4:4 G4:4 E4:2 C4:6"),
        melody("Mary Had a Little Lamb", TRADITIONAL, 98,
            "E4:2 D4:2 C4:2 D4:2 E4:2 E4:2 E4:4 D4:2 D4:2 D4:4 E4:2 G4:2 G4:4 E4:2 D4:2 C4:2 D4:2 E4:2 E4:2 E4:2 E4:2 D4:2 D4:2 E4:2 D4:2 C4:8"),
        melody("Minuet in G", "Christian Petzold", 100,
            "D4:2 G3 A3 B3 C4 D4:2 G3:2 G3:2 E4:2 C4 D4 E4 F#4 G4:2 G3:2 G3:2",
            aliases = "Bach BWV Anh 114 Notebook for Anna Magdalena"),
        melody("Oh! Susanna", "Stephen Foster", 102,
            "C4 D4 E4:2 G4:2 G4:3 A4 G4:2 E4:2 C4:3 D4 E4:2 E4:2 D4:2 C4:2 D4:4"),
        melody("Old MacDonald Had a Farm", TRADITIONAL, 100,
            "G4:2 G4:2 G4:2 D4:2 E4:2 E4:2 D4:4 B4:2 B4:2 A4:2 A4:2 G4:6"),
        melody("Row, Row, Row Your Boat", TRADITIONAL, 96,
            "C4:3 C4:3 C4:2 D4 E4:3 E4:2 D4 E4:2 F4 G4:6",
            subdivision = 3),
        melody("Silent Night", "Franz Xaver Gruber", 84,
            "G4:6 A4:2 G4:4 E4:12 G4:6 A4:2 G4:4 E4:12 D5:8 D5:4 B4:12 C5:8 C5:4 G4:12",
            aliases = "Stille Nacht", subdivision = 4),
        melody("We Wish You a Merry Christmas", TRADITIONAL, 106,
            "G3:2 C4:2 C4 D4 C4 B3 A3:4 A3:2 D4:2 D4 E4 D4 C4 B3:4 G3:2 E4:2 E4 F4 E4 D4 C4:4 A3:2 G3 G3 A3:2 D4:2 B3:2 C4:6"),
        melody("When the Saints Go Marching In", TRADITIONAL, 100,
            "C4:2 E4:2 F4:2 G4:6 C4:2 E4:2 F4:2 G4:6 C4:2 E4:2 F4:2 G4:2 E4:2 C4:2 E4:2 D4:6"),
        melody("Yankee Doodle", TRADITIONAL, 102,
            "C4:2 C4:2 D4:2 E4:2 C4:2 E4:2 D4:4 C4:2 C4:2 D4:2 E4:2 C4:4 B3:4 C4:2 C4:2 D4:2 E4:2 F4:2 E4:2 D4:2 C4:2 B3:2 G3:2 A3:2 B3:2 C4:4 C4:4"),
    )

    private val separators = Regex("[^\\p{L}\\p{N}]+")
    private val marks = Regex("\\p{M}+")
    private fun normalized(value: String) = Normalizer.normalize(value, Normalizer.Form.NFD)
        .replace(marks, "").lowercase(Locale.ROOT).replace(separators, " ").trim()

    fun matches(query: String, vararg fields: String): Boolean {
        val searchable = normalized(fields.joinToString(" "))
        val phrase = query.replace(Regex("\\b(search|find|show|please|play|for|me|by|songs?)\\b",
            RegexOption.IGNORE_CASE), " ")
        return normalized(phrase).split(' ').all { it in searchable }
    }

    // Unmarked notes last one subdivision. A suffix such as :3 gives the duration in subdivisions.
    private fun melody(title: String, composer: String, bpm: Int, score: String, aliases: String = "",
                       subdivision: Int = 2, section: String = "Opening"): Song {
        var ticks = 0
        val notes = score.split(' ').map { token ->
            val parts = token.split(':', limit = 2)
            val name = parts.first()
            val accidental = when (name.getOrNull(1)) {
                '#' -> 1
                'b' -> -1
                else -> 0
            }
            val midi = (name.last().digitToInt() + 1) * 12 + pitches.getValue(name.first()) + accidental
            val start = PracticeExercises.beatMs(bpm, ticks.toDouble() / subdivision)
            ticks += parts.getOrNull(1)?.toInt() ?: 1
            val end = PracticeExercises.beatMs(bpm, ticks.toDouble() / subdivision)
            Note(midi, start, (end - start) * 92 / 100)
        }
        val length = PracticeExercises.beatMs(bpm, ticks.toDouble() / subdivision)
        return Song(Piece(title, composer, section, length, notes), bpm, aliases)
    }
}

package org.guitarcompanion

import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.ArrayDeque
import java.util.PriorityQueue
import kotlin.math.roundToInt

internal object MidiImport {
    data class MidiNote(val pitch: Int, val channel: Int, val start: Long, val end: Long)

    data class Track(val index: Int, val name: String, val notes: List<MidiNote>, val instrument: String = "") {
        val pitched = notes.filter { it.channel != PERCUSSION }
        val range = notes.minOfOrNull { it.pitch }?.let { it..notes.maxOf { note -> note.pitch } }
        val label get() = if (instrument.isNotEmpty()) "$instrument, part ${index + 1}" else if (name.isBlank()) "Track ${index + 1}" else "Track ${index + 1}, $name"
    }

    class Song internal constructor(val tracks: List<Track>, private val clocks: List<(Long) -> Double>) {
        private val melodicTracks = tracks.filter { it.pitched.isNotEmpty() }
        val playableParts = melodicTracks
        val suggestedTrack: Int? = suggest(melodicTracks)

        fun usesSkyline(track: Track): Boolean = if (melodicTracks.isEmpty()) {
            tracks.count { it.notes.isNotEmpty() } == 1
        } else melodicTracks.size == 1 && track.pitched.isNotEmpty()

        fun prepare(track: Track, title: String): Piece = prepareTrack(track, title, usesSkyline(track))

        fun prepareAll(title: String): Piece {
            val parts = tracks.filter { it.notes.isNotEmpty() }.map { prepareTrack(it, title, false, allChannels = true) }
            require(parts.isNotEmpty()) { "This MIDI file has no notes to export." }
            val notes = parts.flatMap { it.notes }.sortedBy { it.startMs }
            return forPlayback(Piece(title, "MIDI import", "All tracks", parts.maxOf { it.lengthMs },
                notes, maxFret = 24))
        }

        private fun prepareTrack(track: Track, title: String, useSkyline: Boolean, allChannels: Boolean = false): Piece {
            val selected = if (useSkyline) skyline(track.pitched.ifEmpty { track.notes }) else if (allChannels) track.notes else track.pitched
            require(selected.isNotEmpty()) { "This track has no notes to practice." }
            val shift = OCTAVE_SHIFTS.maxBy { offset -> selected.count { it.pitch + offset in GUITAR_RANGE } }
            val clock = clocks[track.index]
            var folded = false
            val notes = selected.map { source ->
                var pitch = source.pitch + shift
                if (pitch !in GUITAR_RANGE) {
                    folded = true
                    while (pitch < GUITAR_RANGE.first) pitch += 12
                    while (pitch > GUITAR_RANGE.last) pitch -= 12
                }
                val start = milliseconds(clock(source.start))
                val end = milliseconds(clock(source.end))
                Note(pitch, start, (end - start).coerceAtLeast(1))
            }
            val description = buildList {
                add(track.label)
                if (useSkyline) add("Highest notes")
                if (shift != 0) {
                    val octaves = kotlin.math.abs(shift / 12)
                    add("Moved ${if (shift < 0) "down" else "up"} $octaves ${if (octaves == 1) "octave" else "octaves"}")
                }
                if (folded) add("Some notes needed individual octave shifts")
                if (notes.any { it.pitch > 86 }) add("Some notes need a 23rd or 24th fret")
            }.joinToString(". ")
            return Piece(title, "MIDI import", description, notes.maxOf { it.startMs + it.lengthMs },
                notes, maxFret = 24)
        }
    }

    private data class Tempo(val tick: Long, val microsPerQuarter: Int)
    private data class Parsed(val track: Track, val tempos: List<Tempo>)

    // A selected track can enter well into the song. Keep its original timeline
    // in the library and start the standalone practice audio at the first note.
    fun forPlayback(piece: Piece): Piece {
        val first = piece.notes.minOfOrNull { it.startMs } ?: return piece
        if (first == 0) return piece
        return piece.copy(lengthMs = piece.lengthMs - first,
            notes = piece.notes.map { it.copy(startMs = it.startMs - first) })
    }

    fun read(source: InputStream): Song {
        val input = DataInputStream(BufferedInputStream(source))
        require(input.readInt() == HEADER) { "Choose a Standard MIDI File." }
        val headerSize = input.readInt()
        require(headerSize in 6..MAX_FILE_BYTES) { "The MIDI header is invalid." }
        val format = input.readUnsignedShort()
        val trackCount = input.readUnsignedShort()
        val division = input.readUnsignedShort()
        require(format in 0..2 && trackCount > 0 && (format != 0 || trackCount == 1)) {
            "The MIDI format or track count is invalid."
        }
        require(trackCount <= MAX_TRACKS) { "This MIDI file has too many tracks to list." }
        require(division != 0) { "The MIDI timing division is invalid." }
        skip(input, headerSize - 6)
        var bytes = headerSize.toLong() + 8
        var notesRemaining = MAX_NOTES
        val parsed = ArrayList<Parsed>(trackCount)
        while (parsed.size < trackCount) {
            val chunk = input.readInt()
            val size = input.readInt()
            bytes += size.toLong() + 8
            require(size >= 0 && bytes <= MAX_FILE_BYTES) { "This MIDI file is too large or damaged." }
            if (chunk == TRACK) {
                val data = ByteArray(size)
                input.readFully(data)
                val track = readTrack(data, parsed.size, notesRemaining)
                parsed.add(track)
                notesRemaining -= track.track.notes.size
            } else skip(input, size)
        }
        val clocks = if (format == 2) {
            parsed.map { clock(division, it.tempos) }
        } else {
            val tempos = parsed.first().tempos.ifEmpty { parsed.flatMap { it.tempos } }
            val shared = clock(division, tempos)
            List(trackCount) { shared }
        }
        return Song(parsed.map { it.track }, clocks)
    }

    private fun readTrack(data: ByteArray, index: Int, noteLimit: Int): Parsed {
        val reader = TrackBytes(data)
        val notes = mutableListOf<MidiNote>()
        val tempos = mutableListOf<Tempo>()
        val pending = HashMap<Int, ArrayDeque<Long>>()
        var tick = 0L
        var runningStatus = 0
        var name = ""
        var noteCount = 0
        val programs = IntArray(16)
        val instruments = IntArray(128)
        while (reader.remaining > 0) {
            tick += reader.variable()
            val first = reader.peek()
            val status = if (first < 0x80) runningStatus else reader.byte()
            when (status) {
                0xff -> {
                    runningStatus = 0
                    val type = reader.byte()
                    val size = reader.variable()
                    when {
                        type == 0x2f -> {
                            reader.skip(size)
                            break
                        }
                        type == 0x03 && name.isEmpty() -> name = reader.name(size)
                        type == 0x51 && size == 3 -> {
                            val value = (reader.byte() shl 16) or (reader.byte() shl 8) or reader.byte()
                            require(value > 0) { "The MIDI file has an invalid tempo." }
                            tempos.add(Tempo(tick, value))
                        }
                        else -> reader.skip(size)
                    }
                }
                0xf0, 0xf7 -> {
                    runningStatus = 0
                    reader.skip(reader.variable())
                }
                in 0x80..0xef -> {
                    runningStatus = status
                    val kind = status and 0xf0
                    val channel = status and 0x0f
                    val value = reader.data()
                    val second = if (kind == 0xc0 || kind == 0xd0) 0 else reader.data()
                    val key = channel * 128 + value
                    if (kind == 0xc0) programs[channel] = value
                    if (kind == 0x90 && second != 0) {
                        require(++noteCount <= noteLimit) { "This MIDI file contains too many notes to import." }
                        if (channel != PERCUSSION) instruments[programs[channel]]++
                        pending.getOrPut(key) { ArrayDeque() }.addLast(tick)
                    } else if (kind == 0x80 || kind == 0x90) {
                        val starts = pending[key]
                        val start = starts?.pollFirst()
                        if (start != null) notes.add(MidiNote(value, channel, start, tick))
                        if (starts?.isEmpty() == true) pending.remove(key)
                    }
                }
                else -> error("The MIDI track contains an invalid event.")
            }
        }
        // Some writers omit the final Note Off. End remaining notes with the track.
        for ((key, starts) in pending) {
            starts.forEach { notes.add(MidiNote(key % 128, key / 128, it, tick)) }
        }
        notes.sortWith(compareBy(MidiNote::start, MidiNote::pitch, MidiNote::channel, MidiNote::end))
        return Parsed(Track(index, name, notes, instruments.indices.maxBy { instruments[it] }.let {
            if (instruments[it] == 0) "" else GeneralMidi.names[it]
        }), tempos)
    }

    private fun clock(division: Int, tempos: List<Tempo>): (Long) -> Double {
        if (division and 0x8000 != 0) {
            val fps = when (val encoded = (division shr 8).toByte().toInt()) {
                -29 -> 30000.0 / 1001
                -24, -25, -30 -> -encoded.toDouble()
                else -> error("The MIDI file has an invalid SMPTE frame rate.")
            }
            val ticksPerFrame = division and 0xff
            require(ticksPerFrame > 0) { "The MIDI file has an invalid SMPTE timing division." }
            return { it * 1000.0 / (fps * ticksPerFrame) }
        }

        val changes = (listOf(Tempo(0, 500000)) + tempos).sortedBy { it.tick }
        val millis = DoubleArray(changes.size)
        for (index in 1 until changes.size) {
            val previous = changes[index - 1]
            millis[index] = millis[index - 1] +
                (changes[index].tick - previous.tick) * (previous.microsPerQuarter / (1000.0 * division))
        }
        return { tick ->
            var low = 0
            var high = changes.size
            while (low + 1 < high) {
                val middle = (low + high) / 2
                if (changes[middle].tick <= tick) low = middle else high = middle
            }
            millis[low] + (tick - changes[low].tick) * (changes[low].microsPerQuarter / (1000.0 * division))
        }
    }

    private fun milliseconds(value: Double): Int {
        require(value <= Int.MAX_VALUE / 48.0 - 1) { "This track is too long to play as a guitar WAV." }
        return value.roundToInt()
    }

    private data class LineScore(val track: Int, val single: Double, val pitch: Double, val coverage: Double)

    private fun suggest(tracks: List<Track>): Int? {
        val firstTick = tracks.minOfOrNull { it.pitched.first().start } ?: return null
        val span = (tracks.maxOf { track -> track.pitched.maxOf { it.end } } - firstTick).coerceAtLeast(1)
        val scores = tracks.map { track ->
            val edges = track.pitched.flatMap { listOf(it.start to 1, it.end to -1) }.sortedBy { it.first }
            var active = 0
            var last = edges.first().first
            var sounding = 0L
            var single = 0L
            for ((tick, change) in edges) {
                if (active > 0) sounding += tick - last
                if (active == 1) single += tick - last
                last = tick
                active += change
            }
            val weight = track.pitched.sumOf { (it.end - it.start).coerceAtLeast(1) }
            val pitch = track.pitched.sumOf { (it.end - it.start).coerceAtLeast(1) * it.pitch } / weight.toDouble()
            LineScore(track.index, if (sounding > 0) single / sounding.toDouble() else 1.0, pitch, sounding.toDouble() / span)
        }
        val candidates = scores.filter { it.single >= .80 && it.coverage >= .45 }
        return candidates.maxByOrNull { it.pitch }?.track
            ?: scores.maxWithOrNull(compareBy<LineScore> { it.single * it.coverage }.thenBy { it.pitch })?.track
    }

    private fun skyline(notes: List<MidiNote>): List<MidiNote> {
        val chosen = mutableListOf<MidiNote>()
        val active = PriorityQueue<MidiNote>(compareByDescending(MidiNote::pitch).thenByDescending(MidiNote::start))
        var next = 0
        var tick = notes.first().start
        var winner: MidiNote? = null
        while (next < notes.size || active.isNotEmpty()) {
            while (next < notes.size && notes[next].start == tick) active.add(notes[next++])
            while (active.peek()?.let { it.end <= tick } == true) active.remove()
            val top = active.peek()
            val boundary = minOf(notes.getOrNull(next)?.start ?: Long.MAX_VALUE, top?.end ?: Long.MAX_VALUE)
            if (top != null) {
                if (top === winner || (winner?.pitch == top.pitch && top.start < tick)) {
                    chosen[chosen.lastIndex] = chosen.last().copy(end = boundary)
                } else chosen.add(top.copy(start = tick, end = boundary))
            }
            winner = top
            tick = boundary
        }
        return chosen
    }

    private fun skip(input: DataInputStream, size: Int) {
        var left = size
        while (left > 0) {
            val skipped = input.skipBytes(left)
            if (skipped == 0) {
                input.readByte()
                left--
            } else left -= skipped
        }
    }

    private class TrackBytes(private val data: ByteArray) {
        private var position = 0
        val remaining get() = data.size - position

        fun peek(): Int {
            require(remaining > 0) { "The MIDI track ended unexpectedly." }
            return data[position].toInt() and 0xff
        }

        fun byte(): Int = peek().also { position++ }

        fun data(): Int = byte().also { require(it < 0x80) { "The MIDI track has an invalid data byte." } }

        fun variable(): Int {
            var value = 0
            repeat(4) {
                val part = byte()
                value = (value shl 7) or (part and 0x7f)
                if (part < 0x80) return value
            }
            error("The MIDI track has an invalid delta time or event length.")
        }

        fun skip(length: Int) {
            require(length <= remaining) { "The MIDI track ended unexpectedly." }
            position += length
        }

        fun name(length: Int): String {
            val start = position
            skip(length)
            val size = minOf(length, 256)
            val name = runCatching {
                Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(data, start, size)).toString()
            }.getOrElse { String(data, start, size, Charsets.ISO_8859_1) }
            return name.replace(Regex("[\\p{Cntrl}\\s]+"), " ").trim()
        }
    }

    private val GUITAR_RANGE = 40..88
    private val OCTAVE_SHIFTS = listOf(0) + (1..7).flatMap { listOf(-12 * it, 12 * it) }
    private const val PERCUSSION = 9
    private const val MAX_FILE_BYTES = 16 * 1024 * 1024
    private const val MAX_NOTES = 100_000
    private const val MAX_TRACKS = 1024
    private const val HEADER = 0x4d546864
    private const val TRACK = 0x4d54726b
}

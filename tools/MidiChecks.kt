package org.guitarcompanion

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File

fun main(args: Array<String>) {
    for (path in args) {
        val file = File(path)
        val started = System.nanoTime()
        val song = file.inputStream().use(MidiImport::read)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        println("${file.name}: track read and suggestion in ${elapsedMs} ms on the desktop JVM")
        for (track in song.tracks) {
            val range = track.range?.let { "${it.first}–${it.last}" } ?: "no pitch range"
            println("${track.label}. ${track.notes.size} notes. MIDI pitches $range.")
        }
        val chosen = song.suggestedTrack ?: continue
        val piece = song.prepare(song.tracks[chosen], file.nameWithoutExtension)
        val fingering = piece.fingering()
        println("${piece.section}. ${piece.notes.size} guitar notes.")
        fingering.notes.take(10).forEachIndexed { index, note ->
            println("Note ${index + 1} of ${piece.notes.size}. ${noteName(note.pitch)} ${note.pitch / 12 - 1}. " +
                "${fingering.positions[index].instructions()}.")
        }
    }
    if (args.isNotEmpty()) return

    val conductor = track("Tempo", event(0, 0xff, 0x51, 3, 7, 0xa1, 0x20),
        event(480, 0xff, 0x51, 3, 0x0f, 0x42, 0x40))
    val bass = track("Bass", event(0, 0x90, 43, 60), event(480, 43, 0))
    val melody = track("Lead", event(120, 0x91, 72, 90), event(360, 72, 0), event(0, 74, 80),
        event(240, 0x81, 74, 50), event(240, 0x91, 76, 60), event(120, 0x81, 76, 0))
    val chords = track("Upper chords", event(0, 0x92, 82, 80), event(0, 84, 80), event(0, 88, 80),
        event(480, 82, 0), event(0, 84, 0), event(0, 88, 0))
    val drums = track("Drums", event(0, 0x99, 95, 50), event(480, 95, 0))
    val song = MidiImport.read(midi(1, 480, conductor, bass, melody, chords, drums).inputStream())
    check(song.tracks.map { it.name } == listOf("Tempo", "Bass", "Lead", "Upper chords", "Drums"))
    check(song.tracks.map { it.notes.size } == listOf(0, 1, 3, 3, 1))
    check(song.suggestedTrack == 2 && song.tracks[2].range == 72..76)
    val selected = song.prepare(song.tracks[2], "Fixture")
    check(selected.notes == listOf(Note(72, 125, 375), Note(74, 500, 500), Note(76, 1500, 250)))
    val override = song.prepare(song.tracks[3], "Override")
    check(override.notes.map { it.pitch } == listOf(82, 84, 88))
    check(override.fingering().positions.last() == Position(1, 24))
    val mix = song.prepareAll("Fixture")
    check(mix.notes.size == 8 && mix.lengthMs == 1750)
    check(mix.notes.filter { it.pitch in 72..76 } == selected.notes)

    val combined = track("Piano", event(0, 0x90, 52, 50), event(0, 60, 70), event(120, 72, 70),
        event(0, 0x99, 90, 70), event(120, 90, 0), event(0, 0x90, 72, 0),
        event(120, 60, 0), event(120, 52, 0), event(0, 60, 80), event(120, 60, 0),
        event(0, 60, 80), event(120, 60, 0))
    val single = MidiImport.read(midi(0, 480, combined).inputStream())
    check(single.tracks.single().notes.size == 6 && single.usesSkyline(single.tracks[0]))
    val line = single.prepare(single.tracks[0], "Skyline")
    check(line.notes == listOf(Note(60, 0, 125), Note(72, 125, 125), Note(60, 250, 125),
        Note(52, 375, 125), Note(60, 500, 125), Note(60, 625, 125)))
    val allChannels = single.prepareAll("All channels").notes
    check(allChannels.size == 6)
    check(allChannels.take(2).map { it.copy(pitch = it.pitch % 12) } ==
        listOf(Note(4, 0, 500), Note(0, 0, 375)))

    val wide = track("Wide range", event(0, 0x90, 5, 90), event(120, 5, 0), event(0, 124, 90), event(120, 124, 0))
    val folded = MidiImport.read(midi(0, 480, wide).inputStream()).let { it.prepare(it.tracks[0], "Wide") }
    check(folded.notes.size == 2 && folded.notes.all { it.pitch in 40..88 })
    check(folded.notes.map { it.pitch % 12 } == listOf(5, 4))
    check(folded.fingering().notes == folded.notes)

    val independent = MidiImport.read(midi(2, 480, conductor, bass).inputStream())
    check(independent.prepare(independent.tracks[1], "Independent").notes == listOf(Note(43, 0, 500)))
    val smpte = MidiImport.read(midi(0, 0xe728, bass).inputStream())
    check(smpte.prepare(smpte.tracks[0], "SMPTE").notes == listOf(Note(43, 0, 480)))
    check(runCatching { MidiImport.read(midi(0, 480, bass).dropLast(2).toByteArray().inputStream()) }.isFailure)
    check(runCatching { MidiImport.read(ByteArray(20).inputStream()) }.isFailure)

    val guitar = GuitarAudio.SampleBank(mapOf(64 to ShortArray(10000) { if (it % 2 == 0) 6000 else -5000 }))
    val sampleNotes = Piece("Render", "Fixture", "Overlap", 1100,
        listOf(Note(64, 120, 300), Note(67, 175, 410), Note(64, 290, 75)))
    val streaming = ByteArrayOutputStream().apply { GuitarAudio.render(this, sampleNotes, Part.LEAD, guitar) }.toByteArray()
    val whole = ByteArrayOutputStream().apply { GuitarAudio.render(this, sampleNotes, Part.BOTH, guitar) }.toByteArray()
    check(streaming.contentEquals(whole))
    check(streaming.drop(44).any { it != 0.toByte() })
    val mixedWave = ByteArrayOutputStream().apply { GuitarAudio.renderMidiMix(this, mix, guitar) }.toByteArray()
    check(mixedWave.size == 44 + mix.lengthMs * 48)
    check(mixedWave.copyOfRange(44, 44 + 125 * 48).any { it != 0.toByte() })
    check(mixedWave.copyOfRange(44 + 1500 * 48, mixedWave.size).any { it != 0.toByte() })
    val delayed = Piece("Late track", "MIDI import", "Fixture", 60_700,
        listOf(Note(64, 60_000, 100), Note(67, 60_450, 250)), maxFret = 24)
    val forPlayback = MidiImport.forPlayback(delayed)
    check(forPlayback.notes == listOf(Note(64, 0, 100), Note(67, 450, 250)))
    check(forPlayback.lengthMs == 700 && delayed.notes.first().startMs == 60_000)
    val trimmed = ByteArrayOutputStream().apply {
        GuitarAudio.render(this, forPlayback, Part.LEAD, guitar)
    }.toByteArray()
    check(trimmed.size == 44 + 700 * 48)
    check(trimmed.copyOfRange(44, 44 + 48 * 10).any { it != 0.toByte() })
    check(trimmed.copyOfRange(44 + 100 * 48, 44 + 450 * 48).all { it == 0.toByte() })
    println("MIDI playback starts at the first note and preserves the rests between notes.")
    println("MIDI checks passed for track suggestion, override, running status, tempo changes, skyline, " +
        "octave fitting, independent and SMPTE timing, invalid files, and block-rendered guitar audio.")
}

private fun midi(format: Int, division: Int, vararg tracks: ByteArray): ByteArray = ByteArrayOutputStream().apply {
    val output = DataOutputStream(this)
    output.writeInt(0x4d546864)
    output.writeInt(6)
    output.writeShort(format)
    output.writeShort(tracks.size)
    output.writeShort(division)
    for (track in tracks) {
        output.writeInt(0x4d54726b)
        output.writeInt(track.size)
        output.write(track)
    }
}.toByteArray()

private fun track(name: String, vararg events: ByteArray): ByteArray = ByteArrayOutputStream().apply {
    val text = name.encodeToByteArray()
    write(event(0, 0xff, 3, text.size))
    write(text)
    for (message in events) write(message)
    write(event(0, 0xff, 0x2f, 0))
}.toByteArray()

private fun event(delta: Int, vararg message: Int): ByteArray {
    val bytes = if (delta < 128) byteArrayOf(delta.toByte()) else {
        byteArrayOf(((delta shr 7) or 0x80).toByte(), (delta and 0x7f).toByte())
    }
    return bytes + message.map { it.toByte() }.toByteArray()
}

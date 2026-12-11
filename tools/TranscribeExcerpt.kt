package org.guitarcompanion

import java.io.File

fun main(args: Array<String>) {
    require(args.size == 4) { "Pass the Basic Pitch model, mixed or solo, the input WAV, and an output folder." }
    val (model, mode, wav, destination) = args
    require(mode == "mixed" || mode == "solo")
    val output = File(destination)
    val samples = File(wav).inputStream().use(WaveAudio::readExcerpt)
    val result = GuitarTranscription(File(model).readBytes()).analyze(
        samples, fullSong = mode == "mixed", keepSourceTiming = true,
    )
    File(output, "notes.csv").printWriter().use { writer ->
        writer.println("pitch,onset_ms,duration_ms")
        if (result is MelodyAnalysis.Result.Lead) {
            result.notes.forEach { writer.println("${it.pitch},${it.startMs},${it.lengthMs}") }
        }
    }
    if (result is MelodyAnalysis.Result.Lead && finger(result.notes).notes.size >= 2) {
        val origin = result.notes.first().startMs
        val piece = Piece("Lead estimate", "Audio transcription", "Selected excerpt", result.durationMs - origin,
            result.notes.map { it.copy(startMs = it.startMs - origin) })
        GuitarAudio.render(File(output, "lead.wav"), piece, Part.LEAD)
        println("${result.notes.size} estimated notes")
    } else {
        println("No playable lead estimate")
    }
}

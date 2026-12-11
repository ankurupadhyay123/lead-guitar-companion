package org.guitarcompanion

import java.io.File

fun main(args: Array<String>) {
    require(args.size == 4)
    val (model, mode, wav, destination) = args
    val samples = File(wav).inputStream().use(WaveAudio::readExcerpt)
    val result = PredominantMelody(GuitarTranscription(File(model).readBytes())).analyze(samples, mode == "mixed")
    val output = File(destination)
    File(output, "notes.csv").printWriter().use { writer ->
        writer.println("pitch,onset_ms,duration_ms")
        result.notes.forEach { writer.println("${it.pitch},${it.startMs},${it.lengthMs}") }
    }
    if (result.frequencyHz.isNotEmpty()) {
        File(output, "pitch.csv").printWriter().use { writer ->
            writer.println("time_s,frequency_hz")
            result.frequencyHz.forEachIndexed { frame, frequency ->
                writer.println("${frame * result.frameMs / 1000},$frequency")
            }
        }
    }
}

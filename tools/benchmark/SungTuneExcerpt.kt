package org.guitarcompanion

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Runs the same separator and note extraction classes used by Android. */
fun main(args: Array<String>) {
    require(args.size == 5) { "Pass the UMX model, SwiftF0 model, WAV, guitar bank and output folder." }
    val (umx, swift, wave, guitarBank, output) = args
    val destination = File(output).apply { mkdirs() }
    val samples = File(wave).inputStream().use(WaveAudio::readExcerpt)
    val separator = VocalSeparator(File(umx).readBytes())
    val tracker = SwiftVocalTracker(File(swift).readBytes())
    val engine = SungTune(separator, tracker)
    val start = System.nanoTime()
    val vocal = engine.separate(samples)
    val separated = System.nanoTime()
    val result = engine.transcribe(vocal)
    val completed = System.nanoTime()
    File(destination, "timing.csv").writeText("separation_ms,total_ms\n" +
        "${(separated - start) / 1_000_000},${(completed - start) / 1_000_000}\n")
    File(destination, "vocals.wav").outputStream().use { WaveAudio.write(it, vocal, vocal.size, 16000) }
    File(destination, "notes.csv").printWriter().use { writer ->
        writer.println("pitch,onset_ms,duration_ms")
        if (result is MelodyAnalysis.Result.Lead) {
            result.notes.forEach { writer.println("${it.pitch},${it.startMs},${it.lengthMs}") }
        }
    }
    if (result is MelodyAnalysis.Result.Lead && finger(result.notes).notes.size >= 2) {
        val origin = result.notes.first().startMs
        val piece = Piece("Sung tune", "Microphone recording", "Selected excerpt", result.durationMs - origin,
            result.notes.map { it.copy(startMs = it.startMs - origin) })
        val bank = GuitarAudio.SampleBank(File(guitarBank).listFiles().orEmpty().associate { sample ->
            val pcm = ByteBuffer.wrap(sample.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            sample.nameWithoutExtension.toInt() to ShortArray(pcm.remaining()).also { pcm.get(it) }
        })
        File(destination, "lead.wav").outputStream().use { GuitarAudio.render(it, piece, Part.LEAD, bank) }
    }
}

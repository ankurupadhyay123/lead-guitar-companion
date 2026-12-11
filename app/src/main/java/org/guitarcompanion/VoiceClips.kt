package org.guitarcompanion

import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal class VoiceClips(private val folder: File) {
    val phrases = listOf("String", "fret", "open") +
        listOf("one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten",
            "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen", "seventeen", "eighteen",
            "nineteen", "twenty", "twenty one", "twenty two", "twenty three", "twenty four") +
        Technique.entries.map { it.label }

    fun file(phrase: String) = File(folder, "${phrases.indexOf(phrase)}.wav")
    fun position(position: Position): List<String> = listOf("String", phrases[position.string + 2]) +
        if (position.fret == 0) listOf("open") else listOf("fret", phrases[position.fret + 2])

    data class Take(val samples: ShortArray, val warning: String)

    fun capture(stopped: () -> Boolean): Take {
        val pcm = captureMicrophone(5 * RATE, stopped)
        val count = pcm.size
        check(count >= 800) { "Speak after tapping Record, then try again." }
        val levels = (0 until count step 160).map { start -> rms(pcm, start, minOf(start + 160, count)) }
        val peak = levels.max()
        check(peak >= 160) { "That was too quiet. Move closer to the microphone and record again." }
        val floor = levels.sorted()[levels.size / 10]
        val threshold = maxOf(100.0, peak * .12, minOf(floor * 2.5, peak * .50))
        val first = (levels.indexOfFirst { it >= threshold } * 160 - 640).coerceAtLeast(0)
        val end = ((levels.indexOfLast { it >= threshold } + 1) * 160 + 640).coerceAtMost(count)
        val clip = pcm.copyOfRange(first, end)
        val gain = minOf(4500 / rms(clip, 0, clip.size), 30000.0 / clip.maxOf { abs(it.toInt()) })
        for (index in clip.indices) clip[index] = (clip[index] * gain).roundToInt().toShort()
        return Take(clip, when {
            floor > peak * .20 -> "There may be background noise. Listen before keeping this clip."
            peak < 550 -> "The recording was quiet. Listen before keeping this clip."
            else -> ""
        })
    }

    fun write(file: File, take: Take) {
        file.parentFile?.mkdirs()
        val atomic = android.util.AtomicFile(file)
        val output = atomic.startWrite()
        try {
            WaveAudio.write(output, take.samples, take.samples.size, RATE)
            atomic.finishWrite(output)
        } catch (error: Exception) {
            atomic.failWrite(output)
            throw error
        }
    }

    private fun rms(samples: ShortArray, start: Int, end: Int): Double {
        var power = 0.0
        for (i in start until end) power += samples[i].toDouble() * samples[i]
        return sqrt(power / (end - start))
    }

    private companion object { const val RATE = 16000 }
}

package org.guitarcompanion

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.pow
import kotlin.random.Random

/**
 * Desktop checks for Find the base note.
 * Arguments: app assets folder, then optional folders or WAV files. A file named like "04_Rock2-142-D_mixed.wav"
 * with a "<name>.key" neighbour such as "D minor" is scored; others are only reported. "--compare" tries other settings.
 * Exits with an error when the tonic gate fails.
 */
private class Case(val group: String, val name: String, val key: KeyFinder.Key?, val features: GuitarTranscription.Features,
                   val changed: Boolean = false)

private const val RATE = GuitarAudio.SAMPLE_RATE
private const val FRESH_SEED = 8000

fun main(args: Array<String>) {
    val assets = File(args[0])
    val bank = GuitarAudio.SampleBank(File(assets, "guitar").listFiles()!!.associate { file ->
        val bytes = file.readBytes()
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        file.name.removeSuffix(".pcm").toInt() to ShortArray(buffer.remaining()).also { buffer.get(it) }
    })
    val model = GuitarTranscription(File(assets, "basic-pitch/nmp.onnx").readBytes())
    val cases = mutableListOf<Case>()
    val cache = args.firstOrNull { it.startsWith("--cache=") }?.let { File(it.substringAfter("=")) }
    fun features(samples: ShortArray) = cachedFeatures(cache, model, samples)
    val started = System.nanoTime()
    // Settings were chosen on seed 0. The default is a separate set of songs.
    val seed = args.firstOrNull { it.startsWith("--seed=") }?.substringAfter("=")?.toInt() ?: 1000
    // The same four chords in a loop can belong to a major key or its relative minor, so each key has its own loops.
    val variants = if ("--compare" in args) 5 else 2
    val majors = listOf(listOf(0, 5, 7, 9), listOf(0, 7, 9, 5), listOf(0, 9, 5, 7), listOf(0, 5, 0, 7))
    val minors = listOf(listOf(0, 5, 7, 8), listOf(0, 8, 3, 10), listOf(0, 10, 8, 10), listOf(0, 8, 5, 0))
    for (tonic in 0 until 12) for (major in listOf(true, false)) {
        val key = KeyFinder.Key(tonic, major)
        val random = Random(seed + tonic * 2 + if (major) 1 else 0)
        for (variant in 0 until variants) {
            val progression = (if (major) majors else minors)[if (variant % 2 == 0) 0 else random.nextInt(1, 4)]
            val dry = song(bank, key, progression, random, band = true)
            val kind = if (variant % 2 == 0) "usual chords" else "other chords"
            cases += Case(kind, "${key.name} $progression", key, features(toApp(dry)))
            cases += Case("$kind, small speaker and noise", "${key.name} $progression", key,
                features(toApp(room(dry, random), cents = random.nextInt(-25, 26))))
        }
        cases += Case("one melody line", key.name, key, features(toApp(song(bank, key, emptyList(), random, band = false))))
        val up = KeyFinder.Key((tonic + 2) % 12, major)
        val first = song(bank, key, majors[0].takeIf { major } ?: minors[0], random, band = true)
        val second = song(bank, up, majors[0].takeIf { major } ?: minors[0], random, band = true)
        val joined = first.copyOf(RATE * 15) + second.copyOf(RATE * 15)
        cases += Case("key change", "${key.name} then ${up.name}", null, features(toApp(joined)), changed = true)
    }
    for (tonic in 0 until 12) for (major in listOf(true, false)) {
        val key = KeyFinder.Key(tonic, major)
        val random = Random(seed + FRESH_SEED + tonic * 2 + if (major) 1 else 0)
        val kinds = listOf("new songs, usual chords" to if (major) FRESH_USUAL_MAJOR else FRESH_USUAL_MINOR,
            "new songs, other chords" to if (major) FRESH_OTHER_MAJOR else FRESH_OTHER_MINOR)
        for ((kind, progressions) in kinds) {
            val dry = freshSong(bank, key, progressions.random(random), random)
            cases += Case(kind, key.name, key, features(toApp(dry)))
            cases += Case("$kind, small speaker and noise", key.name, key,
                features(toApp(room(dry, random), cents = random.nextInt(-25, 26))))
        }
        cases += Case("new songs, one melody line", key.name, key, features(toApp(freshSong(bank, key, emptyList(), random))))
    }
    for (song in EarSongCatalog.songs) {
        val tonic = melodyKeys[song.piece.title] ?: continue
        val out = FloatArray(RATE * (song.piece.lengthMs + 500) / 1000)
        for (note in song.piece.notes) bank.mix(out, note, .6f)
        cases += Case("real melodies", song.piece.title, key(tonic), features(toApp(out)))
    }
    for (path in args.drop(1).filterNot { it.startsWith("--") }) {
        val file = File(path)
        val files = if (file.isDirectory) file.listFiles()!!.filter { it.extension == "wav" }.sorted() else listOf(file)
        for (wave in files) {
            val label = File(wave.parentFile, "${wave.nameWithoutExtension}.key").takeIf { it.exists() }?.readText()?.trim()
            cases += Case(if (label == null) "unlabelled" else if ("solo" in wave.name) "recorded guitar solos" else "recorded guitar with chords", wave.name, label?.let(::key), features(readWave(wave)))
        }
    }
    println("Prepared ${cases.size} clips in ${(System.nanoTime() - started) / 1_000_000_000} s")
    if ("--compare" in args) compare(cases)
    if ("--compare" in args) for (lead in listOf(.05, .1, .15, .2)) {
        val flagged = cases.filter { KeyFinder.find(it.features, KeyFinder.Tuning(sectionLead = lead))?.change != null }
        println("Section lead $lead: flagged ${flagged.count { it.changed }} real changes, " +
            "${flagged.count { !it.changed }} false")
    }
    val keyed = cases.mapNotNull { case -> case.key?.let { key -> KeyFinder.find(case.features)?.let { it to key } } }
    for (lead in listOf(.05, .08, .1, .12, .15, .2)) {
        val sure = keyed.filter { it.first.confidence >= lead }
        println("Lead $lead: certain ${sure.size} of ${keyed.size}, right ${sure.count { it.first.key.tonic == it.second.tonic }}")
    }
    report(cases, KeyFinder.Tuning(), verbose = true)
    check(KeyFinder.find(model.features(ShortArray(16000 * 10) { Random(it).nextInt(-60, 60).toShort() })) == null) { "Noise read as a song" }
    // Songs made in two ways, both with chords that settle the key. The same four chords in "other chords" can fit two
    // keys, so those are reported above but not counted.
    for (kind in listOf("usual chords", "new songs, usual chords")) {
        val scored = cases.filter { it.group.startsWith(kind) }
        val right = scored.count { KeyFinder.find(it.features)?.key?.tonic == it.key!!.tonic }
        val offered = scored.count { case -> KeyFinder.find(case.features)?.let { case.key!!.tonic in listOf(it.key.tonic, it.other.tonic) } == true }
        println("$kind: first choice right in $right of ${scored.size} songs, home note among the two choices in $offered")
        check(right >= scored.size * 0.9) { "First choice right in only $right of ${scored.size}" }
        check(offered >= scored.size * 0.95) { "Home note offered in only $offered of ${scored.size}" }
    }
    println("Key checks passed")
}

internal val melodyKeys = mapOf("Amazing Grace" to "C major", "Auld Lang Syne" to "C major", "Beethoven's Fifth Symphony" to "C minor",
    "Brahms' Lullaby" to "C major", "Deck the Halls" to "C major", "Frère Jacques" to "C major", "Für Elise" to "A minor",
    "Greensleeves" to "A minor", "Happy Birthday to You" to "C major", "Hot Cross Buns" to "C major", "Jingle Bells" to "C major",
    "London Bridge Is Falling Down" to "C major", "Mary Had a Little Lamb" to "C major", "Minuet in G" to "G major",
    "Oh! Susanna" to "C major", "Old MacDonald Had a Farm" to "G major", "Row, Row, Row Your Boat" to "C major",
    "Silent Night" to "C major", "We Wish You a Merry Christmas" to "C major", "When the Saints Go Marching In" to "C major",
    "Yankee Doodle" to "C major")

/** Note detection is the slow part, so repeated runs can keep its results. */
private fun cachedFeatures(folder: File?, model: GuitarTranscription, samples: ShortArray): GuitarTranscription.Features {
    if (folder == null) return model.features(samples)
    val bytes = ByteBuffer.allocate(samples.size * 2).also { it.asShortBuffer().put(samples) }.array()
    val name = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    val file = File(folder.apply { mkdirs() }, name)
    if (file.exists()) {
        val buffer = ByteBuffer.wrap(file.readBytes())
        val ms = buffer.getDouble()
        val notes = FloatArray(buffer.remaining() / 4).also { buffer.asFloatBuffer().get(it) }
        return GuitarTranscription.Features(notes, FloatArray(0), notes.size / 88, null, ms)
    }
    val found = model.features(samples)
    val out = ByteBuffer.allocate(8 + found.notes.size * 4).putDouble(found.frameMs)
    out.asFloatBuffer().put(found.notes)
    file.writeBytes(out.array())
    return found
}

private fun key(text: String): KeyFinder.Key {
    val (note, mode) = text.split(Regex("[ :]"))
    return KeyFinder.Key(ChordLibrary.parse(note).root, mode == "major")
}

private fun compare(cases: List<Case>) {
    val results = mutableListOf<Pair<Double, String>>()
    for ((name, major, minor) in listOf(Triple("Krumhansl", KeyFinder.KRUMHANSL_MAJOR, KeyFinder.KRUMHANSL_MINOR),
            Triple("Temperley", KeyFinder.TEMPERLEY_MAJOR, KeyFinder.TEMPERLEY_MINOR),
            Triple("Blend", KeyFinder.BLEND_MAJOR, KeyFinder.BLEND_MINOR),
            Triple("Pop", KeyFinder.POP_MAJOR, KeyFinder.POP_MINOR)))
        for (power in listOf(.5, .75, 1.0)) for (bass in listOf(.4, 1.0)) for (chordWeight in listOf(0.0, .25, .5, 1.0)) {
                val tuning = KeyFinder.Tuning(major, minor, bass, .25f, power, chordWeight)
                val groups = cases.filter { it.key != null }.groupBy { it.group }.mapValues { (_, members) ->
                    members.count { KeyFinder.find(it.features, tuning)?.key?.tonic == it.key!!.tonic } to members.size
                }
                // Average over groups so that the large generated group does not decide alone.
                results += groups.values.map { it.first.toDouble() / it.second }.average() to
                    "$name power $power chords $chordWeight bass $bass $groups"
            }
    results.sortedByDescending { it.first }.take(15).forEach { println("%.3f %s".format(it.first, it.second)) }
    for (name in listOf("Krumhansl", "Temperley", "Blend", "Pop")) println("Best $name: " +
        results.filter { it.second.startsWith(name) }.maxBy { it.first }.let { "%.3f %s".format(it.first, it.second) })
}

private fun report(cases: List<Case>, tuning: KeyFinder.Tuning, verbose: Boolean) {
    for ((group, members) in cases.groupBy { it.group }) {
        var tonic = 0; var exact = 0; var relative = 0; var sure = 0; var sureRight = 0; var offered = 0; var changes = 0; var total = 0
        for (case in members) {
            val found = KeyFinder.find(case.features, tuning)
            if (found?.change != null) changes++
            val key = case.key
            if (key != null) {
                total++
                if (found?.key?.tonic == key.tonic) tonic++
                if (found?.key == key) exact++
                if (found?.key == key.relative) relative++
                if (found?.key?.tonic == key.tonic || found?.certain == false && found.other.tonic == key.tonic) offered++
                if (found?.certain == true) { sure++; if (found.key.tonic == key.tonic) sureRight++ }
            }
            if (verbose && (key == null || found?.key != key || found.change != null)) {
                println("    $group / ${case.name}: ${found?.key?.name} (%.2f), next ${found?.other?.name}${found?.change?.let { ", change ${it.name}" }.orEmpty()}".format(found?.confidence ?: 0.0))
            }
        }
        if (verbose) println("$group: ${members.size} clips, tonic $tonic/$total, exact $exact, relative $relative, " +
            "spoken answer includes the tonic $offered, certain $sure of which right $sureRight, changes flagged $changes")
        else print("[$group $tonic/$total sure $sureRight/$sure chg $changes] ")
    }
    println()
}

internal fun toApp(samples: FloatArray, cents: Int = 0): ShortArray {
    val step = RATE.toDouble() / MelodyAnalysis.SAMPLE_RATE * 2.0.pow(cents / 1200.0)
    val peak = samples.maxOf { abs(it) }.coerceAtLeast(1e-6f)
    return ShortArray(((samples.size - 2) / step).toInt()) {
        val position = it * step
        val left = position.toInt()
        ((samples[left] + (samples[left + 1] - samples[left]) * (position - left)) / peak * 16000).toInt().toShort()
    }
}

internal fun readWave(file: File): ShortArray {
    val buffer = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
    val channels = buffer.getShort(22).toInt()
    val rate = buffer.getInt(24)
    check(buffer.getShort(34).toInt() == 16) { "${file.name} is not 16 bit" }
    var at = 12
    while (String(buffer.array(), at, 4) != "data") at += 8 + buffer.getInt(at + 4)
    val count = minOf(buffer.getInt(at + 4), buffer.capacity() - at - 8) / 2 / channels
    val mono = FloatArray(count) { i -> (0 until channels).sumOf { buffer.getShort(at + 8 + (i * channels + it) * 2).toInt() }.toFloat() / channels / 32768 }
    val step = rate.toDouble() / MelodyAnalysis.SAMPLE_RATE
    val length = minOf(((count - 2) / step).toInt(), MelodyAnalysis.SAMPLE_RATE * 30)
    // Average each step so the downsample does not fold high notes onto low ones.
    return ShortArray(length) { i ->
        val from = (i * step).toInt(); val to = maxOf(from + 1, ((i + 1) * step).toInt())
        ((from until to).sumOf { mono[it].toDouble() } / (to - from) * 32767).toInt().coerceIn(-32768, 32767).toShort()
    }
}

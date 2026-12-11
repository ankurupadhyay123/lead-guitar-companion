package org.guitarcompanion

import java.util.Locale

object ChordLibrary {
    data class Family(val suffix: String, val title: String, val intervals: List<Int>,
                      val required: List<Int> = intervals, val aliases: List<String> = emptyList())
    data class Symbol(val root: Int, val family: Family, val bass: Int? = null, val provisional: Boolean = false) {
        val name get() = "${noteName(root)} ${family.title}" + (bass?.let { " over ${noteName(it)}" } ?: "")
        val text get() = ROOTS[root] + (if (provisional) "5maj7" else family.suffix) + (bass?.let { "/${ROOTS[it]}" } ?: "")
        val allowed get() = family.intervals.map { (it + root) % 12 }.toSet() + (bass?.let(::setOf) ?: emptySet())
        val required get() = family.required.map { (it + root) % 12 }.toSet() + (bass ?: root)
    }
    val ROOTS = listOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")
    val families = listOf(
        Family("", "major", listOf(0,4,7), aliases = listOf("maj")),
        Family("m", "minor", listOf(0,3,7), aliases = listOf("min", "-")),
        Family("dim", "diminished", listOf(0,3,6), aliases = listOf("°", "o")),
        Family("dim7", "diminished seventh", listOf(0,3,6,9), aliases = listOf("°7", "o7")),
        Family("m7b5", "half diminished seventh", listOf(0,3,6,10), aliases = listOf("ø", "ø7", "halfdiminished", "minor seventh flat five")),
        Family("aug", "augmented", listOf(0,4,8), aliases = listOf("+")),
        Family("5", "power chord", listOf(0,7), aliases = listOf("power")),
        Family("sus2", "suspended second", listOf(0,2,7)),
        Family("sus4", "suspended fourth", listOf(0,5,7), aliases = listOf("sus")),
        Family("6", "sixth", listOf(0,4,7,9)),
        Family("m6", "minor sixth", listOf(0,3,7,9)),
        Family("6/9", "six nine", listOf(0,4,7,9,2), listOf(0,4,9,2), listOf("69")),
        Family("m6/9", "minor six nine", listOf(0,3,7,9,2), listOf(0,3,9,2), listOf("m69")),
        Family("7", "dominant seventh", listOf(0,4,7,10), aliases = listOf("dom7")),
        Family("maj7", "major seventh", listOf(0,4,7,11), listOf(0,4,11), aliases = listOf("M7", "Δ7")),
        Family("m7", "minor seventh", listOf(0,3,7,10), aliases = listOf("min7")),
        Family("mMaj7", "minor major seventh", listOf(0,3,7,11), aliases = listOf("mmaj7", "mM7", "minmaj7")),
        Family("aug7", "augmented seventh", listOf(0,4,8,10), aliases = listOf("7#5", "+7")),
        Family("maj7#5", "major seventh sharp five", listOf(0,4,8,11)),
        Family("9", "dominant ninth", listOf(0,4,7,10,2), listOf(0,4,10,2)),
        Family("maj9", "major ninth", listOf(0,4,7,11,2), listOf(0,4,11,2), listOf("M9")),
        Family("m9", "minor ninth", listOf(0,3,7,10,2), listOf(0,3,10,2), listOf("min9")),
        Family("11", "dominant eleventh", listOf(0,4,7,10,2,5), listOf(0,10,2,5)),
        Family("maj11", "major eleventh", listOf(0,4,7,11,2,5), listOf(0,4,11,5)),
        Family("m11", "minor eleventh", listOf(0,3,7,10,2,5), listOf(0,3,10,5)),
        Family("13", "dominant thirteenth", listOf(0,4,7,10,2,5,9), listOf(0,4,10,9)),
        Family("maj13", "major thirteenth", listOf(0,4,7,11,2,5,9), listOf(0,4,11,9)),
        Family("m13", "minor thirteenth", listOf(0,3,7,10,2,5,9), listOf(0,3,10,9)),
        Family("add9", "add nine", listOf(0,4,7,2), aliases = listOf("add2")),
        Family("madd9", "minor add nine", listOf(0,3,7,2)),
        Family("add11", "add eleven", listOf(0,4,7,5), listOf(0,4,5), aliases = listOf("add4")),
        Family("add#11", "add sharp eleven", listOf(0,4,7,6), aliases = listOf("add#4")),
        Family("7sus2", "seventh suspended second", listOf(0,2,7,10)),
        Family("7sus4", "seventh suspended fourth", listOf(0,5,7,10)),
        Family("maj7sus2", "major seventh suspended second", listOf(0,2,7,11)),
        Family("maj7sus4", "major seventh suspended fourth", listOf(0,5,7,11)),
        Family("7b5", "dominant seventh flat five", listOf(0,4,6,10)),
        Family("7b9", "dominant seventh flat nine", listOf(0,4,7,10,1), listOf(0,4,10,1)),
        Family("7#9", "dominant seventh sharp nine", listOf(0,4,7,10,3), listOf(0,4,10,3)),
        Family("maj7(no3)", "major seventh omit third", listOf(0,7,11), aliases = listOf("maj7no3", "5maj7")),
    )
    val symbols by lazy { ROOTS.indices.flatMap { root -> families.map { Symbol(root, it) } } }
    private val tuning = listOf(40,45,50,55,59,64)
    private val cache = mutableMapOf<Symbol, List<Chord>>()
    private val rootPattern = Regex("^([A-Ga-g])([#b]?)")

    private fun clean(text: String) = text.trim().replace("♯", "#").replace("♭", "b")
        .replace("sharp", "#", true).replace("flat", "b", true)
        .replace("(", "").replace(")", "").replace(Regex("\\s+"), "")

    private fun root(value: String): Int {
        val match = rootPattern.matchEntire(value) ?: throw IllegalArgumentException("Choose a note such as C, F sharp, or B flat.")
        val base = mapOf("C" to 0, "D" to 2, "E" to 4, "F" to 5, "G" to 7, "A" to 9, "B" to 11)
        return Math.floorMod(base.getValue(match.groupValues[1].uppercase(Locale.ROOT)) +
            when (match.groupValues[2]) { "#" -> 1; "b" -> -1; else -> 0 }, 12)
    }

    fun parse(input: String): Symbol {
        val value = clean(input.replace(Regex("\\b(over|slash)\\b", RegexOption.IGNORE_CASE), "/"))
        val match = rootPattern.find(value) ?: throw IllegalArgumentException("Unknown chord $input.")
        val root = root(match.value)
        var ending = value.substring(match.value.length)
        val slash = Regex("/([A-Ga-g][#b]?)$").find(ending)
        val bass = slash?.let { root(it.groupValues[1]) }
        if (slash != null) ending = ending.substring(0, slash.range.first)
        val exact = families.firstOrNull { ending in (listOf(clean(it.suffix)) + it.aliases.map(::clean)) }
        val key = ending.lowercase(Locale.ROOT)
        val family = exact ?: families.firstOrNull {
            key == clean(it.title).lowercase(Locale.ROOT) ||
                key == clean(it.suffix).lowercase(Locale.ROOT) ||
                it.aliases.any { alias -> key == clean(alias).lowercase(Locale.ROOT) }
        } ?: throw IllegalArgumentException("Unknown chord $input. Try Cdim7, Em9, or C/E.")
        return Symbol(root, family, bass, ending == "5maj7")
    }

    private fun searchPhrase(query: String): String {
        val filler = Regex("\\b(search|find|show|please|play|practise|practice|for|me|the|all|and|want|learn|some|can|you|give|would|like|i|related|to|chords?|arpeggios?)\\b",
            RegexOption.IGNORE_CASE)
        return query.replace(Regex("\\ba\\s+(?=[A-Ga-g](?:\\s|[#♯b♭]))", RegexOption.IGNORE_CASE), " ")
            .replace(filler, " ").replace(Regex("[,?.!]"), " ")
            .replace(Regex("\\s+"), " ").trim()
    }

    private fun related(symbol: Symbol): List<Symbol> {
        val family = symbol.family
        val base = family.suffix
        val matches = symbols.filter { candidate ->
            if (candidate.root != symbol.root) false else when (base) {
                "" -> 4 in candidate.family.intervals && 3 !in candidate.family.intervals && 8 !in candidate.family.intervals
                "m" -> candidate.family.intervals.containsAll(listOf(3, 7))
                "dim" -> candidate.family.intervals.containsAll(listOf(3, 6))
                "aug" -> candidate.family.intervals.containsAll(listOf(4, 8))
                "sus2" -> 2 in candidate.family.intervals && 3 !in candidate.family.intervals && 4 !in candidate.family.intervals
                "sus4" -> 5 in candidate.family.intervals && 3 !in candidate.family.intervals && 4 !in candidate.family.intervals
                else -> candidate.family == family
            }
        }
        return listOf(symbol) + matches.filter { it != symbol }
    }

    private fun nearWord(query: String, word: String): Boolean {
        if (word.startsWith(query)) return true
        if (query.length < 4 || kotlin.math.abs(query.length - word.length) > 1) return false
        var previous = IntArray(word.length + 1) { it }
        for ((row, letter) in query.withIndex()) {
            val current = IntArray(word.length + 1)
            current[0] = row + 1
            for (column in word.indices) current[column + 1] = minOf(
                current[column] + 1, previous[column + 1] + 1,
                previous[column] + if (letter == word[column]) 0 else 1)
            previous = current
        }
        return previous.last() <= 1
    }

    fun search(query: String): List<Symbol> {
        if (query.isBlank()) return symbols
        val phrase = searchPhrase(query)
            .replace(Regex("\\bgee\\b", RegexOption.IGNORE_CASE), "G")
            .replace(Regex("\\bsee\\b", RegexOption.IGNORE_CASE), "C")
            .replace(Regex("\\bbee\\b", RegexOption.IGNORE_CASE), "B")
            .replace(Regex("\\bdee\\b", RegexOption.IGNORE_CASE), "D")
        if (phrase.isBlank()) return symbols
        runCatching { parse(phrase) }.getOrNull()?.let { return related(it) }
        val rootMatch = Regex("^([A-Ga-g])(?:\\s*(sharp|flat|[#♯b♭]))?(?=\\s|$)").find(phrase)
        val root = rootMatch?.let { runCatching { parse(it.value).root }.getOrNull() }
        val remaining = if (rootMatch == null) phrase else phrase.substring(rootMatch.range.last + 1)
        val terms = remaining.lowercase(Locale.ROOT).split(Regex("\\s+")).filter(String::isNotEmpty)
        return symbols.filter { symbol ->
            (root == null || symbol.root == root) && terms.all { term ->
                val names = "${symbol.family.title} ${symbol.family.suffix} ${symbol.family.aliases.joinToString(" ")}"
                    .lowercase(Locale.ROOT).split(Regex("\\s+"))
                names.any { nearWord(term, it) }
            }
        }.sortedBy { it.family.title.length }
    }

    fun shapes(symbol: Symbol): List<Chord> = synchronized(cache) {
        cache.getOrPut(symbol) { buildShapes(symbol) }
    }

    fun chord(input: String, capo: Int = 0): Chord {
        require(capo in 0..7) { "Choose a capo fret from 0 to 7." }
        return shapes(parse(input)).first().copy(capo = capo)
    }

    // A barre may cross a muted string or a higher fret, but may not silence a lower sounding fret.
    fun fingers(frets: List<Int>): List<Int>? {
        val held = frets.indices.filter { frets[it] > 0 }.sortedBy { frets[it] }
        if (held.size <= 4) {
            val assigned = MutableList(6) { 0 }
            held.forEachIndexed { index, string -> assigned[string] = index + 1 }
            return assigned
        }
        val groups = mutableListOf<List<Int>>()
        for (fret in frets.filter { it > 0 }.distinct().sorted()) {
            val indices = frets.indices.filter { frets[it] == fret }
            val canBarre = (indices.first()..indices.last()).all { frets[it] < 0 || frets[it] >= fret }
            if (canBarre) groups.add(indices) else indices.forEach { groups.add(listOf(it)) }
        }
        if (groups.size > 4) return null
        val result = MutableList(6) { 0 }
        groups.forEachIndexed { index, strings -> strings.forEach { result[it] = index + 1 } }
        return result
    }

    fun hasBarre(chord: Chord): Boolean =
        (chord.fingers ?: Catalog.chordFingers(chord)).orEmpty().filter { it > 0 }
            .groupingBy { it }.eachCount().any { it.value > 1 }

    fun shapeDescription(chord: Chord): String = when {
        hasBarre(chord) -> "Barre shape"
        0 in chord.frets && chord.frets.max() <= 5 -> "Open-string shape, no barre"
        chord.frets.max() <= 5 -> "Low-position shape, no barre"
        else -> "Higher-position shape, no barre"
    }

    private fun buildShapes(symbol: Symbol): List<Chord> {
        val candidates = linkedMapOf<List<Int>, List<Int>>()
        fun accept(frets: List<Int>, preferredFingers: List<Int>? = null) {
            val positions = frets.indices.filter { frets[it] >= 0 }
            if (positions.size < 2) return
            val pitches = positions.map { tuning[it] + frets[it] }
            if (pitches.first() != pitches.min() || pitches.first() % 12 != (symbol.bass ?: symbol.root)) return
            val pitchClasses = pitches.map { it % 12 }.toSet()
            if (!symbol.allowed.containsAll(pitchClasses) || !pitchClasses.containsAll(symbol.required)) return
            val fingered = frets.filter { it > 0 }
            if (fingered.isNotEmpty() && fingered.max() - fingered.min() > 3) return
            val fingers = preferredFingers ?: fingers(frets) ?: return
            candidates[frets] = fingers
        }
        if (symbol.bass == null) {
            Catalog.chords.firstOrNull { it.name == symbol.name }?.let { accept(it.frets, Catalog.chordFingers(it)) }
        }
        for (start in 1..12) {
            val options = tuning.map { open ->
                listOf(-1) + (listOf(0) + (start..start + 3)).filter { (open + it) % 12 in symbol.allowed }
            }
            val chosen = MutableList(6) { -1 }
            fun visit(index: Int, mask: Int) {
                if (index == 6) {
                    val requiredMask = symbol.required.fold(0) { acc, pitch -> acc or (1 shl pitch) }
                    if (mask and requiredMask == requiredMask) accept(chosen.toList())
                    return
                }
                for (fret in options[index]) {
                    chosen[index] = fret
                    visit(index + 1, if (fret < 0) mask else mask or (1 shl ((tuning[index] + fret) % 12)))
                }
            }
            visit(0, 0)
        }
        fun score(frets: List<Int>): Int {
            val held = frets.filter { it > 0 }
            val highest = held.maxOrNull() ?: 0
            val span = if (held.isEmpty()) 0 else highest - held.min()
            val fingers = candidates.getValue(frets)
            val barres = fingers.filter { it > 0 }.groupingBy { it }.eachCount().count { it.value > 1 }
            val first = frets.indexOfFirst { it >= 0 }
            val last = frets.indexOfLast { it >= 0 }
            val internalMutes = (first..last).count { frets[it] < 0 }
            return highest * 4 + span * 3 + barres * 5 + frets.count { it < 0 } * 2 +
                internalMutes * 14 + fingers.max()
        }
        val preferred = when (symbol.text) {
            "Gmaj7" -> listOf(3,2,0,0,0,2)
            "Em9" -> listOf(0,2,4,0,3,2)
            "Cadd9" -> listOf(-1,3,2,0,3,0)
            "Cadd#11" -> listOf(-1,3,2,0,-1,2)
            "Dadd11" -> listOf(-1,-1,0,0,3,2)
            "A7sus4" -> listOf(-1,0,2,0,3,0)
            "Cmaj7sus2" -> listOf(-1,3,0,0,0,-1)
            "Dmaj7sus4" -> listOf(-1,-1,0,2,2,3)
            "Gmaj7(no3)", "G5maj7" -> listOf(3,-1,0,0,3,2)
            else -> if (symbol.bass == null) Catalog.chords.firstOrNull {
                it.name == symbol.name && it.frets.max() <= 3
            }?.frets else null
        }
        preferred?.let { accept(it) }
        fun barre(frets: List<Int>) = candidates.getValue(frets).filter { it > 0 }
            .groupingBy { it }.eachCount().any { it.value > 1 }
        val ordered = candidates.keys.sortedWith(compareBy<List<Int>>(
            { if (barre(it)) 1 else 0 },
            { if (0 in it && it.max() <= 5) 0 else 1 },
            { if (it == preferred) 0 else 1 }, ::score, { it.joinToString(",") }))
        require(ordered.isNotEmpty()) { "No comfortable shape found for ${symbol.text}. Choose another bass or chord." }
        return ordered.take(3).map { frets ->
            val actual = frets.indices.filter { frets[it] >= 0 }.map { (tuning[it] + frets[it]) % 12 }.toSet()
            val omitted = symbol.family.intervals.map { (it + symbol.root) % 12 }.toSet() - actual
            Chord(symbol.name, frets, symbol, candidates.getValue(frets), omitted = omitted)
        }
    }
}

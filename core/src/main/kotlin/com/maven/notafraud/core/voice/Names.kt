package com.maven.notafraud.core.voice

/**
 * Matching a spoken name to a contact. Speech recognizers spell names their own way ("Devin" for Devon, "Sara" for
 * Sarah, "Jon" for John), so besides exact matches this compares how the names sound (Soundex) and how close the
 * spellings are (edit distance).
 */
object Names {

    /** American Soundex: "devon" and "devin" → D150. */
    fun soundex(word: String): String {
        val w = word.lowercase().filter { it in 'a'..'z' }
        if (w.isEmpty()) return ""
        fun code(c: Char) = when (c) {
            'b', 'f', 'p', 'v' -> '1'
            'c', 'g', 'j', 'k', 'q', 's', 'x', 'z' -> '2'
            'd', 't' -> '3'
            'l' -> '4'
            'm', 'n' -> '5'
            'r' -> '6'
            'h', 'w' -> '-'
            else -> '0'
        }
        val out = StringBuilder().append(w[0].uppercaseChar())
        var last = code(w[0])
        for (c in w.drop(1)) {
            val k = code(c)
            if (k == '-') continue
            if (k != '0' && k != last) out.append(k)
            last = k
            if (out.length == 4) break
        }
        while (out.length < 4) out.append('0')
        return out.toString()
    }

    fun distance(a: String, b: String): Int {
        val d = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = d[0]
            d[0] = i
            for (j in 1..b.length) {
                val tmp = d[j]
                d[j] = minOf(d[j] + 1, d[j - 1] + 1, prev + if (a[i - 1] == b[j - 1]) 0 else 1)
                prev = tmp
            }
        }
        return d[b.length]
    }

    /** One word vs one word: 100 same, 80 sounds the same and spelled close, 65 one letter off, else 0. */
    private fun word(n: String, s: String): Int = when {
        n == s -> 100
        n.length >= 3 && s.length >= 3 && soundex(n) == soundex(s) && distance(n, s) <= maxOf(2, n.length / 3) -> 80
        n.length >= 4 && s.length >= 4 && distance(n, s) <= 1 -> 65
        else -> 0
    }

    /** How well [said] matches the contact [name], 0–100. */
    fun score(name: String, said: String): Int {
        val n = VoiceCommand.norm(name).split(' ').filter { it.isNotBlank() }
        val s = VoiceCommand.norm(said).split(' ').filter { it.isNotBlank() }
        if (n.isEmpty() || s.isEmpty()) return 0
        if (n == s) return 100
        if (s.size == 1) {
            val first = word(n[0], s[0])
            if (first == 100) return 92
            if (first > 0) return first - 5
            // Last name or nickname said alone ("Smith").
            val other = n.drop(1).maxOfOrNull { word(it, s[0]) } ?: 0
            if (other > 0) return other - 25
            return if (s[0].length >= 3 && n.joinToString(" ").contains(s[0])) 30 else 0
        }
        // Several words: each said word must match the name's word in the same place.
        if (s.size > n.size) return 0
        val each = s.indices.map { word(n[it], s[it]) }
        return if (each.all { it > 0 }) each.average().toInt() - (if (s.size < n.size) 3 else 0) else 0
    }

    /** The best match for [said] scoring at least [min]. */
    fun best(names: List<String>, said: String, min: Int = 60): String? =
        names.map { it to score(it, said) }.filter { it.second >= min }.maxByOrNull { it.second }?.first
}

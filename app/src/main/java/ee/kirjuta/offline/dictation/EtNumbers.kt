package ee.kirjuta.offline.dictation

/**
 * Eesti arvsõnad numbriteks (dikteerimine: aadressid, Waze, hinnad): „Mäe tänav kaks, korter kakskümmend viis“
 * → „Mäe tänav 2, korter 25“. Ainult nimetav kääne (mudel kirjutab need sõnadena).
 * - arvud ≥ 10 → alati numbriks;
 * - 0–9 ainult kontekstis: teise arvu kõrval, pärast „tänav/maja/korter/nr/kell …“, pärast nime (suur algustäht
 *   keset lauset: „Mäe kaks“) või enne ühikut („viis eurot“). „Üks asi“ jääb sõnaks.
 * - 3+ järjestikust üksikut numbrit liidetakse (telefon, koodid): „viis viis kuus seitse“ → „5567“.
 */
object EtNumbers {
    private val units = mapOf(
        "null" to 0, "üks" to 1, "kaks" to 2, "kolm" to 3, "neli" to 4,
        "viis" to 5, "kuus" to 6, "seitse" to 7, "kaheksa" to 8, "üheksa" to 9,
    )
    private val unitStems = units.filter { it.value >= 1 }
    private val small = HashMap<String, Int>().apply {
        putAll(units)
        put("kümme", 10)
        for ((w, v) in unitStems) {
            put(w + "teist", 10 + v)
            if (v >= 2) put(w + "kümmend", v * 10)
        }
    }
    private val hundreds = HashMap<String, Int>().apply {
        put("sada", 100)
        for ((w, v) in unitStems) if (v >= 2) put(w + "sada", v * 100)
    }
    private val context = setOf(
        "tänav", "tn", "maantee", "mnt", "puiestee", "pst", "tee", "põik", "korter", "krt", "maja", "number", "nr",
        "kell", "plats", "väljak", "number", "korrus", "tuba", "laud", "rida", "koht", "versioon",
    )
    private val unitsAfter = setOf(
        "eurot", "euro", "senti", "protsenti", "kraadi", "km", "kilomeetrit", "meetrit", "kilo", "kilot", "liitrit",
        "tundi", "minutit", "sekundit", "päeva", "nädalat", "kuud", "aastat", "baari", "sõlme", "miili",
    )

    private class Out(val text: String, val num: Long?, val words: Int, val lead: String, val trail: String, val rawStart: Int)
    private class Tok(val lead: String, val word: String, val trail: String)

    private fun split(t: String): Tok {
        var a = 0; var b = t.length
        while (a < b && !t[a].isLetterOrDigit()) a++
        while (b > a && !t[b - 1].isLetterOrDigit()) b--
        return Tok(t.substring(0, a), t.substring(a, b), t.substring(b))
    }

    /** Loeb arvu sõnadest alates [i]. Tagastab (väärtus, sõnade arv) või null. Lõpetab kirjavahemärgi juures. */
    private fun parse(toks: List<Tok>, i: Int): Pair<Long, Int>? {
        var j = i
        fun w(k: Int) = toks.getOrNull(k)?.word?.lowercase()
        fun stopAfter(k: Int) = toks[k].trail.isNotEmpty() // koma/punkt lõpetab arvu
        // alla 1000 osa
        fun below1000(): Pair<Int, Int>? {
            val start = j
            var v = 0
            hundreds[w(j)]?.let { v += it; if (stopAfter(j)) { j++; return v to (j - start) }; j++ }
            val s = small[w(j)]
            if (s != null) {
                v += s; val k = j; j++
                // „kakskümmend viis“
                if (s >= 20 && s % 10 == 0 && !stopAfter(k)) units[w(j)]?.takeIf { it > 0 }?.let { v += it; j++ }
            }
            return if (j > start) v to (j - start) else null
        }
        val first = below1000()
        var total = 0L
        if (first != null) total = first.first.toLong()
        // tuhanded: „kaks tuhat viissada“, „tuhat“
        if (w(j) == "tuhat" && (first == null || toks[j - 1].trail.isEmpty())) {
            total = (if (first == null) 1 else total) * 1000
            val tk = j; j++
            if (!stopAfter(tk)) below1000()?.let { total += it.first }
        } else if (first == null) return null
        return total to (j - i)
    }

    fun convert(text: String): String {
        if (text.isBlank()) return text
        val raw = text.split(' ')
        val toks = raw.map { split(it) }
        val out = ArrayList<Out>()
        var i = 0
        while (i < toks.size) {
            val p = if (toks[i].word.isEmpty()) null else parse(toks, i)
            if (p != null) {
                val last = toks[i + p.second - 1]
                out += Out(p.first.toString(), p.first, p.second, toks[i].lead, last.trail, i)
                i += p.second
            } else {
                out += Out(raw[i], null, 1, "", "", i)
                i++
            }
        }
        // 0–9 ainult kontekstis
        val keep = BooleanArray(out.size) { k ->
            val o = out[k]
            val n = o.num ?: return@BooleanArray false
            if (n >= 10 || o.words > 1) return@BooleanArray true
            val prev = out.getOrNull(k - 1)
            val next = out.getOrNull(k + 1)
            val prevWord = prev?.let { split(it.text).word }.orEmpty()
            val prevEndsSentence = prev == null || prev.text.trimEnd().lastOrNull() in listOf('.', '!', '?')
            when {
                prev?.num != null && prev.trail.isEmpty() -> true
                next?.num != null && o.trail.isEmpty() -> true
                prevWord.lowercase() in context -> true
                !prevEndsSentence && prevWord.firstOrNull()?.isUpperCase() == true && prevWord.length > 1 -> true
                next != null && split(next.text).word.lowercase() in unitsAfter -> true
                else -> false
            }
        }
        val parts = ArrayList<String>()
        var k = 0
        while (k < out.size) {
            val o = out[k]
            if (o.num == null) { parts += o.text; k++; continue }
            if (!keep[k]) { // tagasi sõnadeks
                parts += raw.subList(o.rawStart, o.rawStart + o.words).joinToString(" "); k++; continue
            }
            // 3+ üksikut numbrit järjest → üheks („5567“)
            var e = k
            while (e + 1 < out.size && keep[e + 1] && out[e].trail.isEmpty() &&
                (out[e + 1].num ?: 99) < 10 && out[e + 1].words == 1 && (out[e].num ?: 99) < 10 && out[e].words == 1) e++
            if (e - k >= 2) {
                parts += o.lead + (k..e).joinToString("") { out[it].text } + out[e].trail
                k = e + 1
            } else {
                parts += o.lead + o.text + o.trail
                k++
            }
        }
        return parts.joinToString(" ")
    }

    /** Testjuhtumid (logi). Tagastab vigade arvu. */
    fun selfTest(log: (String) -> Unit): Int {
        val cases = listOf(
            "Mäe tänav kaks, korter kaks." to "Mäe tänav 2, korter 2.",
            "Mäe kaks" to "Mäe 2",
            "Üks asi veel." to "Üks asi veel.",
            "Tal on kaks last." to "Tal on kaks last.",
            "Kakskümmend viis eurot." to "25 eurot.",
            "See maksab viis eurot." to "See maksab 5 eurot.",
            "Pärnu maantee sada kakskümmend kolm" to "Pärnu maantee 123",
            "kaks tuhat kakskümmend kuus" to "2026",
            "Number viis viis kuus seitse kaks" to "Number 55672",
            "Kell kaheksa" to "Kell 8",
            "Ta tuli kümme minutit hiljem." to "Ta tuli 10 minutit hiljem.",
            "BMW E kuuskümmend viis" to "BMW E 65",
        )
        var bad = 0
        for ((inp, want) in cases) {
            val got = convert(inp)
            if (got != want) bad++
            log("${if (got == want) "✓" else "✗"} $inp → $got${if (got != want) "  (oodatud: $want)" else ""}")
        }
        return bad
    }
}

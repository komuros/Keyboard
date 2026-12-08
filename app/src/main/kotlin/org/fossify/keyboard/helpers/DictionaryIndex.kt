package org.fossify.keyboard.helpers

import org.json.JSONArray
import java.text.Normalizer
import kotlin.math.abs
import kotlin.math.min

const val MAX_SUGGESTIONS = 3
private const val MAX_LENGTH_DIFF = 2
private const val MAX_EDIT_DISTANCE = 2
private const val MIN_WORD_LENGTH = 2
// below this typed length the input is considered a word in progress: only prefix completions
// are suggested; from this length on, spelling corrections are merged in (see findSuggestions)
private const val MIN_CORRECTION_LENGTH = 3

// weight of the personal (user language model) boost relative to the dictionary rank: a word
// typed ~1000 times (boost ~3) gains ~15000 points, enough to outrank frequent dictionary words
private const val PERSONAL_WEIGHT = 5_000.0

/**
 * Pure, Android-free word index built from a dictionary JSON file
 * ([ [word, log10(frequency)], ... ], most frequent first).
 *
 * Matching is case-insensitive AND accent-insensitive: keys are folded (lowercased, apostrophe
 * unified, diacritics stripped, see [normalizeKey]) so that "ca" matches "ça" and "tres" matches
 * "très" — the fastText-sourced dictionaries keep the accented spellings while users often type
 * without accents. A display map keeps the original spelling (accents and case) to show in the
 * suggestion strip, and an exact-form set keeps [isValidWord] strict: "ca" is still not a valid
 * French word even though it folds to the same key as "ça", so auto-correct on space can fix it.
 */
class DictionaryIndex private constructor(
    private val ranks: Map<String, Int>,
    private val display: Map<String, String>,
    private val exactWords: Set<String>
) {
    val size: Int get() = ranks.size

    fun isValidWord(word: String): Boolean {
        val w = word.lowercase().replace('’', '\'')
        if (exactWords.contains(w)) {
            return true
        }
        // elided/contracted word ("l'homme", "don't"): valid when the part after the last
        // apostrophe is a known word
        val apostropheIndex = w.lastIndexOf('\'')
        return apostropheIndex >= 0 && exactWords.contains(w.substring(apostropheIndex + 1))
    }

    /**
     * The most frequent words of the dictionary, used to predict the word following a space
     * before the user types its first letter. The dictionary holds unigram frequencies only,
     * so the most probable next word is simply the most frequent one (optionally excluding
     * the word that was just typed).
     */
    fun nextWordSuggestions(exclude: String? = null, limit: Int = MAX_SUGGESTIONS): List<String> {
        val excluded = exclude?.let { normalizeKey(it) }
        return ranks.entries
            .asSequence()
            .filter { it.key != excluded }
            .sortedByDescending { it.value }
            .take(limit)
            .map { display[it.key] ?: it.key }
            .toList()
    }

    /**
     * Suggests completions/corrections for [input]. [boost] adds a personal score per word
     * (from the on-device user language model, 0.0 when absent) on top of the dictionary rank.
     *
     * Two regimes: while the typed fragment is short (< [MIN_CORRECTION_LENGTH]) it is most
     * likely a word in progress, so only prefix completions are returned, most frequent first.
     * Once it is long enough to be a full word, spelling corrections (edit distance <= 2, length
     * within ±2, the first letter may be wrong) are merged with the completions, closest first —
     * so a same-length misspelling ("ces" -> "cet") is still proposed even when other words
     * start with the typed fragment ("cesser").
     */
    fun findSuggestions(input: String, boost: (String) -> Double = { 0.0 }): List<String> {
        val inputLower = normalizeKey(input)
        // an apostrophe inside the typed word (elision/contraction like "l'ho" or "don'"):
        // look up the part after the last apostrophe, then re-attach the prefix so the
        // word stays whole ("l'homme") instead of being split in two
        val split = (inputLower.lastIndexOf('\'') + 1).coerceAtLeast(0)
        val prefix = inputLower.substring(0, split)
        val lookup = inputLower.substring(split)
        // after an apostrophe ("d'a") even a single letter is enough, the prefix already
        // constrains the match; without one, keep the usual minimum word length
        if (lookup.isEmpty() || (prefix.isEmpty() && lookup.length < MIN_WORD_LENGTH)) return emptyList()

        // the personal boost is looked up with the displayed spelling (accents included): the
        // user language model stores words as the user typed them
        fun boostOf(key: String): Double = boost(display[key] ?: key)
        fun score(key: String): Double = (ranks[key] ?: 0) + PERSONAL_WEIGHT * boostOf(key)

        // prefix completions, distance = number of letters to append. The exact typed word is
        // only kept when its dictionary spelling differs (accent/case fix, e.g. "ca" -> "ça")
        val completionKeys = HashSet<String>()
        val completions = ArrayList<Pair<String, Int>>()
        for (word in ranks.keys) {
            if (word.startsWith(lookup) && (word != lookup || display[word] != input)) {
                completionKeys.add(word)
                completions.add(word to (word.length - lookup.length))
            }
        }

        if (lookup.length < MIN_CORRECTION_LENGTH) {
            return completions
                .sortedByDescending { score(it.first) }
                .take(MAX_SUGGESTIONS)
                .map { prefix + (display[it.first] ?: it.first) }
        }

        // spelling corrections: any word of similar length within edit distance, even when its
        // first letter differs (a typo on the first letter must still be corrected)
        val corrections = ranks.keys
            .filter { it.isNotEmpty() && !completionKeys.contains(it) && abs(it.length - lookup.length) <= MAX_LENGTH_DIFF }
            .map { it to levenshteinDistance(lookup, it) }
            .filter { it.second <= MAX_EDIT_DISTANCE }

        return (completions + corrections)
            .sortedWith(compareBy({ it.second }, { -score(it.first) }))
            .take(MAX_SUGGESTIONS)
            .map { prefix + (display[it.first] ?: it.first) }
    }

    private fun levenshteinDistance(a: String, b: String, maxDistance: Int = MAX_EDIT_DISTANCE): Int {
        val m = a.length
        val n = b.length
        val dp = Array(m + 1) { IntArray(n + 1) }

        for (i in 0..m) dp[i][0] = i
        for (j in 0..n) dp[0][j] = j

        for (i in 1..m) {
            var rowMin = Int.MAX_VALUE
            for (j in 1..n) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                dp[i][j] = min(
                    min(dp[i - 1][j] + 1, dp[i][j - 1] + 1),
                    dp[i - 1][j - 1] + cost
                )
                rowMin = min(rowMin, dp[i][j])
            }
            if (rowMin > maxDistance) return maxDistance + 1
        }

        return dp[m][n]
    }

    companion object {
        val EMPTY = DictionaryIndex(emptyMap(), emptyMap(), emptySet())

        /**
         * Folds a word for matching: lowercase, unify the typographic apostrophe, strip
         * diacritics (NFD decomposition + combining marks) and fold the few Latin letters
         * that do not decompose ("æ"->"ae", "œ"->"oe", "ø"->"o", "ß"->"ss", ...).
         * "ça" and "ca" fold to the same key; the accented form is kept separately for display.
         */
        fun normalizeKey(word: String): String {
            val nfd = Normalizer.normalize(word.lowercase().replace('’', '\''), Normalizer.Form.NFD)
            val out = StringBuilder(nfd.length)
            for (ch in nfd) {
                when (ch) {
                    in '\u0300'..'\u036F' -> Unit // combining diacritical marks: dropped
                    'æ' -> out.append("ae")
                    'œ' -> out.append("oe")
                    'ø' -> out.append('o')
                    'ß' -> out.append("ss")
                    'đ' -> out.append('d')
                    'ł' -> out.append('l')
                    'þ' -> out.append("th")
                    'ı' -> out.append('i')
                    else -> out.append(ch)
                }
            }
            return out.toString()
        }

        /** parses wordfreq-style JSON: [ [word, log10(frequency)], ... ], most frequent first */
        fun fromJson(json: String): DictionaryIndex {
            val ranks = HashMap<String, Int>()
            val display = HashMap<String, String>()
            val exactWords = HashSet<String>()
            val jsonArray = JSONArray(json)
            for (i in 0 until jsonArray.length()) {
                val word = jsonArray.getJSONArray(i).getString(0)
                exactWords.add(word.lowercase().replace('’', '\''))
                val key = normalizeKey(word)
                val rank = jsonArray.length() - i
                ranks[key] = maxOf(ranks[key] ?: 0, rank)
                // display: the first occurrence (most frequent) wins, except that an
                // all-lowercase spelling is preferred when the dictionary holds both cases of
                // the same word ("london"/"London" -> "london"); accented forms keep their rank
                // order ("ça" stays "ça" even if a rarer unaccented "ca" also exists)
                val current = display[key]
                if (current == null ||
                    (current.lowercase() == word.lowercase() && word == word.lowercase())
                ) {
                    display[key] = word
                }
            }
            return DictionaryIndex(ranks, display, exactWords)
        }
    }
}

package com.jidenna.activitylog.service

import com.jidenna.activitylog.data.LearnedBigram
import com.jidenna.activitylog.data.LearnedBigramDao
import com.jidenna.activitylog.data.LearnedWord
import com.jidenna.activitylog.data.LearnedWordDao
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * The part of the suggestion bar that gets better the more you type.
 *
 * Every word you finish (and the word that came right before it) is
 * remembered: in memory for instant lookups while typing, and in Room so it
 * survives the app restarting. Counts only ever go up, so a word or phrase
 * you actually use rises above the bundled word list over time — this is
 * your own typing, not Gboard's trained model, but it's what makes a fixed
 * word list start to feel personal.
 */
class LearnedDictionary(
    private val wordDao: LearnedWordDao,
    private val bigramDao: LearnedBigramDao,
    private val scope: CoroutineScope
) {
    private val wordCounts = ConcurrentHashMap<String, Int>()
    private val bigramCounts = ConcurrentHashMap<String, ConcurrentHashMap<String, Int>>()

    /** Loads everything learned so far into memory. Call once, off the main thread,
     *  before relying on [topCompletions] / [topNextWords]. */
    suspend fun load() {
        wordDao.getAll().forEach { wordCounts[it.word] = it.count }
        bigramDao.getAll().forEach { bigramCounts.getOrPut(it.prevWord) { ConcurrentHashMap() }[it.nextWord] = it.count }
    }

    fun learnWord(word: String) {
        val w = word.lowercase().trim()
        if (w.length < 2) return
        val newCount = (wordCounts[w] ?: 0) + 1
        wordCounts[w] = newCount
        scope.launch(Dispatchers.IO) {
            wordDao.upsert(LearnedWord(w, newCount, System.currentTimeMillis()))
        }
    }

    fun learnBigram(previousWord: String, word: String) {
        val p = previousWord.lowercase().trim()
        val w = word.lowercase().trim()
        if (p.isEmpty() || w.isEmpty()) return
        val forPrev = bigramCounts.getOrPut(p) { ConcurrentHashMap() }
        val newCount = (forPrev[w] ?: 0) + 1
        forPrev[w] = newCount
        scope.launch(Dispatchers.IO) {
            bigramDao.upsert(LearnedBigram(p, w, newCount))
        }
    }

    /** Up to [limit] learned words starting with [prefix], most-typed first. */
    fun topCompletions(prefix: String, limit: Int = 3): List<String> {
        if (prefix.isBlank()) return emptyList()
        val lower = prefix.lowercase()
        return wordCounts.entries.asSequence()
            .filter { it.key.startsWith(lower) }
            .sortedByDescending { it.value }
            .map { it.key }
            .take(limit)
            .toList()
    }

    /** Up to [limit] words learned to follow [previousWord], most-typed first. */
    fun topNextWords(previousWord: String, limit: Int = 3): List<String> {
        val p = previousWord.lowercase().trim()
        val forPrev = bigramCounts[p] ?: return emptyList()
        return forPrev.entries.sortedByDescending { it.value }.map { it.key }.take(limit)
    }
}

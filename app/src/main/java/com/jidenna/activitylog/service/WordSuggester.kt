package com.jidenna.activitylog.service

import android.content.Context
import java.io.BufferedReader
import java.io.InputStreamReader

/**
 * Lightweight, fully offline word suggestion for the suggestion bar: prefix
 * completion from a bundled common-word list (app/src/main/assets/common_words.txt,
 * roughly ordered by frequency) plus a small built-in next-word map.
 *
 * This is not a real dictionary or language model like Gboard's — there's no
 * network access to fetch one — but it covers everyday texting words well
 * enough to complete and predict common short messages.
 */
class WordSuggester(private val context: Context) {

    private val words: List<String> by lazy { loadWords() }

    private val bigrams: Map<String, List<String>> = mapOf(
        "i" to listOf("am", "have", "will", "think", "was", "need", "want"),
        "i'm" to listOf("not", "going", "sorry", "fine", "good", "busy"),
        "you" to listOf("are", "have", "can", "should", "need", "want"),
        "we" to listOf("are", "have", "will", "need", "should", "can"),
        "they" to listOf("are", "have", "will", "need"),
        "he" to listOf("is", "was", "has", "will"),
        "she" to listOf("is", "was", "has", "will"),
        "it" to listOf("is", "was", "has", "will"),
        "to" to listOf("be", "do", "go", "get", "have", "the"),
        "going" to listOf("to", "home", "out", "there"),
        "how" to listOf("are", "is", "do", "to"),
        "thank" to listOf("you", "god"),
        "thanks" to listOf("for", "a"),
        "let" to listOf("me", "us", "know"),
        "can" to listOf("you", "i", "we"),
        "will" to listOf("be", "you", "do"),
        "please" to listOf("let", "send", "help", "check"),
        "see" to listOf("you", "if", "it"),
        "talk" to listOf("to", "later", "soon"),
        "call" to listOf("me", "you", "back"),
        "on" to listOf("the", "my", "it"),
        "in" to listOf("the", "a", "my"),
        "for" to listOf("the", "you", "a"),
        "have" to listOf("a", "to", "you"),
        "do" to listOf("you", "it", "not"),
        "are" to listOf("you", "we", "they")
    )

    private fun loadWords(): List<String> {
        return try {
            context.assets.open("common_words.txt").use { stream ->
                BufferedReader(InputStreamReader(stream)).readLines()
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** Up to [limit] words starting with [prefix] (case-insensitive), most common first. */
    fun completionsFor(prefix: String, limit: Int = 3): List<String> {
        if (prefix.isBlank()) return emptyList()
        val lower = prefix.lowercase()
        val matches = words.asSequence()
            .filter { it.startsWith(lower) }
            .take(limit * 5) // list is roughly frequency-ordered, so an early cutoff keeps this cheap
            .toList()

        val capitalized = prefix.firstOrNull()?.isUpperCase() == true
        val cased = if (capitalized) matches.map { it.replaceFirstChar(Char::uppercase) } else matches
        return cased.distinct().take(limit)
    }

    /** Up to [limit] likely next words after [previousWord]. */
    fun nextWordSuggestions(previousWord: String, limit: Int = 3): List<String> {
        val key = previousWord.lowercase().trim()
        val predicted = bigrams[key]
        if (!predicted.isNullOrEmpty()) return predicted.take(limit)
        return words.take(limit)
    }
}

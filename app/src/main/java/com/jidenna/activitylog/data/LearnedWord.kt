package com.jidenna.activitylog.data

import androidx.room.Entity
import androidx.room.PrimaryKey

/** One word the keyboard has seen you type, and how many times — used to
 *  rank the suggestion bar's own completions above the bundled word list. */
@Entity(tableName = "learned_words")
data class LearnedWord(
    @PrimaryKey val word: String,
    val count: Int,
    val lastUsed: Long
)

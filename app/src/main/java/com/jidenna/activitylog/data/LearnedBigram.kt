package com.jidenna.activitylog.data

import androidx.room.Entity

/** How often [nextWord] has followed [previousWord] in what you've typed —
 *  used for the suggestion bar's next-word predictions after a space. */
@Entity(tableName = "learned_bigrams", primaryKeys = ["prevWord", "nextWord"])
data class LearnedBigram(
    val prevWord: String,
    val nextWord: String,
    val count: Int
)

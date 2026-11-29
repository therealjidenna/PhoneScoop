package com.jidenna.activitylog.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

@Dao
interface LearnedWordDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(word: LearnedWord)

    @Query("SELECT * FROM learned_words")
    suspend fun getAll(): List<LearnedWord>
}

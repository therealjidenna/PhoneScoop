package com.jidenna.activitylog.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

@Dao
interface LearnedBigramDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(bigram: LearnedBigram)

    @Query("SELECT * FROM learned_bigrams")
    suspend fun getAll(): List<LearnedBigram>
}

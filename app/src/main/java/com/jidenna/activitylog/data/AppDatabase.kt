package com.jidenna.activitylog.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [ActivityEntry::class, LearnedWord::class, LearnedBigram::class],
    version = 2,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun activityDao(): ActivityDao
    abstract fun learnedWordDao(): LearnedWordDao
    abstract fun learnedBigramDao(): LearnedBigramDao

    companion object {
        // v1 -> v2: added the suggestion bar's own learned-word and learned-bigram
        // tables. This is a real migration, not fallbackToDestructiveMigration,
        // specifically so your existing activity_entries logs are never wiped.
        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `learned_words` (" +
                        "`word` TEXT NOT NULL, `count` INTEGER NOT NULL, `lastUsed` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`word`))"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `learned_bigrams` (" +
                        "`prevWord` TEXT NOT NULL, `nextWord` TEXT NOT NULL, `count` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`prevWord`, `nextWord`))"
                )
            }
        }

        @Volatile private var INSTANCE: AppDatabase? = null

        fun get(context: Context): AppDatabase =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "activity_log.db"
                )
                    .addMigrations(MIGRATION_1_2)
                    .build().also { INSTANCE = it }
            }
    }
}

package com.intentguard.app.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        AttentionRecordEntity::class,
        GuardEventEntity::class,
        CalibrationRuleEntity::class,
        VerdictCacheEntity::class
    ],
    version = 1,
    exportSchema = true
)
abstract class IntentDatabase : RoomDatabase() {
    abstract fun attentionRecordDao(): AttentionRecordDao
    abstract fun guardEventDao(): GuardEventDao
    abstract fun calibrationRuleDao(): CalibrationRuleDao
    abstract fun verdictCacheDao(): VerdictCacheDao

    companion object {
        @Volatile
        private var INSTANCE: IntentDatabase? = null

        fun getInstance(context: Context): IntentDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    IntentDatabase::class.java,
                    "intent_guard.db"
                )
                    .fallbackToDestructiveMigration()
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}

package com.intentguard.app.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        AttentionRecordEntity::class,
        GuardEventEntity::class,
        CalibrationRuleEntity::class,
        VerdictCacheEntity::class
    ],
    version = 2,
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

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE attention_records ADD COLUMN sourceUrl TEXT NOT NULL DEFAULT ''")
            }
        }

        fun getInstance(context: Context): IntentDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    IntentDatabase::class.java,
                    "intent_guard.db"
                )
                    .addMigrations(MIGRATION_1_2)
                    .fallbackToDestructiveMigration()
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}

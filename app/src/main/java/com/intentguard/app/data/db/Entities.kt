package com.intentguard.app.data.db

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "attention_records",
    indices = [Index("createdAt"), Index("domain")]
)
data class AttentionRecordEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val title: String,
    val author: String = "",
    val sourceApp: String = "手动记录",
    val sourceUrl: String = "",
    val domain: String,
    val topicLabel: String,
    val tagsJson: String = "[]",
    val durationSeconds: Int = 300,
    val userNote: String = "",
    val isDemo: Boolean = false,
    val createdAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "guard_events",
    indices = [Index("createdAt"), Index("cardKey")]
)
data class GuardEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val cardKey: String,
    val title: String,
    val author: String = "",
    val category: String,
    val reason: String,
    val confidence: Float,
    val action: String,
    val verdictSource: String,
    val latencyMs: Long,
    val activeIntent: String = "",
    val studyModeActive: Boolean = false,
    val createdAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "calibration_rules",
    indices = [Index("pattern")]
)
data class CalibrationRuleEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val matchType: String, // AUTHOR, TITLE_EXACT, KEYWORD
    val pattern: String,
    val forceAction: String, // ALLOW, BLOCK
    val note: String = "",
    val createdAt: Long = System.currentTimeMillis()
)

@Entity(tableName = "verdict_cache")
data class VerdictCacheEntity(
    @PrimaryKey val cacheKey: String,
    val shouldBlock: Boolean,
    val category: String,
    val confidence: Float,
    val reason: String,
    val verdictSource: String,
    val updatedAt: Long = System.currentTimeMillis()
)

package com.intentguard.app.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface AttentionRecordDao {
    @Query("SELECT * FROM attention_records WHERE isDemo = 0 ORDER BY createdAt DESC")
    fun observeRealRecords(): Flow<List<AttentionRecordEntity>>

    @Query("SELECT * FROM attention_records WHERE isDemo = 0 AND createdAt >= :sinceMs ORDER BY createdAt DESC")
    fun observeRealRecordsSince(sinceMs: Long): Flow<List<AttentionRecordEntity>>

    @Query("SELECT * FROM attention_records WHERE isDemo = 0 ORDER BY createdAt DESC LIMIT :limit")
    suspend fun getRecentRealRecords(limit: Int = 50): List<AttentionRecordEntity>

    @Query("SELECT * FROM attention_records WHERE isDemo = 0 ORDER BY createdAt DESC")
    suspend fun getAllRealRecords(): List<AttentionRecordEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(record: AttentionRecordEntity): Long

    @Update
    suspend fun update(record: AttentionRecordEntity)

    @Query("UPDATE attention_records SET userNote = :note WHERE id = :id")
    suspend fun updateNote(id: Long, note: String)

    @Query("UPDATE attention_records SET sourceUrl = :url WHERE id = :id")
    suspend fun updateSourceUrl(id: Long, url: String)

    @Query("UPDATE attention_records SET title = :title WHERE id = :id")
    suspend fun updateTitle(id: Long, title: String)

    @Query("UPDATE attention_records SET durationSeconds = :durationSeconds, sourceUrl = :sourceUrl, tagsJson = :tagsJson, author = :author WHERE id = :id")
    suspend fun updateSessionDetails(
        id: Long,
        durationSeconds: Int,
        sourceUrl: String,
        tagsJson: String,
        author: String
    )

    @Query("UPDATE attention_records SET durationSeconds = :durationSeconds, sourceUrl = :sourceUrl, tagsJson = :tagsJson, author = :author, domain = :domain, topicLabel = :topicLabel, userNote = :userNote, createdAt = :createdAt WHERE id = :id")
    suspend fun updateMergedRecord(
        id: Long,
        durationSeconds: Int,
        sourceUrl: String,
        tagsJson: String,
        author: String,
        domain: String,
        topicLabel: String,
        userNote: String,
        createdAt: Long
    )

    @Query("DELETE FROM attention_records WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM attention_records")
    suspend fun deleteAll()
}

@Dao
interface GuardEventDao {
    @Query("SELECT * FROM guard_events ORDER BY createdAt DESC LIMIT :limit")
    fun observeRecent(limit: Int = 100): Flow<List<GuardEventEntity>>

    @Query("SELECT * FROM guard_events WHERE createdAt >= :sinceMs ORDER BY createdAt DESC")
    fun observeSince(sinceMs: Long): Flow<List<GuardEventEntity>>

    @Query("SELECT * FROM guard_events ORDER BY createdAt DESC")
    suspend fun getAll(): List<GuardEventEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(event: GuardEventEntity): Long

    @Query("UPDATE guard_events SET action = :action WHERE id = :id")
    suspend fun updateAction(id: Long, action: String)

    @Query("DELETE FROM guard_events")
    suspend fun deleteAll()
}

@Dao
interface CalibrationRuleDao {
    @Query("SELECT * FROM calibration_rules ORDER BY createdAt DESC")
    fun observeAll(): Flow<List<CalibrationRuleEntity>>

    @Query("SELECT * FROM calibration_rules ORDER BY createdAt DESC")
    suspend fun getAll(): List<CalibrationRuleEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(rule: CalibrationRuleEntity): Long

    @Query("DELETE FROM calibration_rules WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM calibration_rules")
    suspend fun deleteAll()
}

@Dao
interface VerdictCacheDao {
    @Query("SELECT * FROM verdict_cache WHERE cacheKey = :key LIMIT 1")
    suspend fun get(key: String): VerdictCacheEntity?

    @Query("SELECT * FROM verdict_cache ORDER BY updatedAt DESC LIMIT :limit")
    suspend fun getRecent(limit: Int): List<VerdictCacheEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(entry: VerdictCacheEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putAll(entries: List<VerdictCacheEntity>)

    @Query("DELETE FROM verdict_cache WHERE updatedAt < :olderThanMs")
    suspend fun evictOlderThan(olderThanMs: Long)

    @Query("DELETE FROM verdict_cache")
    suspend fun deleteAll()
}

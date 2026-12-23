package com.maciekhetman.cubetimer.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import androidx.room.Upsert
import com.maciekhetman.cubetimer.data.local.entity.SolveEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface SolveDao {

    // --- Reactive Flow Queries ---

    @Query("""
        SELECT * FROM solves 
        WHERE owner_id = :ownerId AND session_id = :sessionId AND deleted_at IS NULL 
        ORDER BY solved_at DESC
    """)
    fun observeSolvesBySessionDesc(ownerId: String, sessionId: String): Flow<List<SolveEntity>>

    @Query("""
        SELECT * FROM solves 
        WHERE owner_id = :ownerId AND deleted_at IS NULL 
        ORDER BY solved_at ASC
    """)
    fun observeAllSolves(ownerId: String): Flow<List<SolveEntity>>

    // --- Prior Best Solve Lookup (Historical PB Calculation) ---

    @Query("""
        SELECT MIN(CASE WHEN penalty = 'plus_two' THEN duration_ms + 2000 ELSE duration_ms END)
        FROM solves 
        WHERE owner_id = :ownerId 
          AND event = :event 
          AND (:excludeSolveId IS NULL OR id != :excludeSolveId)
          AND solved_at < :solvedAt 
          AND deleted_at IS NULL 
          AND penalty != 'dnf'
    """)
    suspend fun getPriorBestSolveDuration(
        ownerId: String,
        event: String,
        solvedAt: String,
        excludeSolveId: String? = null
    ): Long?

    // --- One-Shot Queries ---

    @Query("""
        SELECT * FROM solves 
        WHERE owner_id = :ownerId 
          AND (:sessionId IS NULL OR session_id = :sessionId) 
          AND (:event IS NULL OR event = :event) 
          AND deleted_at IS NULL 
        ORDER BY solved_at ASC
    """)
    suspend fun getSolvesByScope(
        ownerId: String,
        sessionId: String? = null,
        event: String? = null
    ): List<SolveEntity>

    @Query("SELECT * FROM solves WHERE id = :id LIMIT 1")
    suspend fun getSolveById(id: String): SolveEntity?

    @Query("SELECT * FROM solves WHERE id IN (:ids)")
    suspend fun getSolvesByIds(ids: List<String>): List<SolveEntity>

    @Query("""
        SELECT * FROM solves 
        WHERE owner_id = :ownerId AND event = :event AND deleted_at IS NULL 
        ORDER BY solved_at ASC
    """)
    suspend fun getSolvesByEvent(ownerId: String, event: String): List<SolveEntity>

    @Query("""
        SELECT * FROM solves 
        WHERE owner_id = :ownerId AND session_id = :sessionId AND deleted_at IS NULL 
        ORDER BY solved_at ASC
    """)
    suspend fun getSolvesBySession(ownerId: String, sessionId: String): List<SolveEntity>

    @Query("""
        SELECT * FROM solves 
        WHERE owner_id = :ownerId AND session_id = :sessionId AND deleted_at IS NULL 
        ORDER BY solved_at DESC 
        LIMIT 1
    """)
    suspend fun getLastSolveForSession(ownerId: String, sessionId: String): SolveEntity?

    @Query("SELECT * FROM solves WHERE owner_id = :ownerId AND deleted_at IS NULL")
    suspend fun getAllActiveSolvesForOwner(ownerId: String): List<SolveEntity>

    @Query("SELECT * FROM solves WHERE owner_id = :ownerId")
    suspend fun getAllSolvesForOwner(ownerId: String): List<SolveEntity>

    /** Non-deleted solves of [ownerId] that belong to no session (History only lists solves by session). */
    @Query("""
        SELECT * FROM solves
        WHERE owner_id = :ownerId AND session_id IS NULL AND deleted_at IS NULL
    """)
    suspend fun getActiveSolvesWithoutSession(ownerId: String): List<SolveEntity>

    // --- Insert / Update / Upsert Operations ---

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(solve: SolveEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(solves: List<SolveEntity>): List<Long>

    @Update
    suspend fun update(solve: SolveEntity): Int

    @Upsert
    suspend fun upsert(solve: SolveEntity): Long

    @Upsert
    suspend fun upsertAll(solves: List<SolveEntity>): List<Long>

    // --- Soft Delete Operations ---

    @Query("UPDATE solves SET deleted_at = :deletedAt, updated_at = :updatedAt WHERE id = :id")
    suspend fun softDelete(id: String, deletedAt: String, updatedAt: String): Int

    @Query("UPDATE solves SET deleted_at = :deletedAt, updated_at = :updatedAt WHERE id IN (:ids)")
    suspend fun softDeleteAll(ids: List<String>, deletedAt: String, updatedAt: String): Int

    // --- Guest Adoption & Bulk Updates ---

    /**
     * Takes the owner's solves out of sessions that are deleted. Deleted sessions aren't uploaded
     * when an account adopts the data, and the server refuses a solve whose session it doesn't have.
     */
    @Query("""
        UPDATE solves SET session_id = NULL
        WHERE owner_id = :ownerId AND deleted_at IS NULL
          AND session_id IN (SELECT id FROM sessions WHERE deleted_at IS NOT NULL)
    """)
    suspend fun detachFromDeletedSessions(ownerId: String): Int

    /** Owners with solves whose sync cursor lies in the given range. */
    @Query("""
        SELECT DISTINCT solves.owner_id FROM solves
        JOIN sync_metadata ON sync_metadata.owner_id = solves.owner_id
        WHERE solves.deleted_at IS NULL AND sync_metadata.cursor BETWEEN :minCursor AND :maxCursor
    """)
    suspend fun getOwnersWithCursorBetween(minCursor: Long, maxCursor: Long): List<String>

    @Query("""
        UPDATE solves
        SET owner_id = :targetOwnerId, version = 0, updated_at = :updatedAt
        WHERE owner_id = :guestOwnerId
    """)
    suspend fun adoptGuestSolves(guestOwnerId: String, targetOwnerId: String, updatedAt: String): Int
}

package com.calmcast.podcast.data

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/**
 * Played and archived flags for an episode.
 *
 * A non-null `*Modified` time means the change was made in CalmCast and hasn't been
 * sent to Pocket Casts yet. Sync clears it once Pocket Casts has the change.
 */
@Entity(tableName = "episode_state")
data class EpisodeState(
    @PrimaryKey val episodeId: String,
    val played: Boolean = false,
    val archived: Boolean = false,
    val playedModified: Long? = null,
    val archivedModified: Long? = null
)

@Dao
interface EpisodeStateDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfMissing(state: EpisodeState)

    // Single-statement updates, so a change made while sync is running is never overwritten
    // by a stale copy of the row.

    @Query("UPDATE episode_state SET played = :played, playedModified = :modified WHERE episodeId = :episodeId")
    suspend fun setPlayedLocally(episodeId: String, played: Boolean, modified: Long)

    @Query("UPDATE episode_state SET archived = :archived, archivedModified = :modified WHERE episodeId = :episodeId")
    suspend fun setArchivedLocally(episodeId: String, archived: Boolean, modified: Long)

    /** Applies a Pocket Casts value only if there is no unsent local change. Returns rows changed. */
    @Query("UPDATE episode_state SET played = :played WHERE episodeId = :episodeId AND playedModified IS NULL AND played != :played")
    suspend fun pullPlayed(episodeId: String, played: Boolean): Int

    @Query("UPDATE episode_state SET archived = :archived WHERE episodeId = :episodeId AND archivedModified IS NULL AND archived != :archived")
    suspend fun pullArchived(episodeId: String, archived: Boolean): Int

    /** Marks a played change as sent, unless it was changed again since [sent]. */
    @Query("UPDATE episode_state SET playedModified = NULL WHERE episodeId = :episodeId AND playedModified = :sent")
    suspend fun clearPlayedModified(episodeId: String, sent: Long): Int

    @Query("UPDATE episode_state SET archivedModified = NULL WHERE episodeId = :episodeId AND archivedModified = :sent")
    suspend fun clearArchivedModified(episodeId: String, sent: Long)

    /** Drops every unsent change, so none of them reaches a different Pocket Casts account. */
    @Query("UPDATE episode_state SET playedModified = NULL, archivedModified = NULL")
    suspend fun clearAllPending()

    @Query("SELECT * FROM episode_state WHERE episodeId = :episodeId")
    suspend fun get(episodeId: String): EpisodeState?

    @Query("SELECT * FROM episode_state WHERE episodeId IN (:episodeIds)")
    suspend fun getAll(episodeIds: List<String>): List<EpisodeState>

    @Query("SELECT * FROM episode_state WHERE played = 1 OR archived = 1 OR playedModified IS NOT NULL OR archivedModified IS NOT NULL")
    fun observeMarked(): Flow<List<EpisodeState>>
}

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
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(state: EpisodeState)

    @Query("SELECT * FROM episode_state WHERE episodeId = :episodeId")
    suspend fun get(episodeId: String): EpisodeState?

    @Query("SELECT * FROM episode_state WHERE episodeId IN (:episodeIds)")
    suspend fun getAll(episodeIds: List<String>): List<EpisodeState>

    @Query("SELECT * FROM episode_state WHERE played = 1 OR archived = 1 OR playedModified IS NOT NULL OR archivedModified IS NOT NULL")
    fun observeMarked(): Flow<List<EpisodeState>>
}

package com.glint.tv.core.db

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.glint.tv.core.model.CanonicalWork
import com.glint.tv.core.model.StandardCategory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

@Entity(tableName = "watch_history")
data class WatchHistoryEntity(
    @PrimaryKey val canonicalKey: String,
    val displayTitle: String,
    val pic: String,
    val year: String,
    val area: String,
    val siteKey: String,
    val siteName: String,
    val repoTag: String,
    val vodId: String,
    val seasonLabel: String,
    val flagName: String,
    val episodeIndex: Int,
    val episodeName: String,
    val positionMs: Long,
    val durationMs: Long,
    val updatedAt: Long
) {
    val progressPercent: Int
        get() = if (durationMs > 0L) ((positionMs * 100L) / durationMs).toInt().coerceIn(0, 100) else 0
}

@Dao
interface WatchHistoryDao {
    @Query("SELECT * FROM watch_history ORDER BY updatedAt DESC LIMIT :limit")
    fun getRecentSync(limit: Int = 60): List<WatchHistoryEntity>

    @Query("SELECT * FROM watch_history WHERE canonicalKey = :canonicalKey LIMIT 1")
    fun getByCanonicalKeySync(canonicalKey: String): WatchHistoryEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun upsertSync(entity: WatchHistoryEntity)

    @Query("DELETE FROM watch_history WHERE canonicalKey = :canonicalKey")
    fun deleteByKeySync(canonicalKey: String)

    @Query("DELETE FROM watch_history")
    fun clearAllSync()
}

@Entity(tableName = "favorites")
data class FavoriteEntity(
    @PrimaryKey val canonicalKey: String,
    val displayTitle: String,
    val pic: String,
    val year: String,
    val area: String,
    val language: String,
    val genre: String,
    val rating: Float,
    val remarks: String,
    val categoryKey: String,
    val addedAt: Long
) {
    fun toCanonicalWork(): CanonicalWork = CanonicalWork(
        canonicalKey = canonicalKey,
        displayTitle = displayTitle,
        pic = pic,
        year = year,
        area = area,
        language = language,
        genre = genre,
        rating = rating,
        remarks = remarks,
        categoryHint = categoryKey.takeIf { it.isNotBlank() }?.let { StandardCategory.fromKey(it) },
        variants = emptyList()
    )
}

@Dao
interface FavoriteDao {
    @Query("SELECT * FROM favorites ORDER BY addedAt DESC LIMIT :limit")
    fun getAllSync(limit: Int = 100): List<FavoriteEntity>

    @Query("SELECT * FROM favorites WHERE canonicalKey = :canonicalKey LIMIT 1")
    fun getByKeySync(canonicalKey: String): FavoriteEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun upsertSync(entity: FavoriteEntity)

    @Query("DELETE FROM favorites WHERE canonicalKey = :canonicalKey")
    fun deleteByKeySync(canonicalKey: String)

    @Query("DELETE FROM favorites")
    fun clearAllSync()
}

@Database(entities = [WatchHistoryEntity::class, FavoriteEntity::class], version = 2, exportSchema = false)
abstract class AppDatabase : RoomDatabase() {
    abstract fun watchHistoryDao(): WatchHistoryDao
    abstract fun favoriteDao(): FavoriteDao

    private val _recentFlow = MutableStateFlow<List<WatchHistoryEntity>>(emptyList())
    val recentFlow: StateFlow<List<WatchHistoryEntity>> = _recentFlow.asStateFlow()

    private val _favoritesFlow = MutableStateFlow<List<FavoriteEntity>>(emptyList())
    val favoritesFlow: StateFlow<List<FavoriteEntity>> = _favoritesFlow.asStateFlow()

    val watchedKeys: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private fun syncWatchedKeys(list: List<WatchHistoryEntity>) {
        watchedKeys.clear()
        for (h in list) {
            if (h.progressPercent >= 90) watchedKeys.add(h.canonicalKey)
        }
    }

    suspend fun refreshHistoryFlow() = withContext(Dispatchers.IO) {
        val list = watchHistoryDao().getRecentSync(60)
        syncWatchedKeys(list)
        _recentFlow.value = list
    }

    suspend fun getAllHistoryForBackup(): List<WatchHistoryEntity> = withContext(Dispatchers.IO) {
        watchHistoryDao().getRecentSync(200)
    }

    suspend fun getAllFavoritesForBackup(): List<FavoriteEntity> = withContext(Dispatchers.IO) {
        favoriteDao().getAllSync(200)
    }

    suspend fun upsertFavoriteEntity(entity: FavoriteEntity) = withContext(Dispatchers.IO) {
        favoriteDao().upsertSync(entity)
        _favoritesFlow.value = favoriteDao().getAllSync(100)
    }

    suspend fun refreshFavoritesFlow() = withContext(Dispatchers.IO) {
        _favoritesFlow.value = favoriteDao().getAllSync(100)
    }

    suspend fun isFavorite(canonicalKey: String): Boolean = withContext(Dispatchers.IO) {
        favoriteDao().getByKeySync(canonicalKey) != null
    }

    suspend fun toggleFavorite(work: CanonicalWork): Boolean = withContext(Dispatchers.IO) {
        val existing = favoriteDao().getByKeySync(work.canonicalKey)
        val nowFav = if (existing != null) {
            favoriteDao().deleteByKeySync(work.canonicalKey)
            false
        } else {
            favoriteDao().upsertSync(
                FavoriteEntity(
                    canonicalKey = work.canonicalKey,
                    displayTitle = work.displayTitle,
                    pic = work.pic,
                    year = work.year,
                    area = work.area,
                    language = work.effectiveLanguage,
                    genre = work.genre,
                    rating = work.rating,
                    remarks = work.remarks,
                    categoryKey = work.categoryHint?.key.orEmpty(),
                    addedAt = System.currentTimeMillis()
                )
            )
            true
        }
        _favoritesFlow.value = favoriteDao().getAllSync(100)
        nowFav
    }

    suspend fun removeFavorite(canonicalKey: String) = withContext(Dispatchers.IO) {
        favoriteDao().deleteByKeySync(canonicalKey)
        _favoritesFlow.value = favoriteDao().getAllSync(100)
    }

    suspend fun clearAllFavorites() = withContext(Dispatchers.IO) {
        favoriteDao().clearAllSync()
        _favoritesFlow.value = emptyList()
    }

    suspend fun getByCanonicalKey(canonicalKey: String): WatchHistoryEntity? = withContext(Dispatchers.IO) {
        watchHistoryDao().getByCanonicalKeySync(canonicalKey)
    }

    suspend fun upsertHistory(entity: WatchHistoryEntity) = withContext(Dispatchers.IO) {
        watchHistoryDao().upsertSync(entity)
        val list = watchHistoryDao().getRecentSync(60)
        syncWatchedKeys(list)
        _recentFlow.value = list
    }

    suspend fun deleteHistory(canonicalKey: String) = withContext(Dispatchers.IO) {
        watchHistoryDao().deleteByKeySync(canonicalKey)
        val list = watchHistoryDao().getRecentSync(60)
        syncWatchedKeys(list)
        _recentFlow.value = list
    }

    suspend fun clearAllHistory() = withContext(Dispatchers.IO) {
        watchHistoryDao().clearAllSync()
        watchedKeys.clear()
        _recentFlow.value = emptyList()
    }

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `favorites` (
                        `canonicalKey` TEXT NOT NULL,
                        `displayTitle` TEXT NOT NULL,
                        `pic` TEXT NOT NULL,
                        `year` TEXT NOT NULL,
                        `area` TEXT NOT NULL,
                        `language` TEXT NOT NULL,
                        `genre` TEXT NOT NULL,
                        `rating` REAL NOT NULL,
                        `remarks` TEXT NOT NULL,
                        `categoryKey` TEXT NOT NULL,
                        `addedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`canonicalKey`)
                    )
                    """.trimIndent()
                )
            }
        }

        fun get(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "glint_tv.db"
                ).addMigrations(MIGRATION_1_2).fallbackToDestructiveMigration().build().also { INSTANCE = it }
            }
        }
    }
}

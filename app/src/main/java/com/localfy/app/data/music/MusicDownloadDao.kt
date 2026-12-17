package com.localfy.app.data.music

import androidx.room.*

/**
 * Online music downloads were removed (the catalogue service stopped serving audio). The table stays
 * in the schema so existing databases open without a migration; nothing reads or writes it anymore.
 * Songs that finished downloading are ordinary files in the music library.
 */
@Entity(tableName = "music_downloads")
data class MusicDownloadEntity(
    @PrimaryKey val id: String,
    val trackJson: String,
    val state: String = "queued",
    val downloadId: Long? = null,
    val localUri: String? = null,
    val error: String? = null,
    val quality: String? = null,
    val wifiOnly: Boolean = true,
    val createdAt: Long = System.currentTimeMillis(),
)

@Dao
interface MusicDownloadDao {
    @Query("SELECT * FROM music_downloads ORDER BY createdAt") suspend fun all(): List<MusicDownloadEntity>
}

val MUSIC_DOWNLOAD_MIGRATION_SQL = """CREATE TABLE IF NOT EXISTS `music_downloads` (`id` TEXT NOT NULL, `trackJson` TEXT NOT NULL, `state` TEXT NOT NULL, `downloadId` INTEGER, `localUri` TEXT, `error` TEXT, `quality` TEXT, `wifiOnly` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, PRIMARY KEY(`id`))"""

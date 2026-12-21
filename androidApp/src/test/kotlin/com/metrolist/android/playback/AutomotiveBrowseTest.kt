package com.metrolist.android.playback

import android.content.ContextWrapper
import android.content.res.Resources
import android.net.Uri
import android.util.LruCache
import androidx.compose.runtime.snapshots.Snapshot
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.session.MediaConstants
import androidx.room3.Room
import androidx.sqlite.driver.AndroidSQLiteDriver
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.annotation.DelicateCoilApi
import coil3.disk.DiskCache
import com.metrolist.android.R
import com.metrolist.android.constants.MediaSessionConstants
import com.metrolist.innertubex.InnerTube
import com.metrolist.shared.api.PlaylistPage
import com.metrolist.shared.api.YouTubeRepository
import com.metrolist.shared.db.MusicDatabase
import com.metrolist.shared.db.entities.AlbumArtistMap
import com.metrolist.shared.db.entities.AlbumEntity
import com.metrolist.shared.db.entities.ArtistEntity
import com.metrolist.shared.db.entities.CachedAudioEntity
import com.metrolist.shared.db.entities.Event
import com.metrolist.shared.db.entities.KIND_CACHE
import com.metrolist.shared.db.entities.KIND_DOWNLOAD
import com.metrolist.shared.db.entities.PlaylistEntity
import com.metrolist.shared.db.entities.PlaylistSongMap
import com.metrolist.shared.db.entities.SongAlbumMap
import com.metrolist.shared.db.entities.SongArtistMap
import com.metrolist.shared.db.entities.SongEntity
import com.metrolist.shared.db.entities.toSongItem
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.playback.MusicQueue
import com.metrolist.shared.playlist.removeSongsFromStoredPlaylist
import com.metrolist.shared.settings.AutomotivePinnedPlaylist
import com.metrolist.shared.settings.AutomotivePlaylistSource
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.settings.setAutomotivePinnedPlaylists
import com.metrolist.shared.state.SongLikeState
import com.metrolist.shared.utils.bucketedArtworkUrl
import com.russhwolf.settings.MapSettings
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okio.Path.Companion.toOkioPath
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class AutomotiveBrowseTest {
    private lateinit var database: MusicDatabase
    private lateinit var client: HttpClient
    private lateinit var repository: YouTubeRepository
    private lateinit var audio: File
    private val context by lazy {
        object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            @Suppress("DEPRECATION")
            private val labels =
                object : Resources(baseContext.assets, baseContext.resources.displayMetrics, baseContext.resources.configuration) {
                    override fun getString(id: Int): String = if (id == R.string.downloads) "Pobrane" else id.toString()
                }

            override fun getResources(): Resources = labels
        }
    }

    @Before
    fun setUp() =
        runBlocking {
            Settings.replaceSharedForTest(Settings(MapSettings()))
            SongLikeState.refreshFromSettings()
            Settings.shared.hidePodcasts = false
            database = Room.inMemoryDatabaseBuilder(context, MusicDatabase::class.java).setDriver(AndroidSQLiteDriver()).build()
            client =
                HttpClient(MockEngine { respond(browseResponse, headers = headersOf(HttpHeaders.ContentType, "application/json")) }) {
                    install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
                }
            repository = YouTubeRepository(InnerTube(client))
            val date = LocalDateTime(2026, 1, 1, 0, 0)
            val dao = database.dao()
            dao.insert(SongEntity("song", "Song", albumId = "album", inLibrary = date, liked = true, likedDate = date, isUploaded = true))
            dao.insert(SongEntity("episode", "Episode", isEpisode = true, inLibrary = date))
            dao.upsert(AlbumEntity("album", title = "Album", songCount = 1, duration = 100))
            dao.upsert(ArtistEntity("artist", "Artist"))
            dao.upsert(SongAlbumMap("song", "album", 0))
            dao.upsert(SongArtistMap("song", "artist", 0))
            dao.insert(Event(songId = "song", timestamp = date, playTime = 1000))
            dao.insert(PlaylistEntity("local", "main", isLocal = true))
            dao.insert(PlaylistSongMap(playlistId = "local", songId = "song"))
            dao.insert(PlaylistEntity("stored", "Remote", browseId = "VLPLremote", remoteSongCount = 1))
            Settings.shared.setAutomotivePinnedPlaylists(
                listOf(AutomotivePinnedPlaylist(AutomotivePlaylistSource.LOCAL, "stored", "Remote")),
            )
            audio = File.createTempFile("automotive", ".audio").apply { writeText("audio") }
            for (kind in listOf(KIND_CACHE, KIND_DOWNLOAD)) {
                dao.upsert(
                    CachedAudioEntity(
                        songId = kind,
                        title = kind,
                        artist = "Artist",
                        filePath = audio.path,
                        fileSize = audio.length(),
                        cachedAt = 0,
                        lastAccessedAt = 0,
                        cacheLocation = "INTERNAL",
                        kind = kind,
                    ),
                )
            }
        }

    @After
    fun tearDown() {
        Settings.shared.likedSongsJson = "[]"
        SongLikeState.refreshFromSettings()
        database.close()
        client.close()
        audio.delete()
        Settings.replaceSharedForTest(null)
    }

    private fun library() = AutomotiveMediaLibrary(context, database, { emptySet() }, repository, rootPlaylistsOnly = false)

    @Test
    fun playlistsAreListedAToZIgnoringCase() =
        runBlocking {
            val dao = database.dao()
            dao.insert(PlaylistEntity("p-zed", "zed"))
            dao.insert(PlaylistEntity("p-abc", "abc"))
            dao.insert(PlaylistEntity("p-bee", "Bee"))
            val titles =
                library()
                    .children(AutomotiveMediaIds.PLAYLISTS, 0, 100)
                    .map { it.mediaMetadata.title.toString() }
                    .filter { it in setOf("zed", "abc", "Bee") }
            assertEquals(listOf("abc", "Bee", "zed"), titles)
        }

    @Test
    fun likedMusicAndEpisodesForLaterAreHiddenFromCarPlaylists() =
        runBlocking {
            val dao = database.dao()
            dao.insert(PlaylistEntity("p-liked", "Liked Music", browseId = "LM"))
            dao.insert(PlaylistEntity("p-eps", "Episodes for Later", browseId = "SE"))
            dao.insert(PlaylistEntity("p-mine", "Madonna", browseId = "PLmine"))
            val titles =
                library()
                    .children(AutomotiveMediaIds.PLAYLISTS, 0, 100)
                    .map { it.mediaMetadata.title.toString() }
            assertEquals(listOf("Madonna"), titles.filter { it in setOf("Liked Music", "Episodes for Later", "Madonna") })
        }

    @Test
    fun playlistsFolderAsksTheCarForBigGridCovers() {
        val extras = AutomotiveMediaLibrary(context, database, { emptySet() }, repository).rootChildren().single().mediaMetadata.extras
        assertEquals(
            MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM,
            extras?.getInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE),
        )
    }

    @Test
    fun rootShowsOnlyThePlaylistsFolder() {
        val library = AutomotiveMediaLibrary(context, database, { emptySet() }, repository)
        assertEquals(listOf(AutomotiveMediaIds.PLAYLISTS), library.rootChildren(childLimit = Int.MAX_VALUE).map { it.mediaId })
        assertEquals(listOf(AutomotiveMediaIds.PLAYLISTS), library.rootChildren().map { it.mediaId })
        assertEquals(listOf(AutomotiveMediaIds.PLAYLISTS), library.rootChildren(browsableOnly = false).map { it.mediaId })
    }

    private val browseResponse =
        """
        {
          "contents":{"sectionListRenderer":{"contents":[
            {"musicShelfRenderer":{"title":{"runs":[{"text":"Tracks"}]},"contents":[
              {"musicResponsiveListItemRenderer":{"flexColumns":[{"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Remote song"}]}}}],"playlistItemData":{"videoId":"remote-song"}}},
              {"musicTwoRowItemRenderer":{"title":{"runs":[{"text":"Remote"}]},"navigationEndpoint":{"browseEndpoint":{"browseId":"VLPLremote","browseEndpointContextSupportedConfigs":{"browseEndpointContextMusicConfig":{"pageType":"MUSIC_PAGE_TYPE_PLAYLIST"}}}}}}
            ]}}
          ]}}
        }
        """.trimIndent()
}

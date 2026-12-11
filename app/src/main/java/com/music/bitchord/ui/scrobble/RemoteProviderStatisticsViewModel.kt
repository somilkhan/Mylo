package com.music.bitchord.ui.scrobble

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.music.bitchord.data.scrobbling.LastFM
import com.music.bitchord.data.scrobbling.LastFmActivityBucket
import com.music.bitchord.data.scrobbling.ListenBrainzManager
import com.music.bitchord.data.scrobbling.LibreFM
import com.music.bitchord.data.settings.AppSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal enum class StatsProvider(val label: String) {
    MYLO_LOCAL("Mylo listening history"), LAST_FM("Last.fm"), LISTEN_BRAINZ("ListenBrainz"), LIBRE_FM("Libre.fm"),
}

internal data class RemoteProviderStatsUiState(
    val provider: StatsProvider = StatsProvider.LIBRE_FM,
    val connected: Boolean = false,
    val username: String = "",
    val loading: Boolean = false,
    val failed: Boolean = false,
    val profile: LastFM.UserStats? = null,
    val recent: List<LastFM.RecentTrack> = emptyList(),
    val topArtists: List<LastFM.RankedArtist> = emptyList(),
    val topTracks: List<LastFM.RankedTrack> = emptyList(),
    val topAlbums: List<LastFM.RankedAlbum> = emptyList(),
    val activity: List<LastFmActivityBucket> = emptyList(),
    val error: String? = null,
)

/** Remote API data only; deliberately does not read Mylo's local play history. */
internal class RemoteProviderStatisticsViewModel : ViewModel() {
    private val _state = MutableStateFlow(RemoteProviderStatsUiState())
    val state = _state.asStateFlow()
    private var job: Job? = null
    private var generation = 0L
    private var validatedToken: String? = null
    private var validatedUsername: String? = null

    fun load(provider: StatsProvider, period: com.music.bitchord.data.scrobbling.LastFmStatsPeriod) {
        if (provider == StatsProvider.LAST_FM || provider == StatsProvider.MYLO_LOCAL) return
        generation += 1
        val request = generation
        job?.cancel()
        job = null

        val username = when (provider) {
            StatsProvider.MYLO_LOCAL -> ""
            StatsProvider.LIBRE_FM -> AppSettings.libreFmUsername.value.trim()
            StatsProvider.LISTEN_BRAINZ -> ""
            StatsProvider.LAST_FM -> ""
        }
        val hasCredentials = when (provider) {
            StatsProvider.MYLO_LOCAL -> false
            StatsProvider.LIBRE_FM -> AppSettings.libreFmEnabled.value && username.isNotBlank() && AppSettings.libreFmSessionKey.value.isNotBlank()
            StatsProvider.LISTEN_BRAINZ -> AppSettings.listenBrainzEnabled.value && AppSettings.listenBrainzToken.value.isNotBlank()
            StatsProvider.LAST_FM -> false
        }
        if (!hasCredentials) {
            _state.value = RemoteProviderStatsUiState(provider = provider)
            return
        }
        _state.value = RemoteProviderStatsUiState(provider = provider, connected = true, username = username, loading = true)
        job = viewModelScope.launch {
            try {
                val result = when (provider) {
                    StatsProvider.MYLO_LOCAL -> return@launch
                    StatsProvider.LIBRE_FM -> loadLibre(username, period)
                    StatsProvider.LISTEN_BRAINZ -> loadListenBrainz(AppSettings.listenBrainzToken.value, period) { partial ->
                        if (request == generation) _state.value = partial.copy(provider = provider, connected = true, loading = true)
                    }
                    StatsProvider.LAST_FM -> return@launch
                }
                if (request == generation) _state.value = result.copy(provider = provider, connected = true, loading = false)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (request == generation) _state.value = RemoteProviderStatsUiState(
                    provider = provider,
                    connected = true,
                    username = if (provider == StatsProvider.LIBRE_FM) username else _state.value.username,
                    failed = true,
                    error = error.message,
                )
            }
        }
    }

    fun cancel() {
        generation += 1
        job?.cancel()
        job = null
    }

    private suspend fun loadLibre(username: String, period: com.music.bitchord.data.scrobbling.LastFmStatsPeriod): RemoteProviderStatsUiState {
        val periodArg = period.apiValue
        val errors = mutableListOf<String>()
        val profile = capture("Profile totals", errors) { LibreFM.getUserStats(username).getOrThrow() }
        val artists = capture("Top artists", errors) {
            LibreFM.getTopArtistsChart(username, periodArg, 25).getOrThrow().items
        }.orEmpty()
        val tracks = capture("Top tracks", errors) {
            LibreFM.getTopTracksChart(username, periodArg, 25).getOrThrow().items
        }.orEmpty()
        val recent = capture("Recent listens", errors) {
            LibreFM.getRecentTracks(username, limit = 50, page = 1).getOrThrow().items
        }.orEmpty()
        val hasData = profile != null || artists.isNotEmpty() || tracks.isNotEmpty() || recent.isNotEmpty()
        return RemoteProviderStatsUiState(
            provider = StatsProvider.LIBRE_FM,
            connected = true,
            username = username,
            failed = !hasData && errors.isNotEmpty(),
            profile = profile,
            recent = recent,
            topArtists = artists,
            topTracks = tracks,
            error = errors.takeIf { it.isNotEmpty() }?.joinToString("\n"),
        )
    }

    private suspend fun loadListenBrainz(
        token: String,
        period: com.music.bitchord.data.scrobbling.LastFmStatsPeriod,
        onProgress: (RemoteProviderStatsUiState) -> Unit,
    ): RemoteProviderStatsUiState {
        val account = if (validatedToken == token) validatedUsername else null
        val username = account ?: ListenBrainzManager.validateToken(token).required().also {
            validatedToken = token
            validatedUsername = it
        }
        val range = when (period) {
            com.music.bitchord.data.scrobbling.LastFmStatsPeriod.WEEK -> "week"
            com.music.bitchord.data.scrobbling.LastFmStatsPeriod.MONTH -> "month"
            com.music.bitchord.data.scrobbling.LastFmStatsPeriod.QUARTER -> "quarter"
            com.music.bitchord.data.scrobbling.LastFmStatsPeriod.HALF_YEAR -> "half_year"
            com.music.bitchord.data.scrobbling.LastFmStatsPeriod.YEAR -> "year"
            com.music.bitchord.data.scrobbling.LastFmStatsPeriod.OVERALL -> "all_time"
        }
        val errors = mutableListOf<String>()
        var listens = emptyList<com.music.bitchord.data.scrobbling.ListenBrainzListen>()
        var artists = emptyList<com.music.bitchord.data.scrobbling.ListenBrainzArtistStat>()
        var recordings = emptyList<com.music.bitchord.data.scrobbling.ListenBrainzNamedStat>()
        var releases = emptyList<com.music.bitchord.data.scrobbling.ListenBrainzNamedStat>()
        var activity = emptyList<com.music.bitchord.data.scrobbling.ListenBrainzListeningActivity>()
        fun partial() = RemoteProviderStatsUiState(
            provider = StatsProvider.LISTEN_BRAINZ,
            connected = true,
            username = username,
            recent = listens.mapNotNull { listen ->
                val at = listen.listenedAt?.div(1_000L) ?: return@mapNotNull null
                LastFM.RecentTrack(listen.track, listen.artist, listenBrainzCoverArt(listen.releaseMbid), at, album = listen.release)
            },
            topArtists = artists.map { LastFM.RankedArtist(it.name, it.listenCount, null) },
            topTracks = recordings.map { LastFM.RankedTrack(it.name, it.artistName.orEmpty(), it.listenCount, null) },
            topAlbums = releases.map { LastFM.RankedAlbum(it.name, it.artistName.orEmpty(), it.listenCount, listenBrainzCoverArt(it.mbid)) },
            activity = activity.map { LastFmActivityBucket(it.fromTs, it.toTs, it.listenCount) },
            error = errors.takeIf { it.isNotEmpty() }?.joinToString("\n"),
        )
        listens = capture("Recent listens", errors) {
            ListenBrainzManager.getRecentListens(username, count = 50).required()
        }.orEmpty()
        onProgress(partial())
        activity = capture("Listening activity", errors) {
            ListenBrainzManager.getListeningActivity(username, count = 25, range = range).required()
        }.orEmpty()
        onProgress(partial())
        artists = capture("Top artists", errors) {
            ListenBrainzManager.getArtists(username, count = 25, range = range).required()
        }.orEmpty()
        onProgress(partial())
        recordings = capture("Top tracks", errors) {
            ListenBrainzManager.getRecordings(username, count = 25, range = range).required()
        }.orEmpty()
        onProgress(partial())
        releases = capture("Top releases", errors) {
            ListenBrainzManager.getReleases(username, count = 25, range = range).required()
        }.orEmpty()
        onProgress(partial())
        val hasData = listens.isNotEmpty() || artists.isNotEmpty() || recordings.isNotEmpty() || releases.isNotEmpty() || activity.isNotEmpty()
        return RemoteProviderStatsUiState(
            provider = StatsProvider.LISTEN_BRAINZ,
            connected = true,
            username = username,
            failed = !hasData && errors.isNotEmpty(),
            recent = listens.mapNotNull { listen ->
                val at = listen.listenedAt?.div(1_000L) ?: return@mapNotNull null
                LastFM.RecentTrack(listen.track, listen.artist, listenBrainzCoverArt(listen.releaseMbid), at, album = listen.release)
            },
            topArtists = artists.map { LastFM.RankedArtist(it.name, it.listenCount, null) },
            topTracks = recordings.map { LastFM.RankedTrack(it.name, it.artistName.orEmpty(), it.listenCount, null) },
            topAlbums = releases.map { LastFM.RankedAlbum(it.name, it.artistName.orEmpty(), it.listenCount, listenBrainzCoverArt(it.mbid)) },
            activity = activity.map { LastFmActivityBucket(it.fromTs, it.toTs, it.listenCount) },
            error = errors.takeIf { it.isNotEmpty() }?.joinToString("\n"),
        )
    }

    private suspend fun <T> capture(label: String, errors: MutableList<String>, block: suspend () -> T): T? =
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            errors += "$label: ${error.message ?: "request failed"}"
            null
        }

    private fun <T> com.music.bitchord.data.scrobbling.ListenBrainzResult<T>.required(): T {
        val response = this
        return response.value?.takeIf { response.isSuccess }
            ?: throw IllegalStateException(response.error ?: "ListenBrainz request failed (${response.statusCode ?: "network"})")
    }
}

/** Cover Art Archive redirects a release MBID to its front cover when one exists. */
private fun listenBrainzCoverArt(releaseMbid: String?): String? = releaseMbid
    ?.takeIf(String::isNotBlank)
    ?.let { "https://coverartarchive.org/release/$it/front-250" }

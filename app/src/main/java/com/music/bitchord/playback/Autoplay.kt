package com.music.bitchord.playback

import com.music.bitchord.data.RatingTarget
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.listentogether.ListenTogether
import com.music.bitchord.data.model.QueueTier
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.sources.SourceKind
import com.music.bitchord.data.sources.SourceRegistry
import com.music.bitchord.data.spotify.SpotifyWebApi
import com.music.bitchord.data.stats.ListeningStats
import com.music.bitchord.data.stats.ReplayPeriod
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import com.music.bitchord.playback.QueueCoordinator.asQueueEntry
import kotlinx.coroutines.CancellationException

/** Most AutoPlay-suggested tracks kept queued ahead of the current one at once. */
const val MAX_QUEUED_AUTOPLAY = 10

/**
 * Whether AutoPlay is on for the music this device is playing.
 *
 * In a party it is the party's setting and not this phone's: AutoPlay is shared
 * there, so one member's preference cannot be what decides. [localPreference] is
 * `AppSettings.autoplay` and applies everywhere else.
 *
 * Shared by the playback service and by every surface that draws the toggle,
 * because they went their own ways once and the result was a button that lied:
 * the player read the local preference while the service obeyed the party's, so
 * a listener could sit under "AutoPlay on" getting no suggestions at all, press
 * it, and watch the label stay exactly as it was.
 */
fun autoplayEnabledFor(party: ListenTogether.State, localPreference: Boolean): Boolean =
    if (party.inParty) party.playback.autoplayEnabled else localPreference

/**
 * The one device in a party that tops the queue up, or null if there is none.
 *
 * Everybody runs this over the same membership and gets the same answer, which
 * is what stops five phones appending five different sets of suggestions to one
 * queue. The host supplies while it is connected; otherwise the lowest member id
 * takes over, chosen for being stable rather than for meaning anything.
 *
 * Except in a party locked to its host, where there is no stand-in. The server
 * refuses a `queueAdd` from a listener outright — `host_only`, whatever the
 * listener believes it is doing — so electing one produced a control that was
 * always refused, an error on that listener's phone and suggestions for nobody.
 * Returning null instead lets AutoPlay wait for the host, which is what the
 * party's own policy already says should happen.
 */
fun autoplaySupplierId(party: ListenTogether.State): String? {
    if (!party.inParty) return null
    val host = party.members.firstOrNull { it.isHost && it.connected }?.memberId
    if (party.hostOnlyControl) return host
    return host ?: party.members.asSequence()
        .filter { it.connected }
        .minByOrNull { it.memberId }
        ?.memberId
}

/**
 * Whether AutoPlay should forget its last seed and try the current track again.
 *
 * A completed load normally leaves its seed behind to de-duplicate the several
 * player callbacks caused by one queue edit. If that edit leaves the current
 * track with nothing after it, however, the seed is no longer useful: keeping
 * it would make an enabled AutoPlay queue stay empty forever. The same goes
 * for an edit that shrinks AutoPlay's tail ([autoplayAhead] now, against
 * [autoplayAheadBefore] at the previous edit).
 */
fun autoplayQueueNeedsRefresh(
    enabled: Boolean,
    repeatAll: Boolean,
    currentIndex: Int,
    itemCount: Int,
    loadInProgress: Boolean,
    autoplayAhead: Int = 0,
    autoplayAheadBefore: Int = 0,
): Boolean = enabled &&
    !repeatAll &&
    !loadInProgress &&
    currentIndex >= 0 &&
    (currentIndex == itemCount - 1 ||
        // Removing some of AutoPlay's tracks leaves a tail that is shorter but
        // not empty; that needs topping up too.
        (autoplayAhead < autoplayAheadBefore && autoplayAhead < MAX_QUEUED_AUTOPLAY))

/**
 * Finds the YouTube id that should seed AutoPlay for a song.
 *
 * Spotify rows and source-backed rows do not carry YouTube ids, so they are
 * matched on YouTube before the radio request. The same resolution path rates
 * such a row through the recording behind it, so the radio and the heart
 * always agree on which YouTube recording the row names.
 */
suspend fun youtubeSeedFor(song: Song): String? =
    youtubeSeedFor(song) { RatingTarget.resolve(it) }

/** [youtubeSeedFor], with the row resolution supplied so the radio seed can be tested. */
internal suspend fun youtubeSeedFor(
    song: Song,
    resolve: suspend (Song) -> String?,
): String? {
    if (!RatingTarget.isRowId(song.videoId)) return song.videoId
    return resolve(song)
}

/**
 * Loads, de-duplicates and resolves one AutoPlay batch. The playback service is
 * the only caller for the AutoPlay toggle; the player UI's explicit radio start
 * uses this same helper for its initial station batch.
 */
suspend fun loadAutoplayTracks(
    existing: List<Song>,
    seedSong: Song,
    limit: Int = MAX_QUEUED_AUTOPLAY,
): Result<List<Song>> {
    // JioSaavn is an optional, explicitly enabled source. When it is active,
    // build the radio from its own catalogue so the returned rows carry real
    // JioSaavn source keys and can be streamed without resolving through YT Music.
    val jioSaavn = SourceRegistry.active().firstOrNull { it.kind == SourceKind.JIOSAAVN }
    if (jioSaavn != null) {
        val seedQuery = seedSong.artist.trim().ifBlank { seedSong.title.trim() }
        if (seedQuery.isBlank()) return Result.success(emptyList())
        return runCatching {
            hybridSpotifyJioSaavnRadio(
                existing = existing,
                seedSong = seedSong,
                jioSaavn = jioSaavn,
                limit = limit,
            )
        }.map { related ->
            // If Spotify's anonymous catalogue is temporarily unavailable, keep
            // AutoPlay useful with the existing JioSaavn artist-search fallback.
            val fallback = if (related.isEmpty()) {
                jioSaavn.search(seedQuery, (limit * 3).coerceAtLeast(20), false, null)
            } else related
            buildAutoplayQueue(existing, seedSong, fallback, limit, preserveSeedSource = false)
        }
    }

    return loadAutoplayTracks(
        existing = existing,
        seedSong = seedSong,
        limit = limit,
        radio = { YtMusicRepository.radio(it) },
        resolve = { RatingTarget.resolve(it) },
    )
}


/**
 * Spotify catalogue discovery + on-device listening taste + JioSaavn playback.
 * Spotify is queried with its anonymous catalogue identity; no Spotify account
 * or private `/me` data is required. ListeningStats never leaves the device.
 */
private suspend fun hybridSpotifyJioSaavnRadio(
    existing: List<Song>,
    seedSong: Song,
    jioSaavn: com.music.bitchord.data.sources.MusicSource,
    limit: Int,
): List<Song> = coroutineScope {
    val history = runCatching { ListeningStats.summary(ReplayPeriod.ALL_TIME) }.getOrNull()
    val favouriteArtists = history?.artists.orEmpty()
        .sortedByDescending { it.ms }
        .take(5)
        .map { it.title }
    val seedArtist = seedSong.artist.trim()
    val queries = buildList {
        add(seedArtist.ifBlank { seedSong.title })
        add("${seedSong.title} ${seedSong.artist}".trim())
        favouriteArtists.take(2).forEach { add(it) }
    }.filter(String::isNotBlank).distinct().take(4)

    // Search Spotify's public catalogue, not the signed-in listener endpoints.
    val spotifyRows = queries.mapIndexed { index, query ->
        async {
            runCatching { SpotifyWebApi.searchTracks(query, 8) }
                .getOrDefault(emptyList())
                .mapIndexed { rank, track -> Triple(track, index, rank) }
        }
    }.awaitAll().flatten()

    // Keep the best/earliest appearances and avoid asking Saavn for duplicates.
    val spotifyCandidates = spotifyRows
        .distinctBy { it.first.id }
        .take((limit * 2).coerceIn(8, 20))
    if (spotifyCandidates.isEmpty()) return@coroutineScope emptyList()

    val saavnGate = Semaphore(4)
    val playable = spotifyCandidates.map { (track, queryIndex, rank) ->
        async {
            val query = "${track.title} ${track.artist}".trim()
            val matches = saavnGate.withPermit {
                runCatching { jioSaavn.search(query, 5, false, null) }
                    .getOrDefault(emptyList())
            }
            val match = matches.maxByOrNull { candidate ->
                val title = nameSimilarity(track.title, candidate.title)
                val artist = nameSimilarity(track.artist, candidate.artist)
                title * 0.65 + artist * 0.35
            }
            match?.let { candidate ->
                val seedAffinity = nameSimilarity(seedArtist, candidate.artist)
                val tasteAffinity = favouriteArtists.maxOfOrNull {
                    nameSimilarity(it, candidate.artist)
                } ?: 0.0
                // 40% seed similarity, 40% local taste, 20% discovery.
                // Discovery is deterministic catalogue variety, not a claim
                // that Spotify exposes its proprietary recommendation score.
                val discovery = (1.0 - (queryIndex * 0.12 + rank * 0.025)).coerceIn(0.0, 1.0)
                val score = seedAffinity * 0.40 + tasteAffinity * 0.40 + discovery * 0.20
                candidate to score
            }
        }
    }.awaitAll().filterNotNull()

    val alreadyQueued = existing.map { it.videoId }.toSet()
    playable.distinctBy { it.first.videoId }
        .filterNot { it.first.videoId in alreadyQueued }
        .sortedByDescending { it.second }
        .take(limit)
        .map { it.first }
}

/** Conservative token overlap; deliberately avoids external ML or Spotify audio analysis. */
private fun nameSimilarity(left: String, right: String): Double {
    fun tokens(value: String) = value.lowercase()
        .replace(Regex("[^\\p{L}\\p{N} ]"), " ")
        .split(Regex("\\s+"))
        .filter { it.length > 1 }
        .toSet()
    val a = tokens(left)
    val b = tokens(right)
    if (a.isEmpty() || b.isEmpty()) return 0.0
    return a.intersect(b).size.toDouble() / a.union(b).size.toDouble()
}

/** [loadAutoplayTracks], with the catalogue calls supplied so the radio boundary can be tested. */
internal suspend fun loadAutoplayTracks(
    existing: List<Song>,
    seedSong: Song,
    limit: Int,
    radio: suspend (String) -> Result<List<Song>>,
    resolve: suspend (Song) -> String?,
): Result<List<Song>> {
    // One algorithm, whichever catalogue the listener browses: YouTube
    // Music's radio, seeded from the song that is playing. A Spotify track is
    // matched to something YouTube carries first, so a row that came from
    // Spotify still starts a station that knows what to play next.
    //
    // The seed song is unchanged — a Spotify-provider session still continues
    // from the song that is playing — and the queue-entry mapping below is
    // shared, so the batch lands in the queue looking exactly like any other.
    val seed = youtubeSeedFor(seedSong, resolve) ?: return Result.success(emptyList())
    val related = radio(seed).getOrElse { return Result.failure(it) }
    // Blocked songs go before the limit is applied, so a blocked pick can't
    // empty a batch that had other candidates.
    return Result.success(buildAutoplayQueue(existing, seedSong, related, limit, preserveSeedSource = true))
}

/** Applies the same queue rules to candidates from either recommendation catalogue. */
private fun buildAutoplayQueue(
    existing: List<Song>,
    seedSong: Song,
    related: List<Song>,
    limit: Int,
    preserveSeedSource: Boolean,
): List<Song> {
    val extra = QueueBuilder.extend(
        existing,
        related.filterNot(com.music.bitchord.data.settings.AppSettings::isSongBlocked),
        limit,
    )
    return extra.map { candidate ->
        val queued = if (preserveSeedSource) {
            candidate.copy(
                radioName = seedSong.radioName,
                playbackSource = seedSong.playbackSource,
                playbackSourceType = seedSong.playbackSourceType,
                playbackSourceId = seedSong.playbackSourceId,
            )
        } else {
            // JioSaavn candidates already carry their own encoded source keys.
            candidate.copy(radioName = seedSong.radioName)
        }
        queued.asQueueEntry(QueueTier.AUTOPLAY)
    }
}

package com.music.bitchord.playback

import com.music.bitchord.data.RatingTarget
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.listentogether.ListenTogether
import com.music.bitchord.data.model.QueueTier
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.durationMillis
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
    // When JioSaavn is enabled it remains the playback source, but discovery
    // should use the recommendation engine that actually understands the seed.
    // YouTube Music radio is tried first; Spotify catalogue search supplements
    // it, and JioSaavn search is the last-resort fallback.
    val jioSaavn = SourceRegistry.active().firstOrNull { it.kind == SourceKind.JIOSAAVN }
    if (jioSaavn != null) {
        val seedQuery = "${seedSong.title} ${seedSong.artist}".trim()
        if (seedQuery.isBlank()) return Result.success(emptyList())
        return runCatching {
            hybridRecommendationRadio(
                existing = existing,
                seedSong = seedSong,
                jioSaavn = jioSaavn,
                limit = limit,
            )
        }.map { related ->
            val fallback = if (related.isEmpty()) {
                // Prefer a title+artist query; artist-only search was returning
                // unrelated catalogue entries and filling the queue with repeats.
                val byTrack = jioSaavn.search(seedQuery, (limit * 2).coerceAtLeast(12), false, null)
                if (byTrack.isNotEmpty()) byTrack
                else jioSaavn.search(seedSong.artist.trim(), (limit * 2).coerceAtLeast(12), false, null)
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


/** A catalogue candidate before it is matched to a playable JioSaavn row. */
private data class DiscoveryTrack(
    val title: String,
    val artist: String,
    val durationMs: Long,
    val priority: Double,
    val identity: String,
)

/**
 * Recommendation-first discovery, with JioSaavn used only for playback.
 * YouTube Music's radio is the primary source because it returns tracks related
 * to the actual seed. Spotify's public catalogue search supplements it; local
 * listening history is used only as a light ranking signal on-device.
 */
private suspend fun hybridRecommendationRadio(
    existing: List<Song>,
    seedSong: Song,
    jioSaavn: com.music.bitchord.data.sources.MusicSource,
    limit: Int,
): List<Song> = coroutineScope {
    val history = runCatching { ListeningStats.summary(ReplayPeriod.ALL_TIME) }.getOrNull()
    val favouriteArtists = history?.artists.orEmpty()
        .sortedByDescending { it.ms }
        .take(8)
        .map { it.title }

    // YT Music radio can work even when the listener is not signed in. A
    // JioSaavn/Spotify seed is first resolved to its YouTube recording.
    val ytCandidates = runCatching {
        val ytSeed = youtubeSeedFor(seedSong)
        if (ytSeed == null) emptyList() else YtMusicRepository.radio(ytSeed).getOrNull().orEmpty()
    }.getOrDefault(emptyList())

    // Spotify is a supplement, not the main recommendation engine. Search by
    // the current track and a small number of locally favoured artists.
    val queries = buildList {
        add("${seedSong.title} ${seedSong.artist}".trim())
        favouriteArtists.take(2).forEach { add(it) }
    }.filter(String::isNotBlank).distinct().take(3)
    val spotifyRows = queries.mapIndexed { queryIndex, query ->
        async {
            runCatching { SpotifyWebApi.searchTracks(query, 6) }
                .getOrDefault(emptyList())
                .mapIndexed { rank, track ->
                    DiscoveryTrack(
                        title = track.title,
                        artist = track.artist,
                        durationMs = track.durationMs.toLong(),
                        priority = 0.72 - queryIndex * 0.08 - rank * 0.012,
                        identity = "sp:${track.id}",
                    )
                }
        }
    }.awaitAll().flatten()

    val ytRows = ytCandidates.mapIndexed { index, track ->
        DiscoveryTrack(
            title = track.title,
            artist = track.artist,
            durationMs = track.durationMillis(),
            priority = 1.0 - index * 0.006,
            identity = "yt:${track.videoId}",
        )
    }

    // Keep YouTube's radio order ahead of Spotify additions. Collapse duplicate
    // catalogue rows before issuing JioSaavn requests.
    val discoveries = (ytRows + spotifyRows)
        .distinctBy { discoveryKey(it.title, it.artist) }
        .take((limit * 3).coerceIn(18, 36))
    if (discoveries.isEmpty()) return@coroutineScope emptyList()

    val saavnGate = Semaphore(3)
    val matched = discoveries.map { discovery ->
        async {
            val matches = saavnGate.withPermit {
                runCatching {
                    jioSaavn.search("${discovery.title} ${discovery.artist}".trim(), 8, false, null)
                }.getOrDefault(emptyList())
            }
            val best = matches.mapNotNull { candidate ->
                val score = saavnMatchScore(discovery, candidate)
                // Reject weak title/artist matches instead of selecting the
                // first vaguely related result returned by the search API.
                if (score < 0.58) null else candidate to score
            }.maxByOrNull { it.second }
            best?.let { (song, matchScore) ->
                val taste = favouriteArtists.maxOfOrNull { nameSimilarity(it, song.artist) } ?: 0.0
                song to (matchScore * 0.78 + discovery.priority * 0.17 + taste * 0.05)
            }
        }
    }.awaitAll().filterNotNull()

    // QueueBuilder compares recording identity across different provider IDs,
    // so clean/explicit edits and alternate upload IDs do not appear twice.
    val sorted = matched.sortedByDescending { it.second }.map { it.first }
    QueueBuilder.extend(existing, sorted, limit)
}

private fun discoveryKey(title: String, artist: String): String =
    "${normaliseMusicText(title)}|${normaliseMusicText(artist)}"

private fun normaliseMusicText(value: String): String = value.lowercase()
    .replace(Regex("\\([^)]*\\)"), " ")
    .replace(Regex("[^\\p{L}\\p{N} ]"), " ")
    .replace(Regex("\\s+"), " ")
    .trim()

/** Conservative JioSaavn matcher: title is mandatory, artist strongly preferred. */
private fun saavnMatchScore(target: DiscoveryTrack, candidate: Song): Double {
    val title = nameSimilarity(target.title, candidate.title)
    val artist = nameSimilarity(target.artist, candidate.artist)
    val wantedDuration = target.durationMs
    val gotDuration = candidate.durationMillis()
    val duration = if (wantedDuration <= 0L || gotDuration <= 0L) 0.5 else {
        val delta = kotlin.math.abs(wantedDuration - gotDuration)
        when {
            delta <= 8_000L -> 1.0
            delta <= 20_000L -> 0.75
            delta <= 40_000L -> 0.45
            else -> 0.0
        }
    }
    val titleNorm = normaliseMusicText(target.title)
    val candidateNorm = normaliseMusicText(candidate.title)
    val shorterTitle = minOf(titleNorm.length, candidateNorm.length)
    val longerTitle = maxOf(titleNorm.length, candidateNorm.length)
    val titleStrong = shorterTitle >= 4 && longerTitle > 0 &&
        (titleNorm == candidateNorm ||
            (titleNorm.contains(candidateNorm) || candidateNorm.contains(titleNorm)) &&
            shorterTitle.toDouble() / longerTitle >= 0.72)
    val credible = (title >= 0.35 && artist >= 0.30) ||
        (titleStrong && artist >= 0.20) ||
        (artist >= 0.75 && duration >= 0.80 && title >= 0.15)
    if (!credible) return -1.0
    val score = title * 0.62 + artist * 0.28 + duration * 0.10
    return if (titleStrong && artist >= 0.20) maxOf(score, 0.72) else score
}

/** Token overlap used for ranking; no external service or ML model is involved. */
private fun nameSimilarity(left: String, right: String): Double {
    val a = normaliseMusicText(left).split(" ").filter { it.length > 1 }.toSet()
    val b = normaliseMusicText(right).split(" ").filter { it.length > 1 }.toSet()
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

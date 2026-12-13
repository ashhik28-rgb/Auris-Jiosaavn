# Hybrid AutoPlay: YouTube Music + Spotify discovery, JioSaavn playback

When JioSaavn is enabled, AutoPlay uses this order:

1. YouTube Music radio seeded from the currently playing recording. Source-backed rows are resolved to a YouTube Music recording first.
2. Spotify public catalogue search supplements the radio when available. Spotify sign-in is not required for catalogue search.
3. JioSaavn title-and-artist search is used as a last-resort fallback if both recommendation sources return no playable matches.

All queued tracks are matched to JioSaavn before playback. Matching checks title, artist and duration and rejects weak matches. The existing QueueBuilder removes duplicate recordings across provider IDs and respects blocked songs and per-artist limits. Local listening statistics are read on-device and used only as a small ranking signal; no private Spotify listener data is accessed.

YouTube Music recommendations depend on Innertube availability and may be unavailable on some networks or in some regions. In that case Spotify catalogue search and then JioSaavn search remain as fallbacks.

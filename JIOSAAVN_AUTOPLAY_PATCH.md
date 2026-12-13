# JioSaavn AutoPlay patch (Auris 3.3)

This patch changes Android AutoPlay routing in `app/src/main/java/com/music/bitchord/playback/Autoplay.kt`.

- When an enabled JioSaavn source is present, AutoPlay searches that source using the playing track's artist (falling back to title).
- Recommendations remain JioSaavn source-backed rows, retaining their own `src:` track keys so playback can resolve the correct JioSaavn IDs.
- Existing blocked-track filtering, queue de-duplication, queue limits, and AutoPlay queue-tier behavior are retained.
- When JioSaavn is not enabled, the existing YouTube Music radio path remains unchanged.

Important limitation: this uses JioSaavn catalogue search seeded by the artist, not a dedicated personalized/similar-track recommendation endpoint. It is intended to avoid the YouTube Music radio dependency, but its recommendations may be broader than true radio.

Build verification: the local compile could not run because Gradle 8.11.1 was not cached and this environment could not reach `services.gradle.org`. The patch is therefore source-edited but not yet build-verified.

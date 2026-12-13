# Hybrid Spotify discovery + JioSaavn playback

This build changes Android AutoPlay when an enabled JioSaavn source is present.

- Spotify's anonymous catalogue search supplies discovery candidates. No Spotify
  account sign-in is needed, and no private `/me` endpoints are called.
- Auris `ListeningStats` supplies on-device listening taste. That history stays
  on the device and is not uploaded by this feature.
- Candidate tracks are searched and matched in JioSaavn; only JioSaavn-backed
  song rows are put into the AutoPlay queue, preserving playable source IDs.
- Ranking uses a deterministic 40% current-artist affinity, 40% local listening
  taste and 20% Spotify search-order discovery heuristic. It is not Spotify's
  proprietary recommendation algorithm or audio-similarity model.
- If Spotify catalogue search returns no usable candidates, AutoPlay falls back
  to the existing JioSaavn artist search.

The Spotify public catalogue can change or rate-limit anonymous access. In that
case the fallback is intended to keep playback working, although suggestions
will be less varied. The local build environment used for this patch could not
reach services.gradle.org, so a successful Android compile has not yet been
verified here; run the existing GitHub Actions build before installing.

## Applying to an existing GitHub repository

Copy the contents of this source folder over the existing repository, allowing
source files to be replaced. This package intentionally omits `.github/` so the
working Actions workflow already fixed in the repository is not overwritten.
Commit and push, then run the same successful workflow you used for the prior
JioSaavn AutoPlay APK.

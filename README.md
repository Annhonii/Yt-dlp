# Dhaara

Lightweight Android video downloader (Kotlin, Jetpack Compose, Material 3).

- YouTube videos and playlists (via [NewPipeExtractor](https://github.com/TeamNewPipe/NewPipeExtractor)), plus direct file links
- Up to 4K, or audio only (M4A)
- 4 connections per file, 2 files at a time
- Crash-safe resume: progress is saved only after data reaches disk, and a partial file is never overwritten
- Expired YouTube links are renewed and the download continues
- Merges video and audio with Android's MediaMuxer (no ffmpeg, no Python)

Files are saved in `Download/Dhaara`.

## Get the APK
Open the **Actions** tab, pick the latest **Build APK** run and download `Dhaara-apk`.

The APK is signed with a temporary debug key that differs between CI runs. Before relying on updates,
add your own signing key: installing a build with a different key needs an uninstall,
which removes unfinished downloads.

## Notes
Download only content you have the right to download. YouTube changes often; if fetching breaks,
update the NewPipeExtractor version in `app/build.gradle.kts`.

## License
GPL-3.0, as required by NewPipeExtractor.

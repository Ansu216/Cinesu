# Yomisu (working name)

A manga, manhwa and manhua reader for Android, built from the Anisu codebase: same dark glass design,
same bottom bar, same hero banner and shelves. Animations are switched off for now.

- **Series information:** AniList (GraphQL). Adult-flagged and Hentai-tagged titles are filtered out everywhere.
- **Chapters and pages:** MangaDex public API (safe and suggestive content ratings only).
- **Reader:** vertical scroll, paged left-to-right, paged right-to-left. Tap to show or hide the bars.
- **My Space:** series saved on this device, plus your AniList manga lists when signed in.
- **Progress:** read marks and last page are kept on the device; finished chapters sync to AniList when signed in.

## Build

Needs JDK 17+, the Android SDK (API 35) and network access for Gradle.

```
./gradlew assembleDebug
```

AniList sign-in is optional. To enable it, create a client at https://anilist.co/settings/developer with the
redirect URL `ansumanga://anilist-auth`, then set `ANILIST_CLIENT_ID` in `gradle.properties`
(or pass `-PANILIST_CLIENT_ID=...`). Use your own client: the Anisu client uses a different redirect.

## Rename

The name lives in `app/src/main/res/values/strings.xml` (`app_name`). The package id is `com.ansu.manga`;
change it before your first release, it cannot change afterwards.

## Not done yet

Animations, a downloads system, a MangaDex-independent source/extension system, page zoom, a
chapter-update schedule. The code has not been compiled in the environment it was written in.

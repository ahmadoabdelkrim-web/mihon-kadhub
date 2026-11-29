# KadrHub for Mihon

Arabic source extension for [KadrHub](https://kadrhub.com/).

## Features

- Browse the KadrHub library.
- View the latest chapter feed.
- Search for titles (uses the site's search routes, with a limited library fallback).
- Load series details and chapter lists.
- Read chapter pages as image pages.

## Build

This repository uses the current Keiyoushi extension build system.

1. Open the **Actions** tab.
2. Select **Build KadrHub extension**.
3. Select **Run workflow** on the `main` branch.
4. When the run succeeds, download the `kadrhub-mihon-extension` artifact.

The workflow checks out the Keiyoushi build system and builds this source as an Arabic extension.

## Development status

- Release APK build passed on 2026-11-29 using the Keiyoushi 1.6 build system.
- The artifact is named `tachiyomi-ar.kadrhub-v1.6.1.apk`.
- Runtime behavior has not yet been verified inside Mihon. The HTML selectors, search results, chapter ordering, and image loading still need an in-app test against the live site.

The source routes are based on the public KadrHub pages:

- `/series` — library
- `/latest` — latest chapters
- `/series/{slug}` — series
- `/series/{slug}/chapter-{slug}` — chapter

Search is best-effort until the site's actual search request has been verified.

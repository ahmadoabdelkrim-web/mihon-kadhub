# KadrHub for Mihon

Arabic source extension for [KadrHub](https://kadrhub.com/).

## Features

- Browse the KadrHub library and latest releases.
- Search for titles, with a limited library fallback.
- Load series details and chapter lists.
- Extract chapter numbers and keep the chapter list in numerical order.
- Read image chapters with improved lazy-image and page-order extraction.

## Build

This repository uses the current Keiyoushi extension build system.

1. Open the **Actions** tab.
2. Select **Build KadrHub extension**.
3. Select **Run workflow** on the `main` branch.
4. When the run succeeds, download the `kadrhub-mihon-extension` artifact.

## Development status

- Version **1.6.2** built successfully on 2026-11-29.
- The release APK is `tachiyomi-ar.kadrhub-v1.6.2.apk`.
- The APK archive was checked after download.
- The updated chapter parsing, page ordering, and larger-image selection still require an in-app test against the live website.

The known site routes include:

- `/series` — library
- `/latest` — latest releases
- `/series/{slug}` — series
- `/series/{slug}/chapter-{number}` — chapter

Search routing remains best-effort until the site's live search request is verified.

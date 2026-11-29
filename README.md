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

This is an initial implementation. The source routes are based on the public KadrHub pages:

- `/series` — library
- `/latest` — latest chapters
- `/series/{slug}` — series
- `/series/{slug}/chapter-{slug}` — chapter

HTML selectors and chapter image extraction still require a successful build and an in-app test against the live site. Search is best-effort until the site's search request is verified.

No APK is considered tested until a successful GitHub Actions build and a Mihon reading test are completed.

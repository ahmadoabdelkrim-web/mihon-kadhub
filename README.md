# KadrHub for Mihon

Arabic source extension for [KadrHub](https://kadrhub.com/).

## Features

- Browse the KadrHub library and latest releases, including novels.
- Search for titles, with a limited library fallback.
- Load series details and chapter lists.
- Extract chapter numbers and keep the chapter list in numerical order.
- Read image chapters with lazy-image and page-order extraction.
- Read text-only novel chapters in Mihon's normal reader: the extension paginates Arabic text and renders each page to a PNG locally inside the extension. No third-party image-rendering service is used.

## Build

This repository uses the current Keiyoushi extension build system.

1. Open the **Actions** tab.
2. Select **Build KadrHub extension**.
3. Select **Run workflow** on the `main` branch.
4. When the run succeeds, download the `kadrhub-mihon-extension` artifact.

## Development status

- Version **1.6.3** adds local text-to-page rendering for novel chapters.
- Image chapter extraction remains supported.
- Novel page extraction and visual layout should be verified in Mihon against the live website, especially for chapters whose HTML layout changes.

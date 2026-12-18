# Muzo Data for Mochy Music

A `.mochypck` audio source pack for [Mochy Music](https://github.com/realidkroo/Mochy-Music) powered by [Muzo Data](https://data.kouzu.in).

## Features

- **Minimum Credit Usage**:
  - Uses `/api/v1/stream?id=...` (**1 credit**), which returns both **Lossless FLAC** and **AAC (M4A)** in a single request—making quality fallback cost **0 extra credits**.
  - **Direct ID Fast-Path**: When playing tracks with a YouTube/YTM `videoId`, skips search completely (**0 search credits**).
  - **In-Memory Caching**: Caches stream URLs (2h TTL, within CDN signature expiry) and search results (30m TTL) so replays and quality switches cost **0 extra credits**.
  - **Free Auto-Ingest**: Optionally queues uncached tracks via `/api/v1/stream/add` (**0 credits**, no key required).
- **Configurable Settings**:
  - **Muzo Data API Key** (`muzo_live_...`)
  - **Quality Priority**: `Lossless first` or `AAC first`
  - **Toggle Lossless (FLAC)** on/off
  - **Toggle AAC (M4A)** on/off
  - **Fallback** toggle (fallback to other enabled quality if preferred is unavailable)
  - **Auto-queue missing tracks** toggle

## Install in Mochy

1. Open **Mochy → Settings → Modules → Module packs (.mochypck)**.
2. Paste this repository link:
   ```
   https://github.com/Void-0028/mochy-muzo-data
   ```
3. Confirm adding the pack, then open **Muzo Data** settings and paste your API key from `https://data.kouzu.in/console`.

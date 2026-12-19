# 123TV — CloudStream Extension

CloudStream extension (Arabic, `Live`) for [www.123tv.online](https://www.123tv.online/?m=1).
It lists today's match channels from the homepage and resolves each match to its live HLS stream (240p → 1080p).

## Install in CloudStream

1. Open **CloudStream** → **Settings** → **Extensions** → **Add repository**.
2. Paste this URL:

```
https://raw.githubusercontent.com/12khabdouabdou/123tv-cloudstream/main/repo.json
```

3. Open the repo and install **123TV**.

> The plugin itself is built automatically by GitHub Actions and published to the `builds` branch (`plugins.json` + `123TV.cs3`).

## How it works

| Step | Request | Result |
|------|---------|--------|
| 1 | `GET https://www.123tv.online/?m=1` | Match cards with `data-match` channel slots, team names, logo, kickoff/end time (GMT+1) |
| 2 | `GET <api-worker>/api?channel=<slot>` | `{"url":"/<slot>/<hash>"}` |
| 3 | `GET <api-worker>/<slot>/<hash>` | JS stub with `location.replace(...)` pointing to the player host |
| 4 | `GET <player-host>/?channel=<slot>=<visitor-token>` | Player page containing `const STREAMS = {...}` |
| 5 | `ExtractorLink(M3U8)` for every quality | Streams are served through an HLS proxy worker that requires `Referer` |

- Main page sections: **مباشر الآن** (live), **قادمة** (upcoming), **منتهية** (ended).
- Search matches team names and channel numbers.
- `loadLinks` returns `1080p / 720p / 480p / 360p / 240p` when the source provides them.
- The API worker base URL is read from the homepage when possible (`API_BASE_FALLBACK` otherwise), because the site occasionally rotates its `*.workers.dev` deployments.

## Project layout

```
build.gradle.kts            root build config (AGP 8.7.3, Kotlin 2.1.0, CloudStream gradle plugin)
settings.gradle.kts         auto-includes every module folder
123TV/build.gradle.kts      plugin metadata (authors: dz, language: ar, tvTypes: Live)
123TV/src/main/kotlin/
  com/onethreetv/OneTwoThreeTV.kt         provider
  com/onethreetv/OneTwoThreeTVPlugin.kt   @CloudstreamPlugin registration
.github/workflows/build.yml builds 123TV.cs3 + plugins.json → builds branch
repo.json                   CloudStream repository manifest
```

## Build locally

```bash
./gradlew make makePluginsJson
```

Outputs: `123TV/build/123TV.cs3` and `build/plugins.json`.

## Disclaimer

This extension only scrapes and plays publicly available streams from the website; it does not host any content.

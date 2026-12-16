# photochem

Find the home you love most by comparing rooms, not spec sheets.

photochem crawls real-estate listings and their photos, classifies every photo by room
(kitchen, primary bedroom, finished basement, …) with a local pre-trained vision model,
and lets you compare two anonymous homes room-by-room. Your choices are aggregated into
a ranking of your top matches.

Design: [docs/plan.md](docs/plan.md) · Sources: [docs/sources.md](docs/sources.md) ·
Verification bugs: [docs/verification-log.md](docs/verification-log.md) ·
Moving to AWS: [docs/aws/](docs/aws/README.md)

## Status

photochem is moving to AWS one iteration at a time, and **`master` doesn't have a runnable app until
[iteration 4](docs/aws/iteration-4-api-ui.md)**. The last version that runs locally is the `local-2026` tag;
[archive/local-2026](archive/local-2026/README.md) explains how to start it.

## Layout

| Folder | What it is |
|---|---|
| `backend/` | Clojure: listing sources, room classifiers, pairing and ranking |
| `ui/` | ClojureScript app and its static files (`ui/public/`) |
| `infra/` | AWS infrastructure in CDK; arrives with [iteration 1](docs/aws/iteration-1-foundation.md) |
| `docs/` | Design, research and the AWS plan |
| `archive/` | Old versions, for reference: the [local Docker stack](archive/local-2026/README.md) and the [2015 Go crawler](archive/go-2015) |

## Develop

```sh
cd backend
clojure -M:test unit
clojure -M:lint && clojure -M:fmt check src test
```

```sh
cd ui
npm install
npm test
npm run watch       # rebuilds ui/public/assets/js on every change
```

Areas are listed in `backend/resources/areas.edn` (`denver-metro` = 20 Denver-area cities). Classifiers and the pipeline
are configured in `backend/resources/config.edn`.

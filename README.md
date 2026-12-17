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

photochem is moving to AWS one iteration at a time. Today `master` runs the new storage layer and a health check; the app
itself comes back with [iteration 4](docs/aws/iteration-4-api-ui.md). The last version that runs locally is the `local-2026` tag;
[archive/local-2026](archive/local-2026/README.md) explains how to start it.

## Layout

| Folder | What it is |
|---|---|
| `backend/` | Clojure: storage, listing sources, room classifiers, pairing and ranking |
| `ui/` | ClojureScript app and its static files (`ui/public/`) |
| `infra/` | AWS infrastructure in CDK; arrives later in [iteration 1](docs/aws/iteration-1-foundation.md) |
| `compose.yml`, `docker/` | AWS Emulator, the local stand-in for AWS |
| `docs/` | Design, research and the AWS plan |
| `archive/` | Old versions, for reference: the [local Docker stack](archive/local-2026/README.md) and the [2015 Go crawler](archive/go-2015) |

## Develop

You need Docker, Java 21+ and the Clojure CLI. No AWS account is needed.

```sh
cd backend
clojure -M:test               # all tests; `clojure -M:test unit` needs no Docker
clojure -M:lint && clojure -M:fmt check src test
```

The integration tests start and remove the containers they need. To run the app, start its local AWS first:

```sh
docker compose up -d --wait   # forgets everything when it stops
cd backend
clojure -M:run                # http://localhost:8080/health
```

On Linux, start it with `EMULATOR_USER=$(id -u):$(id -g)` so you can read its credentials.

```sh
cd ui
npm install
npm test
npm run watch       # rebuilds ui/public/assets/js on every change
```

Areas are listed in `backend/resources/areas.edn` (`denver-metro` = 20 Denver-area cities). Classifiers and the pipeline
are configured in `backend/resources/config.edn`.

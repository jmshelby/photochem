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
| `infra/` | [AWS infrastructure in CDK](infra/README.md) |
| `compose.yml`, `docker/` | Runs the app locally, with AWS Emulator standing in for AWS |
| `docs/` | Design, research and the AWS plan |
| `archive/` | Old versions, for reference: the [local Docker stack](archive/local-2026/README.md) and the [2015 Go crawler](archive/go-2015) |

## Develop

Running the app only needs Docker, and no AWS account:

```sh
docker compose up --build --wait   # http://localhost:8080/health; run it again after changing code
docker compose logs -f app
docker compose down                # the local AWS forgets everything
```

The crawler runs only when asked. It crawls the real sites, politely, into the local AWS:

```sh
docker compose run --rm crawler run --region parker      # whatever is due: the first time, a full inventory
docker compose run --rm crawler status --region parker   # passes, boxes and recent runs
```

The tests also need Java 21+ and the Clojure CLI. The integration tests start and remove the containers they need.

```sh
cd backend
clojure -M:test               # all tests; `clojure -M:test unit` needs no Docker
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

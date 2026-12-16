# photochem

Find the home you love most by comparing rooms, not spec sheets.

photochem crawls real-estate listings and their photos, classifies every photo by room
(kitchen, primary bedroom, finished basement, …) with a local pre-trained vision model,
and lets you compare two anonymous homes room-by-room. Your choices are aggregated into
a ranking of your top matches.

Design: [docs/plan.md](docs/plan.md) · Sources: [docs/sources.md](docs/sources.md) ·
Verification bugs: [docs/verification-log.md](docs/verification-log.md) ·
Moving to AWS: [docs/aws/](docs/aws/README.md)

## Run it

Prerequisites: Docker Desktop and [Ollama](https://ollama.com) on the host with a vision model
(`ollama pull qwen3.5`). Docker on macOS can't use the GPU, so the classifier containers call
the host's Ollama at `OLLAMA_URL` (default `http://host.docker.internal:11434`).

```sh
docker compose up -d --build           # mongo, rabbitmq, mongo-express, api, downloader, classifier
docker compose run --rm crawler --source realtor --area denver-metro --max-photos-per-listing 12
```

| What | Where |
|---|---|
| App (mobile-first) | http://localhost:8080 |
| Pipeline stats (JSON) | http://localhost:8080/api/stats |
| RabbitMQ management | http://localhost:15672 (guest / guest) |
| Mongo Express | http://localhost:8081 |

Every process is the same jar started with a role: `api`, `crawler`, `downloader`,
`classifier`, `classify`, `admin`. Each role takes `--help`.

```sh
# quick end-to-end test runs
docker compose run --rm crawler --location "Parker, CO" --limit-listings 25 --max-photos-per-listing 10 --tag smoke
docker compose run --rm crawler --source redfin --area parker --limit-listings 50
docker compose run --rm admin purge --run-tag smoke     # or --all
docker compose run --rm admin stats
docker compose run --rm admin sweep                     # re-enqueue stuck photos
docker compose run --rm admin mark-stale --days 3       # unseen homes -> off_market

# classifiers: compare, try a new one, switch
docker compose run --rm classify eval --a ollama/qwen3.5@room-v1 --b realtor-tags --n 100
docker compose run --rm classify reclassify --classifier <id> --category bedroom
docker compose run --rm classify promote <id>           # or: unpromote
docker compose up -d --scale classifier=2               # more workers (or run on another machine)
```

Areas are listed in `resources/areas.edn` (`denver-metro` = 20 Denver-area cities).
Classifiers and the pipeline are configured in `resources/config.edn`.

## Develop

```sh
clojure -M:test unit          # fast tests;  clojure -M:test  for all (needs mongo + rabbitmq)
clojure -M:lint && clojure -M:fmt check src test
cd ui && npm install && npx shadow-cljs watch app   # UI dev build, served by the api at :8080
```
The original 2015 Go crawler lives in [archive/go-2015](archive/go-2015).

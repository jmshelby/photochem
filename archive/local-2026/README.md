# The local stack (December 2026)

This is how photochem ran before it moved to AWS: one Clojure jar, started once per role, with MongoDB for data, RabbitMQ
for work queues, a shared Docker volume for photos, and Ollama on the Mac for classifying rooms. Docker Compose tied it
together.

**It's no longer maintained, and it doesn't run from this folder.** The files are here to read, and to copy from while the
[AWS iterations](../../docs/aws/README.md) port them. Don't edit anything here except this README.

## What's here

The files keep the paths they had at the root of the repo.

- **Moved here:** everything that used MongoDB or RabbitMQ, plus the entrypoints, API, Compose file, image and jar build
  that only made sense with them.
- **Copied here:** files that are still live in `backend/` with the local parts removed. These are `deps.edn`, `tests.edn`,
  `resources/config.edn`, `resources/logback.xml`, `src/photochem/merge.clj`, `src/photochem/photos/store.clj` and
  `test/photochem/util_test.clj`.

Everything else the stack used (sources, classifier backends, pairing and ranking, the UI) is still in `backend/` and `ui/`.

## How it ran

The `local-2026` tag is the last version that runs. Check it out in its own folder:

```sh
git worktree add ../photochem-local local-2026
cd ../photochem-local
```

It starts empty. The original data volumes were deleted when this was archived, so it needs a crawl before there's
anything to compare.

The rest of this section is the original guide, to run from that checkout.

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

Tests: `clojure -M:test unit`, or `clojure -M:test` for all of them (needs MongoDB and RabbitMQ running).

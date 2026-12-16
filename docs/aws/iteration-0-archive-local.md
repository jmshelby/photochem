# Iteration 0: Archive the local stack

**Done.** This doc describes what was built, which is wider than the original plan (see [Changes](#changes-from-the-original-plan)).

## Goal

The repo keeps the local Docker Compose architecture as read-only reference, the same way `archive/go-2015` keeps
the original Go crawler, and `backend/` is free to change into the AWS version without carrying two backends.

## Behaviours

- **Tag.** `local-2026` is the last version that runs on Docker Compose.
- **Archive.** `archive/local-2026/` holds these, at their old paths:
  - `docker-compose.yml`, `Dockerfile` and `build.clj`;
  - the MongoDB and RabbitMQ layers (`db.clj`, `db/indexes.clj`, `queue.clj`);
  - every namespace that needs them, directly or not: `system`, `main`, `admin`, `api/*`, `classify/{cli,pipeline,worker}`,
    `crawl/{cli,runner}`, `discover/session` and `photos/{downloader,sweep}`;
  - the integration tests and `test_util`;
  - full copies of the files that were trimmed but stay live (listed in [its README](../../archive/local-2026/README.md)).
- **Still live in `backend/`.** Only code that stands alone:
  - the sources, `crawl/http` and `areas`;
  - the classifier backends (including Ollama, which 5b compares against), registry, taxonomy and VLM helpers;
  - `discover/{pairing,ranking}`;
  - the pure rules in `merge.clj` (address normalization, MLS key, photo selection, field precedence);
  - the image helpers and `rel-path` in `photos/store.clj`.
- **Layout.** Clojure code is in `backend/` and the UI with its static files is in `ui/`. CDK goes in `infra/` in iteration 1.
- **Removed.** The MongoDB and RabbitMQ dependencies, the `:build` alias, the `:integration` test suite and its CI job, and
  `.github/workflows/docker.yml`.

## Out of scope

Any new AWS code; that's iteration 1.

## Goal posts

Clojure commands run from `backend/`.

1. `archive/local-2026/README.md` exists and explains the old stack and how it ran.
2. `clojure -M:test unit` passes, and every namespace in `src/` loads.
3. `grep -rnE "photochem\.(db|queue|system)\b|langohr|mongodb" src test resources deps.edn` finds nothing.
4. `clojure -M:lint` passes.
5. The UI tests and release build pass, writing to `ui/public/`.

## Changes from the original plan

- **More files archived.** The plan moved only the MongoDB and RabbitMQ layers, but 12 other namespaces depend on them, so
  `src/` wouldn't have loaded. Those are archived too, and each iteration ports back what it needs. Until iteration 4,
  `master` has no runnable app.
- **Repo reorganized.** `backend/` and `ui/` were split now, so iteration 1 writes its CDK paths and CI only once.
- **Local data deleted.** The stack's Docker volumes are gone. The cloud starts empty, so nothing needed them.

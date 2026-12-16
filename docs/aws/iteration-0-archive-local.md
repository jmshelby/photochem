# Iteration 0: Archive the local stack

Small. It can ship in the same PR as [iteration 1](iteration-1-foundation.md), as long as the goal posts below hold
when that PR merges.

## Goal

The repo keeps the local Docker Compose architecture as read-only reference, the same way `archive/go-2015` keeps
the original Go crawler, and `src/` is free to change into the AWS version without carrying two backends.

## Required behaviours

- Move these into `archive/local-2026/`:
  - `docker-compose.yml` and `Dockerfile`;
  - `src/photochem/db.clj` and `db/indexes.clj` (MongoDB);
  - `src/photochem/queue.clj` (RabbitMQ);
  - the shared-volume parts of `photos/store.clj` (the image helpers like `phash-hex`, `hamming` and `resize-jpeg` stay
    in `src/`, since the downloader still needs them);
  - the tests that need Mongo or RabbitMQ (`db_test`, `queue_test` and the integration parts of others);
  - the "Run it" section of the top-level README.
- Keep `classify/backends/ollama.clj` and `openai_compat.clj` in `src/`. They cost nothing to keep, and the Ollama
  backend is how 5b compares Bedrock against qwen3.5 on the Mac.
- `archive/local-2026/README.md` explains what the local stack was, how it ran (copy the old run guide), and that
  it's no longer maintained.
- Drop `org.mongodb/mongodb-driver-sync` and `com.novemberain/langohr` from `deps.edn` once iteration 1's replacements
  are in.
- Update the top-level README to point at `docs/aws/`, and fix `docs/plan.md`'s "there are no cloud plans" line.

## Out of scope

Any new AWS code; that's iteration 1.

## Goal posts

1. `archive/local-2026/README.md` exists and explains the old stack and how it ran.
2. `clojure -M:test unit` passes.
3. `grep -r "photochem.db\b\|langohr\|mongodb" src/` finds nothing.
4. `clojure -M:lint` passes (or only flags the archive, which lint should exclude).

## Notes

- Don't edit the archive after it's created, except its README.
- `.github/workflows/docker.yml` builds the Compose image. Remove it here, or replace it in iteration 1.

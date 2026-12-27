# photochem v2: home discovery through side-by-side room comparisons

## Context
The repo is an abandoned 2015 Go + MongoDB (mgo) homes.com crawler. It no longer builds and its selectors are obsolete. We're starting fresh: the old code gets archived and nothing from it is reused.

The goal is a better way for people to shop for and find the home they love most. They judge how rooms *feel* rather than scanning specs:
- The user filters a pool of homes: an area (city/ZIP or a circle on a map), price, beds, sqft and a few extras.
- They are repeatedly shown **two photos of the same room category from two different houses**. The room category changes from one comparison to the next, and they pick the one they prefer.
- The houses stay anonymous while comparing: no exteriors, no details, so their choices aren't biased by curb appeal or price.
- At the end, their choices are aggregated into a ranking of the houses they liked most. Only then are the exterior photo and listing details revealed.

Supporting pieces: crawler → MongoDB → a decoupled, queue-driven, pre-trained image classifier → Pedestal API → ClojureScript UI. Everything runs locally with Docker Compose for now; the plan for moving to AWS is in [docs/aws/](aws/README.md).

## Stack
- **Backend**: Clojure (deps.edn, one repo with several entrypoints).
  - Pedestal for HTTP and the API, Integrant for system wiring, Aero for config.
  - Malli for schemas, jsonista for JSON, hato (JDK HttpClient) for crawling.
  - The official MongoDB Java driver behind a thin `photochem.db` namespace (monger is unmaintained).
  - Langohr for RabbitMQ, Kaocha for tests.
- **DB**: MongoDB, latest stable `mongo` image (8.x; pin the exact tag at implementation). `2dsphere` index on `properties.location` (GeoJSON Point).
- **Queue**: **RabbitMQ** (`rabbitmq:management` image).
  - Durable queues, per-message acks, retry plus a dead-letter queue.
  - Prefetch caps how much each worker takes at once.
  - Built-in management UI.
  - Workers on other machines just point at its AMQP port, which makes it easy to move the classifier to another box.
- **Classifier**: pre-trained vision-language model served by **Ollama**. No training.
  - Ollama runs **natively on the host** (or another machine), because Docker on macOS has no access to the Apple GPU.
  - The worker container talks to it at `OLLAMA_URL` (default `http://host.docker.internal:11434`).
  - Default model `qwen3.5` (9.7B, already installed). The model name is config, so it can be swapped.
- **Frontend**: ClojureScript + shadow-cljs + **Reagent** (the popular React wrapper) + **re-frame** (the state framework you were thinking of). Map picker: Leaflet with OpenStreetMap tiles.

## Repo layout
```
archive/go-2015/                 # old Go code, moved via git mv (history kept)
docker-compose.yml               # mongo, rabbitmq, api, crawler, downloader, classifier, ui(dev)
deps.edn  build.clj  resources/config.edn
src/photochem/
  system.clj                     # integrant components; main dispatch by role (api|crawler|downloader|classifier)
  db.clj  db/indexes.clj         # Mongo client, collections, index creation at startup
  queue.clj                      # langohr: exchanges, queues, DLQ, publish/consume helpers
  sources/protocol.clj           # Source protocol + malli schemas for NormalizedListing/Photo
  sources/registry.clj           # :realtor :redfin :zillow ...
  sources/realtor.clj            # PRIMARY: GraphQL search (keeps photo tags)
  sources/redfin.clj             # #2: stingray gis + constructed photo URLs
  sources/zillow.clj             # #3 (later): needs a TLS-impersonating fetch sidecar
  crawl/http.clj                 # per-host rate limit, jitter, backoff on 403/429, circuit breaker
  crawl/runner.clj               # area -> search -> merge/upsert -> enqueue photo downloads
  merge.clj                      # cross-source property matching + field precedence
  photos/downloader.clj          # worker: fetch image, sha256 + phash (JImageHash), store, enqueue classify
  classify/taxonomy.clj          # categories, subtypes, Realtor-tag mapping
  classify/protocol.clj          # Classifier protocol + Classification schema
  classify/registry.clj          # keyword -> backend constructor
  classify/pipeline.clj          # config-driven chain + active-result selection
  classify/backends/{source_tags,ollama,openai_compat,http}.clj
  classify/worker.clj            # queue consumer: run pipeline, store per-classifier results
  classify/eval.clj              # compare classifiers / gold set
  discover/session.clj  discover/pairing.clj  discover/ranking.clj
  api/routes.clj  api/handlers/*.clj
ui/  (shadow-cljs.edn, src/photochem/ui/{core,events,subs,views}.cljs)
test/
```
Each process is the same uberjar started with a role: `java -jar photochem.jar crawler --source realtor --bbox …`.

## Sources: findings from live probes (Boulder CO, 2026-12-10)
| Source | Access | Photos | Room tags |
|---|---|---|---|
| **Realtor.com** GraphQL `realtor.com/frontdoor/graphql` | ✅ plain HTTP, 200 listings in ~5 s | ✅ median ~40/listing; full-res via `…s.jpg`→`…od.jpg` (~250–390 KB) | ✅ every photo tagged (kitchen, bathroom, bedroom, living_room, dining_room, utility_room, floor_plan, house_view, aerial_view, front, …) |
| **Redfin** `/stingray/api/gis` | ✅ plain HTTP (JVM client fine) | ✅ built from search fields with no extra request: `ssl.cdn-redfin.com/photo/{dataSourceId}/bigphoto/{last3(mlsId)}/{mlsId}_{n}_0.jpg` | ❌ (has `listingRemarks`) |
| **Zillow** search `__NEXT_DATA__` | ⚠️ 403 with a plain client; works only with a Chrome-impersonating TLS client | ✅ 20–50/listing | ❌ |
| homes.com | ❌ Cloudflare 403 | – | – |
| RentCast | free tier 50 requests/mo, then $0.20 each | ❌ no photo fields | – |
| Repliers / SimplyRETS | $199/mo per MLS / ~$50/mo + MLS approval | ✅ | – paid fallback only |

**Initial target: Realtor.com.** Redfin is #2 (built, then [removed](sources.md#redfin-removed) in December 2026). Zillow is #3 and needs a small `curl-impersonate` sidecar container used as a fetch proxy; it's deferred. The Realtor GraphQL query is ported from the open-source `homeharvest` (`realtor/queries.py`), keeping `photos { href tags { label } }`.

### Pluggable and combinable
- `Source` protocol: `(search [src area filters])` returns a lazy seq or channel of `NormalizedListing`. Each listing carries `:photos [{:url :position :source-labels}]`. `(photo-url [src photo size])` builds the URL for a given size.
- Pick one or more sources per run: `crawler --source realtor,redfin`.
- **Merging across sources**: each house is one `properties` doc, matched by `{mls_name, mls_id}`, or else by normalized address plus `$near` within ~25 m. Each source has its own `source_listings` doc. Field precedence is configurable per source.
- **Photo dedupe**: compare perceptual hashes per property (Hamming distance ≤ 6). A duplicate inherits Realtor's tags.

## MongoDB collections
- `properties`:
  - `_id`, `mls {name,id}`, `address {…, normalized}`, `location {type:"Point", coordinates:[lng,lat]}` (**2dsphere**).
  - `status`, `price`, `beds`, `baths`, `sqft`, `year_built`, `property_type`, `description`.
  - `sources [{source, source_id, url}]`, `first_seen`, `last_seen`, `comparable_categories [..]`. The last one is denormalized for fast pool queries.
  - Indexes: `{location:"2dsphere", status:1, price:1, beds:1, sqft:1}` compound, plus the source ids (unique).
- `source_listings`: `{source, source_id}` (unique), property_id, raw, last_seen.
- `photos`:
  - `property_id`, `source`, `source_url`, `position`, `sha256` (unique), `phash`, `width`, `height`, `path`, `source_labels`.
  - `classifications {<classifier-id> {result, at}}` (full history), the active `classification {…, classifier_id}`, and `status` (pending_download / downloaded / classified / failed).
  - Index on `{property_id, classification.category}`.
- `visitors`: `_id` (random UUID), created_at, last_seen_at. No login.
- `sessions`:
  - visitor_id, `label` (auto-generated, e.g. "Parker · $550–750k · 3+ bd"), filters, pool `[property_ids]`, ratings `{pid {mu sigma n}}`.
  - `status` (in_progress / finished), `pending_comparison_id`, counts, created_at, updated_at, finished_at.
  - `top_matches` snapshot, written when the session finishes.
  - Index `{visitor_id:1, updated_at:-1}`.
- `comparisons`: session_id, category, subtype, left/right `{photo_id, property_id}`, choice, shown_at, answered_at. Comparisons are the source of truth, so ratings can always be recomputed.
- `crawl_runs`: source, area, counts, errors.

## Pipeline (decoupled through RabbitMQ)
`crawler` → upsert property/listing/photo docs → publish `photo.download {photo_id}`
→ `downloader` workers: fetch, hash, store at `data/photos/ab/<sha256>.jpg` (shared volume), publish `photo.classify {photo_id, image_url}`
→ `classifier` workers (scale horizontally, run locally or on another machine).
- `image_url` points to the API's internal `/internal/photos/{id}/file`, so remote workers need only network access, no shared disk.
- Every queue has a DLQ, retries happen with backoff, and messages are idempotent: a worker skips a photo that's already done for the same model.
- A finished classification updates `properties.comparable_categories`.

## Classifier (pre-trained VLM, no training)
Tested live today on 12 Realtor photos with local `qwen3.5` (Ollama 0.18.3):
- **12/12 matched Realtor's tags.**
- It also refined three vague `other_interiors` photos into kitchen, a finished **basement**, and a secondary bedroom, and correctly flagged exteriors and aerials.
- Speed ~6 s per photo at 480 px on the M4.
- `qwen3-vl:2b` returned empty output: it spends its output budget on reasoning. It's rejected; the model stays configurable.

Strategy, to keep the VLM load manageable:
1. **Realtor tag decides directly** for categories that need no subtype: kitchen, living, dining, laundry/utility, garage, office, closet, floorplan, aerial, exterior. The mapping lives in `taxonomy.clj`. Method = `tag`.
2. **The VLM runs on** bedroom and bathroom (primary/secondary), `other_interiors` / `recreation_room` / untagged interiors (basement finished/unfinished, and refining the category), and every photo from sources without tags. That's roughly 30% of Realtor photos, about 12 per house ≈ 75 s/house. About 1,000 houses take ~20 h on one M4, and adding classifier workers (more machines) scales it linearly.
3. The request: Ollama `/api/chat` with `think:false`, `temperature:0`, `num_predict` capped, a JSON `format` schema, **and** the enum list stated in the prompt (it ignored the schema alone in testing). The answer is validated with malli; on failure it retries once, then sends to the DLQ. Output: `{category, subtype, shows_house_exterior, has_readable_text, confidence}`.
4. Primary vs secondary bedroom also uses listing text ("primary suite"/"master") and photo order as tiebreakers. Weak evidence leaves it as plain `bedroom`.
5. A photo is **excluded from comparisons** if any labeler says exterior/aerial/floorplan, or `has_readable_text`, or confidence is low.
6. `classifier eval` command: samples N tagged photos and reports agreement with Realtor tags per category.

## Pluggable classifiers (expected to be swapped and improved after the first iterations)
- **`Classifier` protocol** (`classify/protocol.clj`):
  - `(id [c])`: e.g. `"ollama/qwen3.5@prompt-v1"`.
  - `(applies? [c photo])`: which photos this classifier handles.
  - `(classify [c photo image-bytes ctx])` → a malli-validated `Classification`: `{category subtype exterior has_text confidence raw}`. `ctx` carries listing text and photo order.
- **Backends** in `classify/backends/*`, registered by keyword:
  - `:source-tags`: maps Realtor tags; no model.
  - `:ollama`: any Ollama vision model. Model, prompt template and image size are config.
  - `:openai-compatible`: one client for LM Studio, llama.cpp server, vLLM or MLX servers, and hosted APIs (OpenAI-style `/v1/chat/completions` with image input).
  - `:http`: posts the image to any custom service returning the `Classification` JSON. This is the escape hatch for e.g. a Python SigLIP/CLIP sidecar or a fine-tuned model later.
  - Adding a backend means adding one namespace plus a registry entry.
- **Prompts** are versioned files in `resources/prompts/room-v1.txt` (with the category enum filled in from `taxonomy.clj`). Changing a prompt creates a new classifier id.
- **Pipeline in config** (`config.edn`, `:classify/pipeline`): an ordered list of `{:classifier … :when <rule> :accept-if <confidence/category rule>}`. The first accepted result becomes active. Today's default is `[source-tags (for no-subtype categories) → ollama/qwen3.5 (everything else)]`. Swapping models is a config edit, no code change.
- **History is never overwritten**: `photos.classifications` is a map keyed by classifier id, each entry with `{result, at}`. `photos.classification` (the active one) is derived by the pipeline's selection policy. Switching models and rolling back are both cheap, and older results stay around for comparison.
- **Per-backend routing**: messages go to the `photo.classify` exchange with routing key = backend. Different machines can consume different queues, e.g. a GPU box runs a big model while the Mac runs the small one.
- **Tooling**:
  - `classifier reclassify --classifier <id> [--category bedroom] [--since …]`: re-enqueues matching photos to try a new model.
  - `classifier eval --a <id> --b <id|realtor-tags|gold> --n 300`: per-category agreement, confusion matrix and average latency. A small hand-labeled `gold` set (~150 photos, labeled in the admin UI) covers subtypes and basements.
  - `classifier promote <id>`: makes that classifier the active one in the pipeline.

## Discovery sessions
- **Session start**: query `properties` with `$geoWithin` (`$centerSphere` for a circle, or a polygon/city boundary), `status:"active"`, and price/beds/sqft ranges, where `comparable_categories` has ≥3 entries. Randomly sample up to N=40 (configurable) into the session pool.
- **Pair selection**:
  - Pick the house with the highest sigma or fewest comparisons, and an opponent with similar mu, with added randomness.
  - Then pick a category both have, weighted toward categories not shown recently. Bedrooms are matched primary to primary and secondary to secondary.
  - Then pick unseen photos, and avoid repeating recent pairs.
- **Rating**: online Glicko-2-style mu/sigma update per comparison (small, written in-house: ~60 lines, no dependency). At results time, refit a Bradley-Terry model (MM iterations) over all comparisons for the final order. Wins and losses are also tracked per category.
- **Done**: when every house reaches its comparison target or no unseen pairs remain. The user can stop at any time; stopping marks the session finished and snapshots `top_matches`.
- **Persistence and refresh safety**:
  - Every choice is written to Mongo before the next pair is returned.
  - `next` is idempotent: if the session has an unanswered `pending_comparison_id`, the same pair comes back. A refresh, closed tab or new device tab never loses the user's place or reshuffles the current pair.
  - Answering is idempotent per comparison id, so a double-tap doesn't count twice.

## Anonymous identity (no logins in v1)
- First visit: the API issues a visitor id in a long-lived (1 year), `HttpOnly`, `SameSite=Lax`, HMAC-signed cookie `pc_vid`. The UI also mirrors it in `localStorage`, and if the cookie is lost (e.g. Safari ITP clearing it) it sends the id back in an `X-Visitor-Id` header to re-adopt it.
- All session endpoints are scoped to the visitor, so one visitor can't read another's sessions.
- The current session id lives in the URL (`/#/s/<id>`), so a refresh lands back on that session.
- **Results ("your top matches")**: ranked houses, per-category wins, then the reveal: exterior photo, price, address, link.

## API (Pedestal, JSON)
- `GET /api/pool/preview?…filters` → pool size + category coverage
- `GET /api/areas` → named area presets (e.g. Denver, Parker), each with center and radius, for the filter screen
- `GET /api/sessions` → this visitor's sessions, newest first: `{id, label, status, progress, comparisons, updated_at, top_matches_preview}`
- `POST /api/sessions` (filters) → `{session_id, pool_size}`
- `POST /api/sessions/:id/finish`; `DELETE /api/sessions/:id` (removes the session from the user's list)
- `GET /api/sessions/:id/next` → `{comparison_id, category, left:{img}, right:{img}, progress}`. `img` = `/img/:comparison-token/left|right`, which is opaque, so no listing IDs leak.
- `POST /api/sessions/:id/comparisons/:cid` `{choice: left|right|skip}`
- `GET /api/sessions/:id/results` (the only place identities are revealed)
- Admin/debug: `GET /api/properties`, `/api/properties/:id`, `/api/stats` (crawl, queue depth, classification counts), `/internal/photos/:id/file`.
- Interceptors: CORS for the shadow-cljs dev server, error handling, malli request coercion.

## UI (ClojureScript, re-frame)
Tone: a calm, home-shopping tool, not a game. No points, streaks or gamified feedback.

**Mobile-first**, designed primarily for phones and excellent in **landscape**:
- Landscape compare view: the two photos side by side, filling the viewport height, with minimal chrome (a thin top bar showing the room label and progress). Portrait stacks the photos vertically.
- Respects safe areas (`env(safe-area-inset-*)`) and uses `100dvh`. Tap targets ≥ 44 px. No hover-dependent UI.
- The next pair's images are preloaded, so tapping feels instant. Optimistic UI with server confirmation.
- Desktop also works (keyboard ← / → / S for skip).

Screens (re-frame routes):
1. **Home / my sessions**: a list of previous sessions (label, date, progress bar). Finished sessions show a ✓ "Finished" badge plus thumbnails of their top 3 matches, and tap through to results. In-progress ones show "Continue". A prominent **"Start a new search"** button.
2. **New search**: pick an area preset or drag a circle on a Leaflet map, then price/bed/bath/sqft ranges and a property type. A live "N homes match" preview; Start is disabled if too few.
3. **Compare**: two photos, tap the one you prefer, a skip link, "See my matches" (finishes the session) and a back-to-sessions link.
4. **Top matches**: a ranked list of cards. Each shows the exterior photo (revealed here), price, beds/baths/sqft, address, a link to the listing, and "what you loved" (the room categories it won).

## Crawl areas (Denver metro first)
`resources/areas.edn` holds named presets, each with a Realtor search location string plus center and radius for the UI. The initial `denver-metro` group contains: Denver, Aurora, Lakewood, Arvada, Westminster, Wheat Ridge, Golden, Englewood, Littleton, Centennial, Greenwood Village, Lone Tree, Highlands Ranch, Castle Pines, Castle Rock, Parker, Broomfield, Thornton, Erie, Louisville. Realtor caps a single search's result window, so large cities are split by ZIP code automatically when the total exceeds the cap.

Crawler CLI:
- `crawler --source realtor --area denver-metro` (or `--location "Parker, CO"`, `--bbox …`, `--zip 80134`)
- **Fast full-system test options**:
  - `--limit-listings N` (total), `--per-area-limit N`, `--max-photos-per-listing N`
  - `--rate <req/s>`, `--dry-run` (parse only, no writes), `--no-enqueue`
  - `--fixture <file>` (replay recorded responses, no network)
  - `--tag <run-tag>`: every document written gets `run_tag`, so `admin purge --run-tag X` removes exactly one test run.
- Downloader/classifier: `--max-messages N`, `--concurrency N`.
- A `:stub` classifier backend gives an instant, deterministic answer from source tags plus a hash, so end-to-end runs and UI tests don't wait on the VLM.
- `admin purge --all|--run-tag` clears Mongo docs, photo files and queues. `admin stats` shows counts by status/category and queue depths.

## Git and CI workflow
- The repo `jmshelby/photochem` is **public**: never commit `.env`, crawled data, photos or Mongo dumps. `.gitignore` covers `data/`, `.env`, `.cpcache`, `target/`, `node_modules/`, `.shadow-cljs/`.
- At the very start: create branch `v2-rewrite` from `master`. The first commit archives the Go code to `archive/go-2015/` and adds the plan to `docs/plan.md`. Push it and immediately open a **draft PR** to `master` (`gh pr create --draft`).
- Commit and push after each build step (and finer-grained within steps), with conventional messages. Each step ends with green tests before pushing. Update the PR description checklist as steps complete.
- **GitHub Actions** (`.github/workflows/`):
  - `ci.yml` on push/PR:
    - **lint**: clj-kondo + cljfmt check.
    - **test-unit**: Kaocha unit tests.
    - **test-integration**: Kaocha integration tests with `mongo` and `rabbitmq` service containers.
    - **ui**: shadow-cljs release build + cljs tests (node).
  - `docker.yml`: `docker compose build` to verify the images build (no push).
  - Caches for `~/.m2`, `.cpcache` and npm.

## Docker Compose
`mongo` (volume), `rabbitmq` (management UI on 15672), `api`, `crawler` (run on demand: `docker compose run --rm crawler --source realtor --bbox …`), `downloader` (replicas configurable), `classifier` (replicas, `OLLAMA_URL`), and `ui` (shadow-cljs watch in dev; in prod, built static files served by the API). One shared Dockerfile: Clojure build stage → JRE runtime. A `.env` holds URLs and the model name.

## Build order (commit + push after each step)
0. Branch `v2-rewrite`, archive the Go code, add `docs/plan.md`, push, open the draft PR. Start Docker Desktop (the daemon is currently not running).
1. Scaffold deps.edn, integrant system, compose with mongo + rabbitmq, the db/queue namespaces, Kaocha, and the CI workflows.
2. Source protocol + registry + rate-limited HTTP, then the **Realtor adapter** with fixture tests (save a recorded GraphQL response). Crawler role → Mongo upsert → enqueue.
3. Downloader worker (sha256, phash, store) + `/internal/photos/:id/file`.
4. Classifier: protocol, registry and config pipeline. Backends `source-tags` and `ollama` first, then `openai-compatible` and `http`. Worker, per-classifier history, and the reclassify/eval/promote commands.
5. Discovery engine (session/pairing/ranking), visitor cookie, and the session API, with simulated-user and refresh-safety tests.
6. UI: sessions list → new search → compare → top matches, mobile-first.
7. Redfin adapter + cross-source merge and phash dedupe. Incremental re-crawl (refresh status/last_seen). `docs/sources.md`.
8. (Later) Zillow through the curl-impersonate sidecar.

## Verification (thorough, iterative)
Ground rules:
- Run as many crawls, simulations and tests as needed.
- Purge bad or old data freely (`admin purge`).
- If Docker disk use gets large, run `docker system df` and prune caches, images or volumes as needed.
- **Every bug found and fixed during verification is logged** in `docs/verification-log.md` (symptom → cause → fix → commit). That log becomes the final bug summary.

Automated:
- `kaocha`: Realtor parser on fixtures, taxonomy mapping, merge/dedupe, pairing invariants (same category, different houses, never exterior/text), visitor scoping, idempotent `next`/answer, and a simulated user with a hidden preference plus 15% noise whose top house is recovered in most runs.
- CI is green on the PR.

System runs, from fast to full:
1. Fixture crawl + `:stub` classifier: the full pipeline runs end to end in about a minute.
2. Live small crawl: `crawler --source realtor --location "Parker, CO" --limit-listings 25 --max-photos-per-listing 10 --tag smoke`, with the real downloader and the Ollama classifier. Checks:
   - Properties have a 2dsphere-queryable `location`.
   - Queues drain and the DLQ stays empty.
   - `classifier eval --a ollama/qwen3.5@room-v1 --b realtor-tags --n 200` agrees ≥ ~90% on the shared categories.
   - Spot-check basement and primary/secondary labels by hand.
   - Swap the model in config, `reclassify` a subset, and confirm both results are stored and compared by `eval`.
3. Medium crawl across 3–4 Denver-metro areas (`--per-area-limit 100`) to exercise ZIP splitting, dedupe and rate limiting.

**Customer experience, with Playwright** (MCP browser tools or scripts against `localhost`):
- Mobile landscape viewport (e.g. iPhone 15 landscape 852×393, touch enabled), plus portrait and desktop.
- **Visitor A**:
  - Create a search (Parker area) and make ~30 comparisons.
  - Reload mid-session: the same pending pair comes back and progress is kept.
  - Return to the session list: the session shows as in progress.
  - Start a second search, finish it: the list shows the Finished badge plus top-match thumbnails, and tapping it opens results.
- **Visitor B** (a separate browser context): sees none of A's sessions. Guessing A's session URL returns 404.
- Clearing cookies but keeping localStorage: the visitor is re-adopted.
- No exterior, aerial, floorplan or text photos appear during comparisons. Image URLs and network responses expose no listing ids, addresses or source URLs before the results.
- Take screenshots of each screen in landscape for review.

## Final handoff
After verification passes:
1. `admin purge --all` (Mongo, photo files, queues) to remove all test data.
2. `docker compose up -d` brings up the full environment, with Ollama serving `qwen3.5` on the host.
3. Run the full crawl `crawler --source realtor --area denver-metro`. Downloader and classifier workers keep running. Full classification will take many hours (~75 s per house on one M4), and the app is usable as soon as houses have ≥3 comparable categories.
4. Final report:
   - URLs: UI, RabbitMQ management, API stats.
   - How to start, stop and inspect.
   - Current counts.
   - **The verification bug summary**.
   - The PR link, with CI green.

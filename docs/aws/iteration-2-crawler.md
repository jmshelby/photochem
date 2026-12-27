# Iteration 2: Crawler, continuous listing sync

## Goal

photochem keeps an up-to-date copy of every for-sale home in a region (Denver metro first), with no one running
anything:
- new listings show up;
- changed listings get updated;
- listings that leave the market drop out of discovery pools;
- none of it re-fetches what hasn't changed.

Each listing gets up to **20 photo records** (interiors preferred, as `merge/select-photos` does today), created as
`pending_download`. Nothing is downloaded yet; that's [iteration 3](iteration-3-photo-download.md).

The [crawl probe](crawl-probe.md) showed Realtor.com answers normally from AWS, so the crawler runs in AWS.

## Pull requests

| PR | What | Status |
|---|---|---|
| 1 | Store: batch reads, dropped photos, bumping `last_seen`, stale homes, the crawler's own records | Merged ([#9](https://github.com/jmshelby/photochem/pull/9)) |
| 2 | The crawler running locally: paged sources, passes, the CLI and a compose service | Merged ([#10](https://github.com/jmshelby/photochem/pull/10)) |
| 3 | On AWS: the crawl Lambda, a full backfill on a preview, the prod schedule | Merged ([#11](https://github.com/jmshelby/photochem/pull/11)) |
| 4 | Redfin removed, instead of turned on ([why](../sources.md#redfin-removed)) | In review |

This is a prototype's crawler: its job is to get enough real homes in to build and show the app. Fresher data, a second
source and more hardening can wait until that's proven.

## Required behaviours

### Regions, not town lists

- A region is defined once by its geometry: a center and radius, or a polygon. `denver-metro` in
  `backend/resources/areas.edn` already has a center of [-104.99, 39.74] and a 45 km radius.
- The crawler works out its own search units inside the region. Nobody lists the 20 towns.
- Sources cap results per search (such as Realtor's offset window), so units have to be small
  enough to stay under the cap. A box over it is split into quadrants, for every source (`crawl/region.clj`, `crawl/runner.clj`).
- The area presets in `areas.edn` stay for the UI and session filters, but crawling no longer depends on them.

### Two kinds of run

- **Initial (backfill) run.** It discovers every listing in the region and fetches full details and photo lists.
  - It is long (about 10k listings at polite rates) and must be **resumable**: it records progress per search unit,
    survives failures and timeouts, can be spread over several nights, and a restart continues where it stopped.
  - The region is marked `backfilled` once every unit has completed once. Adding another region later works the same
    way.
- **Incremental runs.** They run on a schedule (suggested: every few hours for "what's new or changed", plus a daily
  full inventory pass) and do the least work possible, as described next.

### Avoiding duplicate work

- **Inventory pass.** A cheap, ids-only sweep of each search unit asks the source for just
  `id + last_update_date + status + price`. The probe confirmed Realtor's GraphQL supports this, at about 110 bytes
  per listing, so a full metro inventory is about 50 requests. Each result is compared against what we have:
  - **an unknown id**: fetch full details (a new listing);
  - **a known id with a newer `last_update_date`, or a changed price or status**: refetch details;
  - **unchanged**: only bump `last_seen`. No detail fetch, and no other writes.
- **Watermark.** The probe confirmed Realtor can sort by `last_update_date` descending, so a frequent "changed since
  the last watermark" query can stop paging at the first listing older than the watermark.
- **Photos.** Re-crawling a known listing creates photo records only for photo URLs we don't already have (the `URL#`
  guard).
  - Photos dropped from a listing are marked `removed` and kept out of comparisons, not deleted.
  - When a listing changes, its photo set is re-checked against the 20-photo cap.
- **Cross-source.** The same home from two sources merges into one property, using the existing `merge.clj`
  cascade: source id → MLS key → normalized address → ~30 m near-match. That way neither source's photos are
  stored twice. Photos also dedupe by content in iteration 3.

### Removals, kept simple

- Every listing seen in an inventory gets `last_seen` bumped.
- A scheduled mark-stale (today's `admin mark-stale --days 3`) sets `off_market` on active properties not seen for N
  days (configurable, default 3). N days spans many runs, so a few failed runs don't cause false removals.
- The run records flag any search unit that hasn't had a successful inventory for close to N days.
- Off-market homes leave discovery pools but stay in the table, so existing sessions and results keep working. A home
  that reappears becomes active again.
- There's no confirmation lookup and no retention purge. Iteration 6 can add a purge if the table grows.

### Operations

- **Run records.** Every run records what it did:
  - search units done and failed;
  - listings new, changed, unchanged and marked off market;
  - requests per host;
  - duration.
- **Visibility.** "Last successful inventory per unit" and "is the region backfilled" are visible from the admin CLI.
  Whether they're also on `/api/stats` follows iteration 4's TBD on admin endpoints.
- **Politeness.** Per-host politeness carries over, whatever the orchestration: the configured requests per second
  (`config.edn :crawl :rate`, 0.5 rps for Realtor), backoff on 429/5xx, and stopping a source after repeated
  403s (`crawl/http.clj`).
- **No overlap.** Runs never overlap for the same source and region.
- **Fallback.** If a source starts blocking AWS IPs, that source's runs can execute on hq-mine-1 instead: the same code,
  writing to DynamoDB with the `photochem` role. All the behaviours above stay the same. Document how to switch.

## Out of scope

Photo downloads, classification, the UI, regions beyond Denver metro (the design should allow more), and Zillow.

## Goal posts

1. **Backfill.** From an empty preview table, a Denver metro backfill completes (across several invocations or nights
   if needed). The listing count is within a few percent of the sources' reported totals for the region, and every
   listing has at most 20 photo records.
2. **Resumable.** Kill a backfill midway and restart it. It continues without refetching completed units (check the
   request counts).
3. **Idempotent.** An incremental run right after the backfill fetches 0 details, creates 0 properties and 0 photos,
   and only updates `last_seen`.
4. **Change detection.** With a fixture (or a real listing whose price changed), an incremental run refetches exactly
   the changed listings.
5. **Removals.**
   - With fixtures, 3 known listings missing from inventories for more than N days become `off_market` and leave the
     pool query.
   - A unit without a successful inventory for N−1 days shows up as a warning.
   - A listing that reappears goes back to active.
6. **Unattended.** On prod, scheduled runs go 7 days with no manual action, and new listings appear within the
   incremental interval.
7. **Politeness.** Per-host request rates in the run records never exceed the configured rates.
8. **Cost.** Run records include request and write counts, and this doc records the observed cost per day of
   continuous sync.

## Design

Chosen 2026-12-17, after [probing Realtor again](crawl-probe.md#second-probe-2026-12-17). The probe changed the size of the
problem: Realtor takes a polygon, so a metro inventory is about 80 requests, and its details come 100 homes per request, so a
backfill is the first inventory and takes minutes, not nights. Step Functions (the earlier suggestion) and SQS page chaining
were dropped: both are built for long runs, and both would split the crawl's logic from the code that runs locally.

### One scheduled Lambda per source

`photochem-<stage>-crawl` wakes every 15 minutes from 09:00 to 10:45 UTC, each day (only prod has the schedule). What it does depends only on
the source's saved state and the time (`crawl/plan.clj` `due`):

1. Blocked by repeated 403s within the last 6 hours: nothing.
2. The region is backfilled, changes passes are on for the source (`:changes?`, now off), and no pass has synced it for 3 hours: a changes pass. It
   goes before an unfinished inventory, so a box that keeps failing can't hold up the changes.
3. An inventory started in the last 44 hours is unfinished: continue it.
4. No inventory has started in the last 44 hours: start one. An unfinished one older than that starts again.
5. Otherwise nothing, and no run record.

So realtor gets one full inventory every other day, usually done in the first wake-up or two; the rest of the window, and
the next day's, are for finishing one that failed or ran long. Until 2026-12-26 the plan was a wake-up every 15 minutes all
day, a changes pass every 3 hours and a daily inventory. A prototype doesn't need homes that fresh, and this costs less
([estimates](#measured-fill-in-when-done)). It has to be the inventory that stays: only an inventory notices homes that left the market. To get
the old schedule back, change the rule in `infra/lib/stage-stack.ts`, and `:changes?` and `:inventory-every-hours` in `config.edn`.

It stops starting work 2 minutes before its 15-minute timeout and saves progress after every box, so the next wake-up picks
up anything unfinished. A lease per source (`LEASE#<source>`) keeps two runs of one source from overlapping, whether they're
on Lambda, a laptop or hq-mine-1, which also keeps the request rate per host right.

### Passes

- **Inventory.** The region (any center and radius in `areas.edn`) is a box, split as a quadtree: a box with more listings
  than the source can page through (2,000 for Realtor) is split in four, and the split is remembered
  (`UNIT#<path>` items), so later passes don't repeat it. Listings outside the region's circle are ignored. After the last
  box: `backfilled_at` is set the first time, and stale homes are marked.
- **Changes.** Realtor only, and off for now. Pages the whole region newest-first by `last_update_date` and stops at 1 hour before the start
  of the last successful pass.
- **Comparing.** Both passes compare each listing to its stored source listing by `version` (Realtor's `last_update_date`),
  price and status. Unknown or different: fetch details (100 per request on Realtor) and
  `upsert-listing!`. The same: `touch-property!` only moves `last_seen`. If that returns a home that's `off_market`, its
  details are fetched again, which brings it back.
- **Duplicates.** Realtor lists some homes twice with different update dates. Only the newest entry per home counts,
  otherwise those homes would look changed on every pass. Listings the crawler skips (land, no photos) are skipped in the
  inventory too, for the same reason. Both sides have to agree: the first local run found a home whose newer listing is
  land (so its details now pick the newest listing worth storing), and homes without photos have a `photo_count` of
  null, not 0.
- **Failures.** A box that fails is recorded on the box and retried on the next wake-up. A listing that fails is counted and
  skipped, so one bad listing can't hold up its box.

### Removals

Stale marking runs right after a completed inventory, for homes for sale (active, pending or contingent) not seen for 3 days.
A home is only marked when at least one of its own sources completed an inventory that started in that time
(`inventory_complete_from`), so a source that's blocked for a week can't empty the pool. `mark-off-market!` leaves a home that was seen while it ran.

### Photos

`merge/photo-changes` decides what a crawl does to a home's photos. A photo belongs to the listing that stored it (`source`
and `source_id`):
- photos still in the listing stay, updated if their position, tags or title changed;
- new photos only fill the room left under the cap (20), counting other listings' photos, preferring interiors;
- photos the listing dropped get `removed_at`, leave GSI3 and are hidden by `property-photos`. They keep their status, so a
  photo that returns is restored as it was.

### Running it

- Locally: `docker compose run --rm crawler run --region parker` (a small region) against the emulator. `--pass
  inventory` or `--pass changes` runs that pass whether it's due or not; `status` and `mark-stale --days N` are the
  other commands. Outside Docker it's `clojure -M:crawl` in `backend/`.
- Against a stage, from a laptop or hq-mine-1: the same CLI with `PHOTOCHEM_STAGE=<stage>` and credentials from
  `aws configure export-credentials --profile photochem --format env`. Those last at most an hour, so an unattended fallback
  on hq-mine-1 would need a key of its own; set that up only if a source starts blocking AWS.
- On AWS: `photochem-<stage>-crawl` (alias `live`) takes `{"source", "region", "pass", "dry_run"}`, all optional; the
  prod schedule sends `{"source": "realtor"}`. `dry_run` says what's due and crawls nothing, and the Lambda does one at
  startup, before SnapStart's snapshot, so a deploy fails if the crawler can't load or read its table. A failed run is
  thrown after it's recorded, so it counts in the function's `Errors` metric; there are no retries, because the next
  wake-up continues anyway. A preview has no schedule: invoke it by hand (see [infra](../../infra/README.md)).
- `crawler status` shows each box's last completed inventory, whether the region is backfilled, and the boxes without a
  successful inventory for 2 days.

## Measured (fill in when done)

- Parker locally (2026-12-18, `parker` = 8 km, one box): the first inventory stored 670 homes and 12,332 photo records in
  29 s from 11 requests, at 26 requests a minute (the limit is 30). The next inventory made 4 requests, fetched no
  details and only moved `last_seen` on all 671 homes. A changes pass right after made 1 request. This was the first
  crawl with the Java HTTP client, and Realtor served it like the probe's Python client.

- Denver metro backfill on a preview (2026-12-19, `pr-11`, from Lambda): one wake-up of 12 min 35 s. 233 requests to
  Realtor, all 200, at 18.6 a minute, over 22 boxes. 12,924 homes: 12,887 created and 31 merged into a home already
  stored, with 239,161 photo records, at most 20 per home. Realtor serves the Java client from AWS too.
  - 6 listings failed on DynamoDB throttling, 4 tries each, and were stored by the next inventory. The cause was the new
    table itself, not a hot key. CloudWatch counts 9,477 throttled writes, all on the base table
    (`WriteKeyRangeThroughputThrottleEvents`) and none on an index. A new on-demand table starts at about 4,000 writes a
    second over a few partitions of 1,000 each, and a home costs 88 write units, stored in bursts of up to 100 homes.
  - The throttling stopped after 7 minutes, and the busiest minute came 4 minutes later (163,122 write units) with none,
    which fits DynamoDB splitting the partitions as the load grew. So it's a cost of a table's first backfill only.
  - GSI3 keeps all pending photos under one partition key (`PSTATUS#pending_download`), which takes at most 1,000 writes a
    second. The backfill peaked at 35,304 in a minute there, unthrottled. Split the key if something ever writes photo
    statuses faster than that.
  - The client now tries a call 10 times (`:store :max-attempts`), without the SDK's retry budget.
- A second inventory right after: 103 requests over two wake-ups, 12,905 homes touched, 18 fetched (7 created: the 6
  that had failed and 1 new home; 11 changed). One box failed on a DynamoDB 500, 4 tries in a row, and the next wake-up
  finished it in 11 requests. DynamoDB returned 52 of those to `UpdateItem`, all within one minute: a fault on its side.
- Denver metro backfill on prod (2026-12-27, the first scheduled window after the merge): one wake-up of 12 min 5 s. 220
  requests, all 200, at 18.3 a minute, over 22 boxes. 12,090 listings, 12,056 homes (34 merged into a home already
  stored), 222,976 photo records, at most 20 per home, no failures on a new table. That's 7% fewer homes than on
  2026-12-19; the next inventory (2026-12-29) will show whether that's the holidays. The other wake-ups of the window found
  nothing due, in about 2 seconds or less.
- Incremental run duration (typical): …
- Cost: the backfill was about $1.05 of DynamoDB writes, and the inventory after it $0.034 (54,440 write units).
  - Estimates for a month: about $1.10 with an inventory every other day, $1.80 daily, and $2 with the first plan. They
    assume about 1,000 changed homes a day, which is a rough guess.
  - DynamoDB's free throughput is only for provisioned tables, so on-demand writes are billed from the first one. Lambda,
    logs and table storage stay within the free tier.
- Cost per day of continuous sync: …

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

The [crawl probe](crawl-probe.md) showed Realtor.com and Redfin answer normally from AWS, so the crawler runs in AWS.

## Required behaviours

### Regions, not town lists

- A region is defined once by its geometry: a center and radius, or a polygon. `denver-metro` in
  `backend/resources/areas.edn` already has a center of [-104.99, 39.74] and a 45 km radius.
- The crawler works out its own search units inside the region. Nobody lists the 20 towns.
- Sources cap results per search (Realtor's offset window, Redfin's `num_homes` of 350), so units have to be small
  enough to stay under the cap. Redfin already handles this by splitting a bbox into quadrants when the cap is hit
  (`sources/redfin.clj` `search-bbox`). The same adaptive splitting is the model for every source.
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
- **Cross-source.** The same home from Realtor and Redfin merges into one property, using the existing `merge.clj`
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
  (`config.edn :crawl :rate`, 0.5 rps Realtor, 0.4 Redfin), backoff on 429/5xx, and stopping a source after repeated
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

## Suggested approach (non-binding)

- **Orchestration.** One Step Functions execution per run, with a source's pages serialized and `Wait` states sized
  to the host's rate. That gives exact politeness, per-source retries and a visible history, at about 600 state
  transitions per metro pass (inside the free tier). The alternative is SQS-only page chaining with `DelaySeconds`
  and capped concurrency.
- **Source interfaces.** Split each source's lazy `p/search` into a page-at-a-time `search-page [src query cursor]`
  plus an ids-only `inventory-page`. Keep the lazy seq as a wrapper for the CLI and tests.
- **Realtor search units.** Check whether Realtor's GraphQL accepts a bbox or boundary. If it doesn't, derive the
  region's zip codes from a zip-centroid dataset filtered by the region's geometry, and split further only for zips
  over the cap.
- **Merge.** Already done in [iteration 1](iteration-1-foundation.md): `store/upsert-listing!` merges across sources in one
  transaction. Still to add here: the inventory's `last_seen` bump, marking dropped photos `removed`, and re-checking the
  20-photo cap when a known listing changes.
- **Tests.** The recorded Realtor fixture (`backend/test/resources/fixtures/realtor-parker.json`) plus hand-made inventory
  fixtures can drive goal posts 3–5 on the local emulator with no network.
- **Local admin.** `AWS_PROFILE=photochem PHOTOCHEM_STAGE=pr-<n> photochem crawler ...` starts a run, or runs it
  inline with `--local`, which is also the hq-mine-1 fallback. `admin purge --run-tag` uses GSI2.

## Measured (fill in when done)

- Backfill duration and request counts: …
- Incremental run duration (typical): …
- Cost per day of continuous sync: …

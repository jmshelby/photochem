# Iteration 3: Comparable rooms, then photo download

This iteration is split. 3a goes first because [iteration 4](iteration-4-api-ui.md) needs it. 3b, everything from
[Goal](#goal) on, waits: iteration 4 has CloudFront cache photos that are fetched from Realtor on first view, and 3b is worth
building only if that is too slow or Realtor starts refusing.

## 3a: Comparable rooms from tags

- `taxonomy/comparable-category` says which room a photo can be compared in going by its tags alone. Bedrooms and bathrooms need
  the model ([iteration 5](iteration-5-classification.md)) and never count here.
- The crawler stores a home's `comparable_categories` in the same transaction as its photos, so the two always agree.
- For a home that didn't change, the crawler only updates `last_seen`. So homes stored before this need one pass of
  `{"rollup": true}` to the crawl Lambda. It crawls nothing and is safe to repeat. It's also what to run after changing the taxonomy.
- Before the rollup, a scan of prod (2026-12-27) counted 7,771 of 9,999 active homes with at least 3 comparable categories, and
  108,310 photos usable in comparisons.

Measured on prod (2026-12-28): the rollup went through 12,056 homes and updated 11,387 of them. 7,771 of 9,999 active homes have at
least 3 comparable categories, exactly what the scan had counted. A second rollup changed nothing.

## Goal

Every photo record the crawler creates gets its image fetched once, stored in S3, deduplicated, and labelled from the
source's own room tags wherever those tags decide the category. A property whose tag-decided rooms reach
`min-categories` (3, `config.edn :discover`) becomes comparable, which is what [iteration 4](iteration-4-api-ui.md)
needs.

This runs on its own, decoupled from the crawler. It finds work by querying for photos that need it, feeds a queue,
and workers drain the queue.

## From iteration 2

- A photo the listing dropped has `removed_at` (and is out of GSI3), whatever its status. A worker must not put it back on the
  queue: check `removed_at` before writing a status, and don't download or classify it. `property-photos` already hides it.
- `comparable_categories` is recomputed from the photos that aren't removed whenever the crawler stores a home (3a).
- Photos record the listing that stored them (`source`, `source_id`).
- `admin purge --run-tag` moved here from iteration 2, because purging a home has to delete its S3 objects too.

## Required behaviours

- **Finding work.** Photos in `pending_download` (GSI3 `PSTATUS#pending_download`) are picked up both by a periodic
  catch-up on a schedule and by a nudge when a crawl run finishes, so new listings don't wait for the next schedule.
  Each photo is enqueued at most once at a time. A repeat query doesn't double-enqueue photos already in flight (for
  example, a `queued_at` mark that expires).
- **Priority.** Active properties first, and within a property interior-tagged photos first, so homes become
  comparable as early as possible during the backfill (about 200k photos).
- **Download everything** within the 20-photo cap, including floorplans, aerials and every exterior, so later features
  can use them.
  - Categories that are never compared (`taxonomy/never-compare`) still never appear in comparisons.
  - The one exception: don't fetch photos of a property that has already left the market by the time its download
    comes up.
- **Storage.** The S3 key is the content sha (`photos/<sha[0:2]>/<sha>.jpg`, the existing `photos/store.clj` scheme),
  so identical bytes are stored once across listings and sources.
  - The stored size follows today's `:large` (1280 px).
  - The bucket is private (CloudFront-only access comes in iteration 4) and lifecycles to Intelligent-Tiering.
- **Dedupe.** Both exact (sha) and near-duplicate (dHash Hamming distance within a property, as
  `photos/downloader.clj` does now). A near-duplicate is marked `duplicate_of` and never shows twice for one property.
- **Tag classification, inline.** The `source-tags` step (`classify/backends/source_tags.clj`, using
  `taxonomy/realtor-tags` and its `:decides?` flag) runs right after the download.
  - The photo becomes `classified` (the tag decided) or `needs_model`. `needs_model` covers bedroom and bathroom
    subtypes and ambiguous tags.
  - The property's `comparable_categories` already follows its tags (3a). A photo dropped as a duplicate has to leave it.
- **Politeness and failures.**
  - A per-host rate limit for the photo CDN (`rdcpix.com`): configurable, starting at 2 rps.
  - Retries with backoff. A 404 or 410 marks the photo `gone`, and repeated failures go to a DLQ.
  - A sweep re-enqueues photos stuck in flight, like today's `photos/sweep.clj`.
- **Cleanup.** When a property is purged (`admin purge`, or a retention purge from iteration 6), its photo records go.
  Its S3 object is deleted only when no other photo references that sha (the `SHA#` guard holds the references).

## Out of scope

Model classification ([iteration 5](iteration-5-classification.md)) and serving photos (iteration 4).

## Goal posts

1. After the iteration 2 backfill, every `pending_download` photo ends `classified`, `needs_model`, `gone` or
   `duplicate` within the expected time (recorded below). Nothing is left in flight after a sweep.
2. The S3 object count equals the number of distinct shas. Re-running the enqueue query adds 0 messages.
3. A planted duplicate (the same listing through two sources) stores one object, and the near-duplicate is
   marked.
4. Tag-decided photos are classified without any model call. The number of properties with at least 3 comparable
   categories is recorded; it should be most Realtor listings.
5. Floorplans, aerials and exteriors are stored and labelled, and none show up in comparison pairs.
6. The DLQ is empty, or holds only explained permanent failures, and the photo CDN request rate never goes over the
   configured rate.
7. Purging a smoke run deletes its unique S3 objects and keeps the shared ones.

## Suggested approach (non-binding)

- An SQS download queue with a DLQ, and a downloader Lambda in Clojure that reuses the `store.clj` image helpers for
  sha and dHash.
- EventBridge Scheduler for the catch-up, with the crawl-run-finished event as the nudge.
- Per-host rate limiting through the event source mapping's maximum concurrency, or one queue per host.
- Also store a 480 px copy for classification and mobile, since classification already resizes to 480
  (`classify/vlm.clj`).

## Measured (fill in when done)

- Backfill duration (~200k photos): …
- S3 storage after backfill: …
- Comparable properties after tags only: …

# Crawl probe: do the listing sources answer AWS IPs?

Probed 2026-12-15, to decide whether the crawler can run on Lambda or has to run from home (hq-mine-1).

**Result: yes.** Realtor.com and Redfin answered every request from Lambda in `us-east-1` and `us-west-2`
exactly like they do from home: same status codes, same response sizes, no captcha or block markers. The
crawler can run in AWS. The home fallback stays documented in iteration 2 in case that changes.

## How it was run

A throwaway Python Lambda (`photochem-probe`, stdlib only, tagged `project=photochem`) sent the same requests
and headers as the crawler, for Parker, CO. It ran three times per region, 20
seconds apart, plus once from home as a baseline. The function, its log groups and its role were deleted
afterwards. The script is [crawl-probe.py](crawl-probe.py). Run it with `python3 crawl-probe.py` to re-probe from any
machine, or zip it as `probe.py` and deploy it as a Python Lambda (handler `probe.handler`, 90 s timeout) to re-check from AWS.

Requests made each time:
1. Realtor GraphQL `home_search`: a full page with photos and tags (50 results).
2. Realtor GraphQL, ids-only "inventory" query: `property_id status list_price last_update_date`, 200 results.
3. Realtor GraphQL sorted by `last_update_date desc`.
4. One Realtor photo (`rdcpix.com`, 1280 px).
5. Redfin `stingray/api/gis` for a bbox around Parker (the same params as `fetch-bbox`, cap 350).
6. One Redfin photo (`ssl.cdn-redfin.com`).

## Results

| Request | Home | us-east-1 (×3) | us-west-2 (×3) |
|---|---|---|---|
| Realtor search page | 200, 277 KB, total 671 | 200, 277 KB, 362–994 ms | 200, 277 KB, 237–405 ms |
| Realtor ids-only inventory (200) | 200, 22 KB | 200, 22 KB, ~300–400 ms | 200, 22 KB, ~250–280 ms |
| Realtor sorted by `last_update_date` | 200, works | 200, works | 200, works |
| Realtor photo | 200, 391 KB | 200, 16–95 ms | 200, 44–78 ms |
| Redfin gis | 200, 1 MB, 350 homes | 200, 350 homes | 200, 350 homes |
| Redfin photo | 200, 157 KB | 200 | 200 |

No response contained captcha, PerimeterX, Cloudflare or "access denied" markers.

The Redfin rows only show that it answered. Its homes weren't checked against the box, and a later trial found that it
ignores the box, so [Redfin was removed](../sources.md#redfin-removed), from the script too.

## Useful findings for iteration 2

- **The ids-only inventory query works.** It costs about 110 bytes per listing, so the whole Denver metro inventory
  (≈10k listings) is about 50 requests and about 1 MB, compared to about 55 MB for full pages with photos.
- **Sorting by `last_update_date` works**, so incremental runs can page newest-first and stop at the last watermark.
- **Realtor's results cap needs care.** Parker alone has 671 listings, and the metro is much bigger, so search
  units have to stay under the source's offset window. Redfin hit its 350 cap on a single Parker bbox, which is why
  `search-bbox` already splits into quadrants.

## Second probe, 2026-12-17

About 20 requests from home, with the crawler's headers, to choose iteration 2's design. All against the Denver metro region
(center `[-104.99, 39.74]`, 45 km).

- **Realtor accepts a shape.** `home_search(query: {boundary: {type: "Polygon", coordinates: [...]}})` and
  `nearby: {coordinates: [lng, lat], radius: "28mi"}` both work, so no zip list is needed. The region's bounding box held
  15,389 listings for sale (13,991 of them houses, condos, townhomes or multi-family).
- **Limits.** `limit` at most 200, `offset` at most 10,000 (errors past either). A box over 10,000 has to be split.
- **Details by id.** `query: {property_id: [ids]}` returns full listings with photos and tags. 200 ids returned 204 rows,
  cut off at 200 (some homes have two listings), so ask for 100 at a time. 1.3 MB and under 1 s for 200.
- **Duplicates.** 17 of 982 homes in one box appeared twice, as two listings with different `listing_id` and
  `last_update_date`.
- **Inventory fields.** `photo_count`, `description { type }`, coordinates, price and `last_update_date` were present on every
  one of 1,000 entries. About 200 listings changed in the 9 hours before the probe.
- **Sorting.** `sort: [{field: last_update_date, direction: desc}]` needs the field unquoted. Requests without
  `operationName` are refused with `Required parameter is missing`.

## Caveats

- These were a handful of polite requests. A sustained crawl at the configured rates (0.5 rps Realtor, 0.4 rps
  Redfin) is a different load pattern, and sites can start blocking at any time. Iteration 2 keeps the 403 circuit
  breaker and the hq-mine-1 fallback for that reason.
- Lambda's egress IP stayed the same within each region across the runs. Long crawls may move between IPs. That's
  probably fine, but worth watching.
- The probe used Python's HTTP client; the crawler uses Java's (hato). TLS fingerprints differ, so re-check on the
  first real crawl in iteration 2. Checked from home on 2026-12-18: [the Parker run](iteration-2-crawler.md#measured-fill-in-when-done)
  got only 200s. From Lambda is still to check, in iteration 2's third PR.

# Listing sources

Sources implement `photochem.sources.protocol/Source` and are registered in
`photochem.sources.registry`. A source answers three questions about a box `[west south east north]`, for the
[crawler](aws/iteration-2-crawler.md#design):
- `inventory-page`: the homes for sale in it, a page at a time, each as a small entry (id, version, price, status,
  location), with how many the box holds, so the crawler knows when to split it;
- `changes-page`: the same, most recently changed first, or nil if the source can't;
- `listings`: the full listings of some entries.

Run one source at a time: `docker compose run --rm crawler run --source realtor --region parker`.

| Source | How | Photos | Room tags | Notes |
|---|---|---|---|---|
| `realtor` (primary) | `realtor.com/frontdoor/graphql` (GetHomeSearch) over a polygon, newest change first, 200 per page; listings 100 per request by `property_id` | full list, sizes via URL suffix | yes, per photo | Version is `last_update_date`. Lists changes. Boxes split above 2,000 homes. Rate 0.5 req/s by default |
| `redfin` | `redfin.com/stingray/api/gis` over a box, the whole box in one request with every listing's fields | URLs derived from `dataSourceId`/`mlsId`/photo ranges: no per-listing request | no → classified by the model | Version is a hash of the listing. Can't list changes. Boxes split at the 350-home cap. Builder floor-plan listings are skipped |
| `zillow` | deferred | | | Needs a TLS-impersonating fetch sidecar (plain clients get 403) |
| homes.com | not supported | | | Cloudflare 403 |
| RentCast | not supported | none | | Free tier has no photo fields |

## Cross-source merging (`photochem.merge`)
A listing is attached to an existing property by, in order:
1. its own `{source, source_id}`,
2. the `mls_key` (MLS name + id),
3. the normalized address (`123 n main st unit 4|80134`),
4. a geo fallback: another source's property within 30 m with the same house number and unit, and no conflicting MLS number.

Field precedence is `realtor > redfin > zillow`. A lower-precedence source only fills fields the property doesn't have yet. `last_seen` is always refreshed.

Photos: `--max-photos-per-listing` counts photos already stored from other sources (they're mostly the same MLS photos). Whichever source crawls a home first supplies most of its photos, so crawl `realtor` first to keep its room tags. Downloaded duplicates (dHash within Hamming 6 on the same property) are marked `duplicate` and never classified.

## Incremental re-crawls
The crawler compares every entry with the listing it stored from it, and fetches details only for new and changed
homes; unchanged ones only get `last_seen` moved. Photos a listing dropped are marked removed, and new ones only fill
the room left under 20. After each complete inventory, homes for sale that nobody has seen for 3 days go `off_market`
and leave new search pools; `crawler mark-stale --days N` does the same by hand. A home that's listed again comes back.

# Listing sources

Sources implement `photochem.sources.protocol/Source` and are registered in
`photochem.sources.registry`. Pick one or several per crawl: `crawler --source realtor,redfin --area denver-metro`.

| Source | How | Photos | Room tags | Notes |
|---|---|---|---|---|
| `realtor` (primary) | `realtor.com/frontdoor/graphql` (GetHomeSearch), paged by offset | full list, sizes via URL suffix | yes, per photo | Supports `--area`, `--location`, `--zip`. Rate 0.5 req/s by default |
| `redfin` | `redfin.com/stingray/api/gis` over a bbox (named areas → bbox from center/radius); boxes that hit the 350-home cap are split into quadrants | URLs derived from `dataSourceId`/`mlsId`/photo ranges: no per-listing request | no → classified by the model | Supports `--area` and `--bbox`. Builder floor-plan listings are skipped |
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
Re-running a crawl updates prices, status and `last_seen`, and only enqueues photos it hasn't seen.
`admin mark-stale --days N` marks active homes that no crawl has seen for N days as `off_market`, which removes them from new search pools.

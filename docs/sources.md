# Listing sources

Sources implement `photochem.sources.protocol/Source` and are registered in
`photochem.sources.registry`. A source answers three questions about a box `[west south east north]`, for the
[crawler](aws/iteration-2-crawler.md#design):
- `inventory-page`: the homes for sale in it, a page at a time, each as a small entry (id, version, price, status,
  location), with how many the box holds, so the crawler knows when to split it;
- `changes-page`: the same, most recently changed first, or nil if the source can't;
- `listings`: the full listings of some entries.

Realtor.com is the only source, and enough for the prototype. The protocol, the registry and the merging below stay, so
another one can be added if we decide to switch or combine: implement `Source`, add it to the registry, to
`config.edn :crawl :sources` (and a rate for its host), and to the requires of `aws/handlers/crawl.clj`. A new source
also needs its own schedule in `infra/lib/stage-stack.ts`.

Run it with `docker compose run --rm crawler run --source realtor --region parker`.

| Source | How | Photos | Room tags | Notes |
|---|---|---|---|---|
| `realtor` (primary) | `realtor.com/frontdoor/graphql` (GetHomeSearch) over a polygon, newest change first, 200 per page; listings 100 per request by `property_id` | full list, sizes via URL suffix | yes, per photo | Version is `last_update_date`. Lists changes. Boxes split above 2,000 homes. Rate 0.5 req/s by default |
| Redfin | removed 2026-12-27 | | no | See [below](#redfin-removed) |
| Zillow | not supported | | | Needs a TLS-impersonating fetch sidecar (plain clients get 403) |
| homes.com | not supported | | | Cloudflare 403 |
| RentCast | not supported | none | | Free tier has no photo fields |

### Redfin, removed

It was only meant as a fallback. A trial of Parker on 2026-12-27 showed two reasons not to turn it on:
- `redfin.com/stingray/api/gis` no longer respects the `poly` box. It answers 200, with the homes of some place it picks
  itself: a box in Arvada returned exactly what a search for the city of Denver does, and the box of the whole metro
  returned 43 homes, mostly in Sedalia. Price and property type filters were ignored too. Paging (`start`, `page_number`)
  and `num_homes` up to 1,000 worked, so searches by city or county might, with a list of places to keep.
- It adds little: 349 of the 362 homes it stored were already there from Realtor. Of the other 13, 4 were duplicates that
  didn't merge (condo units written differently, "Unit 7-203" for "Unit 203"), and 9 may have been new. Its photos have no
  room tags, so each would need the vision model.

The code is in git before this date (`sources/redfin.clj`).

## Cross-source merging (`photochem.merge`)
A listing is attached to an existing property by, in order:
1. its own `{source, source_id}`,
2. the `mls_key` (MLS name + id),
3. the normalized address (`123 n main st unit 4|80134`),
4. a geo fallback: another source's property within 30 m with the same house number and unit, and no conflicting MLS number.

Field precedence is `merge/source-precedence`: realtor first. A lower-precedence source only fills fields the property doesn't have yet. `last_seen` is always refreshed.

Photos: `--max-photos-per-listing` counts photos already stored from other sources (they're mostly the same MLS photos). Whichever source crawls a home first supplies most of its photos, so crawl `realtor` first to keep its room tags. Downloaded duplicates (dHash within Hamming 6 on the same property) are marked `duplicate` and never classified.

## Incremental re-crawls
The crawler compares every entry with the listing it stored from it, and fetches details only for new and changed
homes; unchanged ones only get `last_seen` moved. Photos a listing dropped are marked removed, and new ones only fill
the room left under 20. After each complete inventory, homes for sale that nobody has seen for 3 days go `off_market`
and leave new search pools; `crawler mark-stale --days N` does the same by hand. A home that's listed again comes back.

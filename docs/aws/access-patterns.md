# Access patterns

Every place the archived app read or wrote MongoDB, next to the DynamoDB key or index that serves it. It's the check that
the table's keys cover the whole app before later iterations build on them.

Key layouts are in `backend/src/photochem/store/keys.clj`, and the indexes in `backend/resources/table.json`. Call sites are
under `archive/local-2026/src/photochem/`. In the last column, a function name is in `photochem.store` today; a number is the
iteration that ports it.

Two rules explain most of the table:

- **Direct reads are strongly consistent; index reads aren't.** Anything a visitor does step by step (sessions, comparisons,
  answers) uses direct keys.
- **A `Scan` is fine for rare admin commands.** A full metro table is a few hundred MB, so one scan costs less than a cent.

## Listings (`merge.clj`)

| Call site | What it does | Served by | Now |
|---|---|---|---|
| `merge.clj:54` | Home within 30 m from another source | GSI4 `NEAR#<geohash7>`, the 1–4 cells touching the circle, then exact distance | `upsert-listing!` |
| `:65` | Property of a known source listing | `SRC#<source>#<id>` | `upsert-listing!` |
| `:66`, `:68` | Property by MLS key, by address | Guards `MLS#…`, `ADDR#…` | `upsert-listing!` |
| `:101` | Property by id | `PROP#<id>` / `META` | `property-by-id` |
| `:103`, `:108`, `:125` | Upsert property, source listing, photos | One transaction, conditioned on the property's `rev` and the guards | `upsert-listing!` |
| `:116` | Photos from other sources | Query `PROP#<id>` / `PHOTO#` | `property-photos` |

## Discovery sessions (`discover/session.clj`, `api/visitor.clj`)

| Call site | What it does | Served by | Now |
|---|---|---|---|
| `session.clj:56`, `:60`, `:78` | Pool preview counts, pool sample | GSI1 `GEO#<geohash4>` with the price range on the sort key; other filters, counts and sampling in code | `find-pool`, 4 |
| `:91` | Create session | `VIS#<visitor>` / `SESS#<id>` | `create-session!` |
| `:97` | Session of this visitor | Same key | `get-session` |
| `:257` | A visitor's sessions, latest first | Query `VIS#<visitor>` / `SESS#`, sorted in code | `list-sessions` |
| `:246`, `:253` | Finish, delete (soft) | Same key | `update-session!` |
| `:117`, `:197`, `:200` | Comparable photo, exterior photo of a home | Query `PROP#<id>` / `PHOTO#`, filtered in code (at most about 20) | `property-photos`, 4 |
| `:139` | Pending comparison | `SESS#<session>` / `CMP#<id>` | `pending-comparison` |
| `:162`, `:163` | Add a comparison | One transaction with the session and the `TOKEN#` guard | `add-comparison!` |
| new | Queue the comparison after the pending one, so its photos load early | Same transaction, conditioned on the pending comparison | `queue-comparison!` |
| `:173`, `:177`, `:186` | Answer it, once | One transaction, conditioned on the session's pending comparison | `record-choice!` |
| `:206` | All answers of a session | Query `SESS#<session>` / `CMP#` | `session-comparisons` |
| `:225` | Property for a result card | `PROP#<id>` / `META` | `property-by-id` |
| `:272` | Comparison behind an image URL | Guard `TOKEN#<token>`, then its key | `comparison-by-token` |
| `visitor.clj:44`, `:45` | Create visitor, bump last seen | `VIS#<id>` / `META` | 4 |

## Photos and classification (`photos/`, `classify/`)

| Call site | What it does | Served by | Now |
|---|---|---|---|
| `downloader.clj:30`, `pipeline.clj:107`, `:139`, `routes.clj:14` | Photo by id | GSI2 `PHOTO#<id>`, then its key. Queue messages should carry the property id too, which skips the index | `photo-by-id` |
| `downloader.clj:21` | Near-duplicates within a home | Query `PROP#<id>` / `PHOTO#` | `property-photos`, 3 |
| `downloader.clj:42`, `:53`, `:57` | Download result | `PROP#<id>` / `PHOTO#<id>`; a final status also removes the GSI3 attributes | 3 |
| `sweep.clj:19`, `:22`, `:29` | Photos stuck in a status | GSI3 `PSTATUS#<status>`, oldest first | 3 |
| `pipeline.clj:17`, `cli.clj:103`, `:110` | Promoted classifier | `SETTING#promoted-classifier` | `get-setting`, `put-setting!`, `delete-setting!` |
| `pipeline.clj:52`, `:87` | Photo count, comparable categories of a home | Query `PROP#<id>` / `PHOTO#` | `property-photos`, 3 |
| `pipeline.clj:82`, `:83`, `:116` | Store a result, set the active one | `PROP#<id>` / `PHOTO#<id>` | 3 |
| `pipeline.clj:89` | Update `comparable_categories` | `PROP#<id>` / `META`; GSI1 follows. Written with the home's photos by every crawl that changes it | `upsert-listing!`, `refresh-comparable!` |
| `pipeline.clj:99`, `cli.clj:43`, `:78` | Photos by classifier, eval sample, reclassify | `Scan` (admin only) | 5 |

## Crawling and admin (`crawl/runner.clj`, `admin.clj`, `api/routes.clj`)

| Call site | What it does | Served by | Now |
|---|---|---|---|
| `runner.clj:32`, `:67` | Start and finish a crawl run | `RUN#<id>` / `META` | `crawls/start-run!`, `finish-run!` |
| `routes.clj:97` | Latest crawl run | GSI1 `RUNS`, newest first, then its key | `crawls/latest-runs` |
| — | A region's passes per source, and its boxes | `CRAWL#<region>#<source>` / `META`, `UNIT#<path>` | `crawls/state`, `units` |
| — | One crawl of a source at a time | `LEASE#<source>` / `META`, conditioned on its owner and expiry | `crawls/acquire-lease!` |
| — | Stored listings of an inventory page | Batch read of `SRC#<source>#<id>` | `source-listings` |
| — | A listing seen again, unchanged | `PROP#<id>` / `META`, only `last_seen` | `touch-property!` |
| `admin.clj:45` | Mark homes not seen for N days | GSI1 over the region's cells for each status for sale (`last_seen` is in the index) | `stale-properties`, `mark-off-market!` |
| `admin.clj:31`, `:32` | Homes of a tagged run, and their photos | GSI2 `RUN#<tag>`, then query each home | 3 |
| `admin.clj:36` | Is an image still used? | Guard `SHA#<sha>` | 3 |
| `admin.clj:39`–`:41` | Delete a home and everything of it | Its own keys, plus `sources` and `guards` on the property and `URL#` from each photo | 3 |
| `admin.clj:24` | Drop everything | Delete the table (local), or the stage | — |
| `admin.clj:52`–`:57`, `routes.clj:88`–`:94` | Counts by status, category, classifier | `Scan` (admin only) | 4 |
| `routes.clj:101` | Latest properties | `Scan` (admin only) | 4 |
| `routes.clj:109`, `:110` | Property with its photos | Query `PROP#<id>` | 4 |
| `routes.clj:25` | Health | `SETTING#health` | `health/check` |

`system.clj` and `db/indexes.clj` connected and created indexes; `system.clj` and `store/table.clj` do that now.

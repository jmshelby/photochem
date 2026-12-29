# Iteration 4: API and UI on CloudFront

## Goal

Anyone with the link can use photochem end to end on their phone:
- pick an area and filters;
- see a pool preview;
- run a discovery session of blind room comparisons;
- see their top matches, with exteriors and details revealed.

Comparisons are limited to the tag-decided categories from [iteration 3a](iteration-3-photo-download.md#3a-comparable-rooms-from-tags): kitchen,
living room, dining room, laundry, closet and office. Bedrooms and bathrooms arrive with
[iteration 5](iteration-5-classification.md), with no UI change.

## Design

One CloudFront distribution per stage, like Rexoner's `infra/lib/constructs/web.ts`:

| Path | Origin | Cached |
|---|---|---|
| `/*` | The UI, in a private S3 bucket | Until the next deploy |
| `/api/*` | HTTP API, then the API Lambda | No |
| `/img/*` | The same Lambda, which fetches the photo from Realtor | Yes |

- **Photos.** `/img/<token>/<side>` during comparisons and `/img/photo/<id>` on results. Only the Lambda knows the source URL.
  Moving to S3 (iteration 3b) changes only what is behind `/img/*`.
- **Address.** CloudFront's own, one per stage. Prod also has [a domain](../../infra/README.md#prods-domain).
- **Permissions.** CloudFront and API Gateway ARNs carry no name, so the boundary limits them by the `project=photochem` tag. Rexoner's
  resources don't carry a `project` tag, so an untagged resource has to count as not ours.
- **No origin-verify secret.** Everything the API serves is public anyway, and the throttle also covers direct calls.

## Required behaviours

- **Feature parity** with the local app's routes in `api/routes.clj`:
  - areas and the pool preview;
  - sessions (list, create, get, delete);
  - next comparison, answer, finish and results;
  - `/health`.

  The ClojureScript UI in `ui/` works unchanged apart from config. The same-origin rule from
  [verification-log](../verification-log.md) #11 still holds.
- **Comparisons stay anonymous.** Nothing a visitor can see during a session (URLs, image keys, JSON) reveals the
  property's identity or address before results. Today that's the `/img/:token/:side` indirection. Whatever serves
  images on AWS has to keep that guarantee, for example with opaque per-comparison URLs or signed CloudFront URLs,
  never property ids.
- **Visitors.** The anonymous signed visitor cookie and its localStorage fallback (`api/visitor.clj`) keep working
  across refreshes. Each stage generates its own HMAC secret and keeps it in its table. It is never in the repo.
- **Endpoints that aren't for the public.** `/api/properties`, `/api/properties/:id`, `/api/stats` and `/internal/*`
  expose listing identity or internals, so they aren't ported. Admin data is read from DynamoDB with the `photochem` role.
- **Performance.** A comparison step (answer, next pair, both images) should feel instant on a phone. Suggested target:
  p95 under 300 ms for warm API calls, with images from a CDN edge. Cold starts must not break the flow (SnapStart or
  equivalent, measured).
- **No waiting between pairs.** `next` also returns the pair after the current one, chosen before the current answer is known, so
  its photos load early. The UI shows it right after a choice and saves the choice in the background.
- **Static UI.** The built assets (shadow-cljs release, Leaflet) come from CloudFront. Their names aren't hashed, so browsers
  revalidate them and every deploy invalidates the edge cache.
- **Not indexed.** Search engines are asked to stay away (`noindex`).
- **Abuse basics.** Request throttling on the API, so a script can't run up costs. Full hardening is iteration 6.

## Out of scope

Model classification, a custom domain, accounts and logins, an admin UI.

## Goal posts

1. On a phone-sized screen, over the stage's link: create a session in an area with at least `min-pool` comparable homes,
   do at least 20 comparisons, finish, and see ranked results with exteriors and details.
2. Refresh mid-session, and open it in another tab: the place is kept. Clearing cookies but keeping localStorage
   re-adopts the visitor.
3. Anonymity check: across a full session, the network log (HAR) has no property id, address, listing URL or source
   URL before the results.
4. `/api/properties` and `/api/stats` aren't publicly reachable.
5. p95 latency for `next` and `answer` is recorded and meets the target. A cold start is measured and recorded.
6. A preview stage gets its own working link, posted on the PR, and closing the PR removes everything behind it.
7. The ported API test suite (`test/photochem/api_test.clj`) passes against the local emulator.

## Measured

On the preview of the PR, 2026-12-28: Parker (394 comparable homes), 25 comparisons at iPhone size, from Denver.

- `next`: median 125 ms, p90 220 ms, slowest of 27 528 ms. `answer`: median 114 ms, p90 190 ms, slowest of 25 206 ms.
- Cold start: SnapStart restores in 0.4 to 1.2 s.
- First view of a photo: median 0.68 s, slowest 1.6 s. A cached one: under 0.1 s. Median size 168 KB.
- From a tap to the next pair on screen: median 1.0 s, nearly all of it the photos' first view. Since the next pair loads early:
  0.27 s when the visitor looks at a pair for a second or more (0.25 s of it is the highlight), 0.42 s when they don't look at all.

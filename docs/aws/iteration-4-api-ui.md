# Iteration 4: API, UI and custom domain

## Goal

Anyone with the link can use photochem end to end on their phone, at a custom domain:
- pick an area and filters;
- see a pool preview;
- run a discovery session of blind room comparisons;
- see their top matches, with exteriors and details revealed.

Comparisons are limited to the tag-decided categories from [iteration 3](iteration-3-photo-download.md): kitchen,
living room, dining room, laundry, closet and office. Bedrooms, bathrooms and Redfin-only homes arrive with
[iteration 5](iteration-5-classification.md), with no UI change.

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
  across refreshes. The HMAC secret moves to SSM Parameter Store or Secrets Manager and is never in the repo.
- **Endpoints that aren't for the public.** `/api/properties`, `/api/properties/:id`, `/api/stats` and `/internal/*`
  expose listing identity or internals. On a public deployment they have to be closed or admin-only. **TBD:** admin
  CLI only (reading DynamoDB with the `photochem` role), or protected endpoints (a secret header or IAM auth).
- **Performance.** A comparison step (answer, next pair, both images) should feel instant on a phone. Suggested target:
  p95 under 300 ms for warm API calls, with images from a CDN edge. Cold starts must not break the flow (SnapStart or
  equivalent, measured).
- **Static UI.** The built assets (shadow-cljs release, Leaflet) come from a CDN, with long caching on hashed files and
  no caching on `index.html`.
- **Custom domain.** **TBD which domain.** Most likely a subdomain of a domain Jake already owns.
  - HTTPS.
  - DNS for the app's subdomain is managed in this project's CDK.
  - The parent domain's DNS stays where it is, with only a delegation, the same pattern as Rexoner.
  - Preview stages get their own hostnames under it.
- **Abuse basics.** Request throttling on the API, so a script can't run up costs. Full hardening is iteration 6.

## Out of scope

Model classification, accounts and logins, an admin UI.

## Goal posts

1. On a real phone, over the custom domain: create a session in an area with at least `min-pool` comparable homes,
   do at least 20 comparisons, finish, and see ranked results with exteriors and details.
2. Refresh mid-session, and open it in another tab: the place is kept. Clearing cookies but keeping localStorage
   re-adopts the visitor.
3. Anonymity check: across a full session, the network log (HAR) has no property id, address, listing URL or source
   URL before the results.
4. `/api/properties` and `/api/stats` aren't publicly reachable.
5. p95 latency for `next` and `answer` is recorded and meets the target. A cold start is measured and recorded.
6. A preview stage gets its own working hostname, and closing the PR removes it.
7. The ported API test suite (`test/photochem/api_test.clj`) passes against the local emulator.

## Suggested approach (non-binding)

- An API Lambda (one function with a small API Gateway v2 event → Ring request adapter, keeping the Pedestal
  interceptors and routes) behind CloudFront.
- The UI in S3 behind the same distribution, with `/api/*` and image paths routed to the API origin and an
  origin-verify header (Rexoner's `infra/lib/constructs/web.ts` pattern).
- A Route 53 delegated zone and ACM certificate in `PhotochemShared`.

## Open questions (settle at the start of this iteration)

- Which domain.
- How admin data (properties, stats, crawl status) is reached.

## Measured (fill in when done)

- p95 `next` / `answer`: …
- Cold start: …

# Iteration 1: Foundation

## Goal

A PR deploys its own `Photochem-pr-<n>` stage in Rexoner's account, fully isolated from Rexoner. It has the final
DynamoDB table and a Clojure Lambda running on it. The new `photochem.store` layer, which replaces MongoDB, is proven
against that deployed table by integration tests, so every later iteration builds on keys that already work.

This iteration fixes more detail than the others on purpose: the table keys and the account isolation are shared by
everything after it.

## Required behaviours

### Account isolation (`PhotochemShared`, deployed by hand)

See the [README](README.md#account-and-isolation) for the rules. This iteration creates them:

- **Bootstrap.** Run `cdk bootstrap --qualifier phchem --toolkit-stack-name CDKToolkit-Photochem` with the `rexoner`
  profile, and set the synthesizer qualifier to match in `infra/cdk.json`.
- **Deploy role.** `photochem-github-deploy` trusts the existing GitHub OIDC provider (look up its ARN; it's owned by
  `RexonerShared`) for `repo:jmshelby/photochem:*`. It can only assume `cdk-phchem-*` roles.
- **Boundary.** A permissions boundary managed policy restricts writes to resources named `photochem-*` or tagged
  `project=photochem`. It's attached to the `phchem` CloudFormation execution role (via bootstrap
  `--custom-permissions-boundary`) and to every role photochem creates.
- **Admin role.** `photochem-admin` is assumable from the `rexoner` profile's identity and tag-scoped like the
  boundary. Add a `photochem` profile to `~/.aws/config` that assumes it.
- **Budget.** `photochem-monthly-20`, filtered on the `project=photochem` cost allocation tag (activate the tag),
  alerting Jake by email.
- **GPU quota.** Request an increase of "Running On-Demand G and VT instances" in `us-east-1` from 0 to at least 4
  vCPUs (one g6.xlarge), for iteration 5b. It's free, and approval can take a while.
- **Deploy gate.** Show `npx cdk diff PhotochemShared` and get Jake's OK before each deploy.
- **Rexoner note.** Open a small PR to Rexoner's `CLAUDE.md` noting that the `Photochem*` and `CDKToolkit-Photochem`
  stacks live in the account and should be left alone.

### The table

One table per stage, `photochem-<stage>`: on demand, point-in-time recovery on `prod`, TTL attribute `expiresAt`.
Generic keys `PK`/`SK` and `GSI1PK`/`GSI1SK` … `GSI4PK`/`GSI4SK`. All key layouts live in one place on each side,
`infra/lib/table-def.ts` (CDK) and `photochem.store.keys` (Clojure), and they must agree. Rexoner's
`packages/data/src/table-def.ts` is the pattern.

| Entity | PK | SK | Indexes |
|---|---|---|---|
| Property | `PROP#<id>` | `META` | GSI1 `GEO#<geohash4>` / `<status>#<price:010d>#<id>` (discovery pool); GSI2 `RUN#<run_tag>` / `PROP#<id>` (purge by run tag); GSI4 `NEAR#<geohash7>` / `PROP#<id>` (merge's 30 m near-match) |
| Photo | `PROP#<pid>` | `PHOTO#<pos:04d>#<id>` | GSI2 `PHOTO#<id>` / `META` (lookup by id); GSI3 `PSTATUS#<status>` / `<updated_at>#<id>` (work queues; sparse, removed when the photo reaches a final state) |
| Source listing | `SRC#<source>#<source_id>` | `META` (holds `property_id`, raw fields, `last_seen`) | — |
| Uniqueness guards | `MLS#<key>`, `ADDR#<normalized>`, `URL#<sha256(url)>`, `SHA#<sha256>`, `TOKEN#<token>` | `GUARD` (holds the owner id) | — |
| Crawl run | `RUN#<id>` | `META` | GSI1 `RUNS` / `<started_at>` (latest runs) |
| Visitor | `VIS#<id>` | `META` | — |
| Session | `VIS#<vid>` | `SESS#<id>` | GSI2 `SESS#<id>` / `META` (lookup by id) |
| Comparison | `SESS#<sid>` | `CMP#<shown_at>#<id>` | — (`TOKEN#` guard maps a token to it) |
| Setting | `SETTING#<name>` | `META` | — |
| Counters | `STATS` | `<name>` | — (atomic `ADD`) |

Notes on the layout:
- **Discovery pool.** `pool-query` in `discover/session.clj` uses `$geoWithin $centerSphere` plus range filters and
  `$sample`. Here that becomes: compute the geohash-4 cells covering the circle (cells are ~39×20 km, so a few cells
  for any area), query GSI1 for `active#` in each with the price range on the sort key, then filter beds, baths,
  sqft, property type, comparable category count and exact distance in code, and sample in code. That's fine at metro
  scale (thousands of homes). The cell cover is a pure, unit-tested function.
- **Near-match.** `merge.clj near-match` (`$near` within 30 m) queries GSI4 for the geohash-7 cell (~150 m) and its 8
  neighbours, then checks the distance, house number and unit in code.
- **Guards.** Mongo's unique indexes (`mls_key`, `address.normalized`, `source_url`, source + source id, token) become
  guard items written with a condition (`attribute_not_exists(PK)`) in the same transaction as the item they
  protect.
- **Updates.** `$push`/`$pull`/`$addToSet`/`findOneAndUpdate` become `UpdateItem` with `list_append`, sets, condition
  expressions and `ReturnValues ALL_NEW`.
- **Counts.** `count-docs`, `distinct` and the `$group` counts behind `/api/stats` and `admin stats` become counters
  kept on write, or a `Scan` for rare admin-only queries.

The iteration's PR must include an **access pattern table**: every current `db/` call site (about 60, across
`merge.clj`, `classify/pipeline.clj`, `classify/cli.clj`, `discover/session.clj`, `api/routes.clj`,
`api/visitor.clj`, `photos/downloader.clj`, `photos/sweep.clj`, `crawl/runner.clj`, `admin.clj`) next to the key or
index that serves it. The call sites are in `archive/local-2026/src/photochem/`. If a pattern doesn't fit, change the
table here and in this doc before building on it.

### Clojure on Lambda

- One uberjar, with a Lambda handler namespace per role under `photochem.aws.handlers.*`
  (`RequestStreamHandler` via `gen-class`, or a small runtime library if it's lighter). Start from the archive's
  `build.clj`, and add the `:build` alias back to `backend/deps.edn`.
- The Java 21 runtime with SnapStart on a published version and alias. Initialize the integrant system (store
  client, config) during init so SnapStart captures it.
- This iteration deploys two functions: `health` (reads a `SETTING#` item and returns OK) and a test-only
  `store-it` the integration tests can invoke if they need to run inside the account.
- Measure the cold (SnapStart restore) and warm latency of `health` and write the numbers into this doc.

### The store layer

- `photochem.store` replaces `photochem.db`, using intent-named functions (`find-pool`, `upsert-listing!`,
  `record-choice!`, `photo-by-id` …) instead of a Mongo-shaped wrapper. Use the AWS SDK v2 for Java or Cognitect's
  `aws-api`; pick one and write down why.
- An attribute codec (Clojure maps ↔ `AttributeValue`), like `db.clj`'s `->bson`/`<-bson`, with unit tests for
  numbers, instants, nested maps and sets.
- Integrant: port `system.clj` from the archive with a `:store` component instead of `:mongo` (and `:queue` goes away
  until iterations 2–3 add SQS).
- Port the call sites to the store layer as far as needed for the goal posts. Iterations 2–4 port the rest as they
  touch each area. Code whose role comes later stays in the archive until then, so everything in `backend/src/` always
  loads. `merge.clj` is live with only its pure rules; the matching and upsert functions are in the archive's copy.

### CI and stages

- Copy the patterns from Rexoner's `.github/workflows/preview.yml`, `prod.yml` and `ci.yml`:
  - every PR gets `Photochem-pr-<n>`, destroyed when it closes;
  - `master` deploys `Photochem-prod`;
  - the deploy role ARN comes from a repository variable;
  - there are no AWS keys in the repo.
- CI runs `clojure -M:test unit`, `clojure -M:lint`, `cdk synth --strict` with cdk-nag, and after deploying a
  preview, the store integration tests against it.
- Iteration 0 removed the integration tests with MongoDB. Add the `:integration` suite back to `backend/tests.edn`, along
  with its CI job.

## Out of scope

Crawling, queues, S3, the API and the UI. The only Lambdas are `health` and `store-it`.

## Goal posts

1. `cdk synth --strict` passes with no cdk-nag errors (or each suppression is explained inline).
2. Opening a PR creates `Photochem-pr-<n>`, and closing it removes the stack and its table.
3. The store integration tests pass against the preview:
   - upserting the same listing twice gives one property;
   - two listings with the same MLS key or normalized address merge;
   - a guard collision fails cleanly;
   - the geo pool query returns exactly the planted homes inside a radius (and none just outside);
   - near-match finds a home 20 m away but not 50 m away;
   - a session with comparisons round-trips, and a token lookup works.
4. `health` responds through its alias. The measured SnapStart cold start is under 1 s and is recorded here.
5. Isolation:
   - `cdk diff` for photochem lists only photochem resources;
   - the IAM policy simulator shows `photochem-github-deploy` and the `phchem` execution role are denied
     `cloudformation:UpdateStack` on `Rexoner-prod` and `dynamodb:PutItem` on a Rexoner table;
   - every resource in the stage carries `project=photochem`.
6. The GPU quota request is filed (record its case or request id here).
7. The access pattern table is in the PR, and every pattern maps to a key or index.

## Risks and open questions

- **SnapStart and Clojure.** Clojure's load time is why SnapStart matters. If restore is slow anyway (large jar,
  reflection), look at AOT compiling the handler namespaces and trimming deps.
- **Boundary strictness.** Tag-based conditions don't work for every action (some creates can't be tag-conditioned
  until the tag exists). Expect some trial and error; name-based conditions cover the gaps.
- **Hot partitions.** `STATS` counters and the `RUNS` GSI1 partition are single partitions. That's fine at prototype
  traffic; revisit only if throttling appears.

## Measured (fill in when done)

- SnapStart cold start (health): …
- Warm latency (health): …
- GPU quota request id: …

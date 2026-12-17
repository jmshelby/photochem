# Iteration 1: Foundation

## Goal

photochem has its DynamoDB store layer, proven by integration tests that run on a laptop and in CI **without any access to
AWS**. Then a PR deploys its own `Photochem-pr-<n>` stage in Rexoner's account, fully isolated from Rexoner, with the same
table and a Clojure Lambda that reads it.

This iteration fixes more detail than the others on purpose: the table keys and the account isolation are shared by
everything after it.

## Pull requests

| PR | What | Status |
|---|---|---|
| 1 | Store layer and `/health` running locally on an emulated AWS, with unit and integration tests | Merged |
| 2 | Integration tests in the CI pipeline | Merged |
| 3 | Account isolation: `infra/`, `PhotochemShared`, CDK bootstrap | Merged and deployed |
| 4 | Stages: the table and the health Lambda, with the preview and prod workflows | Merged |

## Required behaviours

### Local AWS

- **Emulator.** [AWS Emulator](https://github.com/aws/aws-emulator), AWS's own open-source emulator, built from
  `docker/aws-emulator`. LocalStack was the other candidate, but it needs an account and token even in CI. DynamoDB Local
  has no SQS or S3, which iterations 2 and 3 need.
- **Tests start their own.** The first integration test that needs the emulator starts it with
  [Testcontainers](https://java.testcontainers.org), on a free loopback port, and it's removed when the run ends. Nothing has to
  be started by hand, on a laptop or in CI. `photochem.containers` (in `backend/test/`) is where later iterations add others.
- **Running the app.** `docker compose up --build --wait` runs the app and its emulator, each in a container. The app shares the
  emulator's network, so the emulator is still a loopback address to it. Rebuilding the app keeps the emulator and its data.
- **Limits.**
  - State is in memory only, and every start has new credentials and a new certificate.
  - The image is built from the latest release, as AWS asks, and then kept. To update it, run
    `docker rmi photochem-aws-emulator` (tests) or `docker compose build --pull --no-cache aws` (the app). CI always builds it fresh.
  - It doesn't enforce IAM, so permissions are only tested on a deployed stage.
- **No way to reach AWS from a test.** The local stage uses only the emulator's credentials and refuses any endpoint that
  isn't a loopback address.

### Account isolation (`PhotochemShared`, deployed by hand)

See the [README](README.md#account-and-isolation) for the rules. This iteration creates them:

- **Order.** `PhotochemShared` uses CDK's `LegacyStackSynthesizer`, which needs no bootstrap, and is deployed with the `rexoner` profile before
  bootstrapping, because the bootstrap needs its boundary and execution policy. Workflows can't change it.
- **Trimmed bootstrap template.** CDK's stock template lets its deploy role delete or unprotect *any* stack in the
  account, and gives its lookup role `ReadOnlyAccess`, which includes Rexoner's tables. The boundary covers neither role. So
  `infra/bootstrap/template.yaml` is a copy that allows CloudFormation access only on `Photochem-*` stacks and drops
  `ReadOnlyAccess` and the cross-account statements. It also refuses to deploy without the boundary, where the stock one falls
  back to `AdministratorAccess`.
- **Bootstrap.** Run it with the `rexoner` profile; the command is in [infra/README.md](../../infra/README.md#by-hand-in-this-order).
- **Deploy role.** `photochem-github-deploy` trusts the existing GitHub OIDC provider (look up its ARN; it's owned by
  `RexonerShared`) for this repo's `pull_request` and `master` tokens only. It can assume `cdk-phchem-*` roles and invoke
  `photochem-*-health` for the smoke check. It has no table access.
- **Boundary.** The managed policy `photochem-boundary` allows only resources named `photochem-*`. It's both the permissions
  and the boundary of the `phchem` CloudFormation execution role, and the boundary of every role a stage creates. A deploy can
  only create roles that carry it, and can't change the boundary, the admin role or the deploy role.
- **Admin role.** `photochem-admin` is assumable from the account's admins (the `rexoner` profile) and has the same limits as
  the boundary, plus reading `Photochem-*` stacks. Add a `photochem` profile to `~/.aws/config` that assumes it.
- **Budget.** `photochem-monthly-20`, filtered on the `project=photochem` cost allocation tag (activate the tag),
  alerting Jake by email. The repo is public, so the address is passed with `-c alarmEmail=`, never committed.
- **GPU quota.** Request an increase of "Running On-Demand G and VT instances" in `us-east-1` from 0 to at least 4
  vCPUs (one g6.xlarge), for iteration 5b. It's free, and approval can take a while.
- **Deploy gate.** Show `npx cdk diff PhotochemShared` and get Jake's OK before each deploy.
- **Rexoner note.** Open a small PR to Rexoner's `CLAUDE.md` noting that the `Photochem*` and `CDKToolkit-Photochem`
  stacks live in the account and should be left alone.

### The table

One table per stage, `photochem-<stage>`: on demand, point-in-time recovery on `prod`, TTL attribute `expiresAt`.
Generic keys `PK`/`SK` and `GSI1PK`/`GSI1SK` … `GSI4PK`/`GSI4SK`. The keys, indexes and projections are defined once, in
`backend/resources/table.json`: Clojure creates local and test tables from it, and CDK imports the same file. Key layouts are
in `photochem.store.keys`.

| Entity | PK | SK | Indexes |
|---|---|---|---|
| Property | `PROP#<id>` | `META` | GSI1 `GEO#<geohash4>` / `<status>#<price:010d>#<id>` (discovery pool); GSI2 `RUN#<run_tag>` / `PROP#<id>` (purge by run tag); GSI4 `NEAR#<geohash7>` / `PROP#<id>` (merge's 30 m near-match) |
| Photo | `PROP#<pid>` | `PHOTO#<id>` | GSI2 `PHOTO#<id>` / `META` (lookup by id); GSI3 `PSTATUS#<status>` / `<updated_at>#<id>` (work queues; sparse, removed when the photo reaches a final state) |
| Source listing | `SRC#<source>#<source_id>` | `META` (holds `property_id`, raw fields, `last_seen`) | — |
| Uniqueness guards | `MLS#<key>`, `ADDR#<normalized>`, `URL#<sha256(url)>`, `SHA#<sha256>`, `TOKEN#<token>` | `GUARD` (holds the owner id) | — |
| Crawl run | `RUN#<id>` | `META` | GSI1 `RUNS` / `<started_at>#<id>` (latest runs) |
| Visitor | `VIS#<id>` | `META` | — |
| Session | `VIS#<vid>` | `SESS#<id>` | — |
| Comparison | `SESS#<sid>` | `CMP#<id>` (ids sort by time) | — (`TOKEN#` guard maps a token to it) |
| Setting | `SETTING#<name>` | `META` | — |

Notes on the layout:
- **Discovery pool.** `pool-query` in `discover/session.clj` uses `$geoWithin $centerSphere` plus range filters and
  `$sample`. Here that becomes: compute the geohash-4 cells covering the circle (cells are ~30×20 km here: a few for a
  town, under 30 for the whole metro), query GSI1 for `active#` in each with the price range on the sort key, then filter beds, baths,
  sqft, property type, comparable category count and exact distance in code, and sample in code. That's fine at metro
  scale (thousands of homes). The cell cover is a pure, unit-tested function.
- **Near-match.** `merge.clj near-match` (`$near` within 30 m) queries GSI4 for the 1–4 geohash-7 cells (~150 m)
  that the circle touches, then checks the distance, house number and unit in code.
- **Projections.** GSI1 carries only the fields the pool filters on, so a metro query doesn't read descriptions. GSI2 is
  keys only, GSI3 carries everything (it's sparse), and GSI4 carries what near-match compares.
- **Photos.** A photo's position changes when a listing reorders, so it's an attribute, not part of the key.
- **Guards.** Mongo's unique indexes (`mls_key`, `address.normalized`, `source_url`, source + source id, token) become
  guard items written with a condition (`attribute_not_exists(PK)`) in the same transaction as the item they
  protect.
- **Updates.** `$push`/`$pull`/`$addToSet`/`findOneAndUpdate` become `UpdateItem` with `list_append`, sets, condition
  expressions and `ReturnValues ALL_NEW`.
- **Counts.** The counts behind `/api/stats` and `admin stats` are a `Scan`, since they're rare and admin-only. Iteration 4
  can add counters if that changes.

[access-patterns.md](access-patterns.md) maps every archived `db/` call site to the key or index that serves it. If a pattern
doesn't fit, change the table here and there before building on it.

### Clojure on Lambda

- One uberjar, with a Lambda handler namespace per role under `photochem.aws.handlers.*`
  (`RequestStreamHandler` via `gen-class`, or a small runtime library if it's lighter). Start from the archive's
  `build.clj`, and add the `:build` alias back to `backend/deps.edn`.
- The Java 21 runtime with SnapStart on a published version and alias. Initialize the integrant system (store
  client, config) during init so SnapStart captures it.
- This iteration deploys one function: `health`, which reads a `SETTING#` item and returns OK.
- Measure the cold (SnapStart restore) and warm latency of `health` and write the numbers into this doc.

### The store layer

- `photochem.store` replaces `photochem.db`, using intent-named functions (`find-pool`, `upsert-listing!`,
  `record-choice!`, `photo-by-id` …) instead of a Mongo-shaped wrapper. It uses the AWS SDK for Java v2 rather than Cognitect's
  `aws-api`: it's AWS's own, documented for SnapStart, and has a light HTTP client (`url-connection-client`).
- An attribute codec (Clojure maps ↔ `AttributeValue`), like `db.clj`'s `->bson`/`<-bson`, with unit tests for
  numbers, instants, nested maps and sets.
- Integrant: port `system.clj` from the archive with a `:store` component instead of `:mongo` (and `:queue` goes away
  until iterations 2–3 add SQS).
- Port the call sites to the store layer as far as needed for the goal posts. Iterations 2–4 port the rest as they
  touch each area. Code whose role comes later stays in the archive until then, so everything in `backend/src/` always
  loads. `merge.clj` keeps the pure rules, and `store/upsert-listing!` does the matching and writing around them.

### CI and stages

- CI runs `clojure -M:test unit`, `clojure -M:lint`, `cdk synth --strict` with cdk-nag, and `clojure -M:test integration` against the
  emulator. None of these have AWS credentials.
- Copy the stage patterns from Rexoner's `.github/workflows/preview.yml` and `prod.yml`:
  - every PR gets `Photochem-pr-<n>`, destroyed when it closes;
  - after a deploy, the workflow invokes `health` as a smoke check. The integration tests never run against a stage;
  - `master` deploys `Photochem-prod`;
  - the deploy role ARN comes from a repository variable, and there are no AWS keys in the repo;
  - PRs from forks are skipped, since they can't get AWS credentials.

## Out of scope

Crawling, queues, S3, the API and the UI. The only Lambda is `health`.

## Goal posts

1. `cdk synth --strict` passes with no cdk-nag errors (or each suppression is explained inline).
2. Opening a PR creates `Photochem-pr-<n>`, and closing it removes the stack and its table.
3. The store integration tests pass locally and in CI, with no AWS credentials:
   - upserting the same listing twice gives one property;
   - two listings with the same MLS key or normalized address merge;
   - a guard collision fails cleanly;
   - the geo pool query returns exactly the planted homes inside a radius (and none just outside);
   - near-match finds a home 20 m away but not 50 m away;
   - a session with comparisons round-trips, and a token lookup works.
4. `health` responds through its alias. The measured SnapStart cold start is under 1 s and is recorded here.
5. Isolation:
   - `cdk diff` for photochem lists only photochem resources;
   - the IAM policy simulator shows `photochem-github-deploy` and the `phchem` execution and deploy roles are
     denied `cloudformation:UpdateStack` and `DeleteStack` on `Rexoner-prod`, and reads and writes on a Rexoner table;
   - every resource in the stage carries `project=photochem`.
6. The GPU quota request is filed (record its case or request id here).
7. Every access pattern maps to a key or index ([access-patterns.md](access-patterns.md)).

## Risks and open questions

- **SnapStart and Clojure.** Clojure's load time is why SnapStart matters. If restore is slow anyway (large jar,
  reflection), look at AOT compiling the handler namespaces and trimming deps.
- **Boundary strictness.** Tag-based conditions don't work for every action (some creates can't be tag-conditioned
  until the tag exists). Expect some trial and error; name-based conditions cover the gaps.
- **Emulator releases.** CI always builds the latest emulator, so a bad release could break it without a code change. CI
  prints the version.
- **Simultaneous first crawls.** Two sources listing the same new home at the same moment merge by MLS key or address. If
  only distance could match them, they can end up as two properties, because the index read behind it lags a little.
- **Hot partitions.** The `RUNS` GSI1 partition is a single partition. That's fine at prototype
  traffic; revisit only if throttling appears.

## Measured (fill in when done)

Health at 1,769 MB on `Photochem-pr-8`, 2026-12-17. Few samples, so treat them as rough.

- SnapStart restore: 0.31–0.92 s (four samples).
- Cold start as a caller sees it, restore plus the first call: 1.06 s right after a deploy, 0.37 s seven minutes later. The first
  call is slower than a warm one even after a restore.
- Without SnapStart, starting takes about 7 s. SnapStart does that once per deploy.
- Warming up the whole request before the snapshot, not only the table read, cut the first call from 0.76 s to 0.26 s.
  Going from 1,024 to 1,769 MB made no clear difference.
- Warm latency: 9 ms median.
- GPU quota request id: `d060b62d0f5546ffbbc007b9e36dd4b5fI7jzojH` (0 to 4 vCPUs, requested 2026-12-17)

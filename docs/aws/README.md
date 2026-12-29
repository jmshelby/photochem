# photochem on AWS

This folder is the plan for moving photochem from the local Docker Compose stack (MongoDB, RabbitMQ, a
shared photo volume, Ollama on the Mac) to pay-per-use AWS. The work is split into iterations. Each one
is meant to be picked up by a fresh Claude Code session, built, deployed and checked against its goal
posts on its own, without needing the conversation that produced this plan.

The iteration docs say what has to be true when an iteration is done (goal, required behaviours, goal
posts). They mostly leave the how to the session that implements it. Where we already have a good lead
it is written down as a "suggested approach", which the implementing session is free to change. The one
exception is iteration 1, which fixes the table keys and the account isolation up front, since every
later iteration builds on them.

## Iterations

| # | Iteration | What you can do when it's done | Status |
|---|---|---|---|
| 0 | [Archive the local stack](iteration-0-archive-local.md) | Old Mongo/RabbitMQ/Compose code lives in `archive/local-2026/` as reference; the repo is split into `backend/` and `ui/` | Done |
| 1 | [Foundation](iteration-1-foundation.md) | The DynamoDB store layer runs locally and is proven by integration tests; per-PR preview stages deploy | Done |
| 2 | [Crawler: continuous listing sync](iteration-2-crawler.md) | Denver metro listings stay current in DynamoDB without anyone running anything | In progress |
| 3a | [Comparable rooms from tags](iteration-3-photo-download.md#3a-comparable-rooms-from-tags) | Realtor's own room tags make homes comparable, without downloading photos | Done |
| 4 | [API + UI on CloudFront](iteration-4-api-ui.md) | The whole app works on a phone from a link, comparing tag-decided rooms | In progress |
| 3b | [Photo download](iteration-3-photo-download.md) | Every photo is in S3 once | Later, if photos from Realtor turn out too slow or fragile |
| 5 | [Model classification](iteration-5-classification.md) | Bedrooms, bathrooms and basements get classified by a vision model at a capped cost | Not started |
| 6 | [Operations and hardening](iteration-6-operations.md) | Alarms, a dashboard, backups tested, a known cost per day | Not started |

Background research:
- [crawl-probe.md](crawl-probe.md): Realtor.com answers normally from AWS IPs (probed December 2026).
- [access-patterns.md](access-patterns.md): every query the app makes, and the DynamoDB key or index that serves it.
- [classifier-options.md](classifier-options.md): Bedrock vs a GPU Lambda for the room classifier, with costs.

## Decisions so far

- **Language.** App code stays Clojure, running on the Java 21 Lambda runtime with SnapStart. Infrastructure is CDK in
  TypeScript, patterned on Rexoner's `infra/` (`../project-rexoner/rexoner/infra`).
- **Replace, don't dual-run.** DynamoDB, SQS and S3 replace MongoDB, RabbitMQ and the photo volume outright. The local
  stack is archived in iteration 0, the same way `archive/go-2015` was.
- **No data migration.** The cloud starts empty and the crawler fills it.
- **Region.** The crawl covers the Denver metro region (defined by its geometry, not a list of towns), keeping up to 20
  photos per listing.
- **Removals stay simple.** A listing not seen for N days (default 3) goes off market.
- **Classifier.** Model classification comes last. Bedrock goes first (5a). A GPU on Lambda Managed Instances (5b) is
  built only if the eval or the volume says it's worth it.
- **App first.** photochem is a prototype, so what matters next is a link people can open. Photos are fetched from Realtor when
  they're first viewed and cached by CloudFront, instead of downloading all of them before the app exists.
- **Domain.** Prod is at `photo-chemistry.jakeshelby.com` for now, a subdomain until the product has a name. Previews stay on
  CloudFront's own `*.cloudfront.net` addresses.

## Account and isolation

photochem is a prototype, so it shares Rexoner's AWS account (`627931492600`, `us-east-1`, local CLI profile
`rexoner`). It has to stay completely separate from Rexoner inside that account:

- **Stacks.** `PhotochemShared` is deployed by hand, after showing `cdk diff` and getting an OK. `Photochem-<stage>`
  (`prod`, `pr-<n>`) deploys only from GitHub Actions. Photochem work never touches `RexonerShared` or any `Rexoner-*`
  stack.
- **CDK bootstrap.** Its own, with qualifier `phchem` and toolkit stack `CDKToolkit-Photochem`, so photochem has its
  own asset bucket, ECR repo and deploy roles instead of sharing Rexoner's.
- **Deploy role.** `photochem-github-deploy` trusts the account's existing GitHub OIDC provider (owned by
  `RexonerShared`, imported by ARN, since there can only be one per account) for this repo's `pull_request` and
  `master` tokens only. It may assume the `cdk-phchem-*` roles and invoke `photochem-*-health`, nothing else.
- **Permissions boundary.** The CloudFormation execution role and every role a stage creates get `photochem-boundary`, which
  allows only resources named `photochem-*`, so a photochem deploy can't change Rexoner. It only covers services whose
  ARNs carry the name. An iteration that needs another one (CloudFront, API Gateway, event source mappings)
  [adds it](../../infra/README.md#letting-stages-use-another-aws-service), limited by the `project=photochem` tag.
- **Admin role.** `photochem-admin` is for local admin and CLI work, used through a `photochem` CLI profile.
- **Tags.** Everything is tagged `project=photochem` and `stage=<stage>` (`Tags.of(app)`). `project` is turned on as a
  cost allocation tag.
- **Names.** Every physical name starts with `photochem-<stage>-`.
- **Guardrails.** Every photochem Lambda has reserved concurrency so it can't starve Rexoner of the account's 1,000.
  The budget `photochem-monthly-20` is filtered on `project=photochem`.
- **Rexoner's docs.** Iteration 1 includes a small PR to Rexoner's `CLAUDE.md` saying the `Photochem*` and
  `CDKToolkit-Photochem` stacks share the account and should be left alone. That's the only change to that repo.

## Conventions for every iteration

- **Layout.** Clojure is in `backend/` (run `clojure` commands from there), the UI and its static files are in `ui/`, and CDK
  goes in `infra/`.
- **Code paths in these docs.** A path like `merge.clj` or `api/routes.clj` is under `backend/src/photochem/`. If it isn't
  there, or a function is missing from it, it hasn't been ported yet: look in `archive/local-2026/src/photochem/`.
- **Porting.** Copy files out of the archive and change the copy. Never edit or move the archive.
- **On AWS, not a laptop.** The app is tried out on a PR's preview stage, not on a laptop. `compose.yml` and
  [AWS Emulator](iteration-1-foundation.md#local-aws) remain for the automated tests and for debugging.
- **Testing.** `clojure -M:test` runs the unit and integration tests, on a laptop and in CI. Integration tests use the
  emulator and never AWS. They start the containers they need with Testcontainers; add new ones to `photochem.containers` in
  `backend/test/`. Unit tests (`clojure -M:test unit`) don't need Docker. Deployed stages only get a smoke check.
- **Stages.** Each PR gets a preview stage, destroyed when the PR closes. `master` deploys `prod`.
- **Lambdas.** One jar holds every handler. Follow `photochem.aws.handlers.health`: do one complete request while the handler is
  created, so SnapStart's snapshot has everything loaded, and add the namespace to `backend/build.clj`.
- **Status.** Update the status column above, and record the measured numbers each iteration asks for (latencies,
  costs, counts) in that iteration's doc.
- **Handoff.** If an iteration changes something a later one depends on, update the later doc in the same PR.
- **Pluggability.** Sources and classifiers stay pluggable, as they are today. Discovery sessions must never leak a
  listing's identity before results.

## Target architecture (rough)

```
EventBridge schedules ──► crawl (Lambda / orchestration) ──► DynamoDB ◄── API Lambda ◄── CloudFront ◄── phone
                                                         │        ▲                       │
                         pending photos query ──► SQS ──► downloader Lambda ──► S3 ───────┘ (photos, UI)
                                                         │
                          needs_model query ──► SQS ──► classifier (Bedrock, maybe GPU later)
```

The exact services per box are up to each iteration. This is only the shape.

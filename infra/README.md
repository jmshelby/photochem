# infra

CDK for photochem. It shares Rexoner's AWS account, so most of this is about staying apart from it. The rules are in
[docs/aws](../docs/aws/README.md#account-and-isolation).

| Stack | What | Deployed by |
|---|---|---|
| `PhotochemShared` | The permissions boundary, the GitHub deploy role, the `photochem-admin` role and the budget | By hand, after showing `cdk diff` and getting an OK |
| `CDKToolkit-Photochem` | photochem's own CDK bootstrap, from the trimmed `bootstrap/template.yaml` | By hand, once |
| `Photochem-<stage>` | A stage of the app: `pr-<n>` for each open PR, and `prod` from `master` | GitHub Actions only |

```sh
npm ci
npm test && npm run typecheck && npm run synth   # no AWS credentials needed
```

`PhotochemShared` is in the app only when no stage is given, so workflows, which always pass `-c stage=<stage>`, never see it. A
stage needs the backend's jar (`clojure -T:build uber` in `backend/`); `-c withoutJar=true` synthesizes without it.

Every stage has one address, on CloudFront: the `Url` output of its stack, which the deploy also posts on the PR. The deploy uploads
the UI to the stage's bucket after the stack is up (`.github/actions/deploy-stage`). A new preview has no homes; crawl Parker with
`{"source": "realtor", "region": "parker"}` as below (about 30 seconds).

To look at a stage:

```sh
aws lambda invoke --profile photochem --function-name photochem-pr-<n>-health --qualifier live /dev/stdout
aws logs tail --profile photochem /aws/lambda/photochem-pr-<n>-health

# what the crawler would do next, without crawling
aws lambda invoke --profile photochem --function-name photochem-pr-<n>-crawl --qualifier live \
  --cli-binary-format raw-in-base64-out --payload '{"dry_run": true}' /dev/stdout
# one wake-up, up to 15 minutes: run it again until the region is backfilled
aws lambda invoke --profile photochem --function-name photochem-pr-<n>-crawl --qualifier live \
  --cli-binary-format raw-in-base64-out --cli-read-timeout 0 --payload '{"source": "realtor"}' /dev/stdout
# recompute which rooms the stored homes can be compared in, after a change to the taxonomy; crawls nothing
aws lambda invoke --profile photochem --function-name photochem-pr-<n>-crawl --qualifier live \
  --cli-binary-format raw-in-base64-out --cli-read-timeout 0 --payload '{"rollup": true}' /dev/stdout
# how far it got
(cd ../backend && eval "$(aws configure export-credentials --profile photochem --format env)" && \
  PHOTOCHEM_STAGE=pr-<n> clojure -M:crawl status)
```

Only prod crawls on a schedule (realtor every other day, in a window from 09:00 UTC); a preview crawls only when invoked.

## By hand, in this order

These use the `rexoner` profile, which is an account admin. Run them from `infra/`.

```sh
export AWS_PROFILE=rexoner
npx cdk diff   PhotochemShared -c alarmEmail=<address>
npx cdk deploy PhotochemShared -c alarmEmail=<address>

npx cdk bootstrap aws://627931492600/us-east-1 \
  --template bootstrap/template.yaml \
  --toolkit-stack-name CDKToolkit-Photochem --qualifier phchem \
  --custom-permissions-boundary photochem-boundary \
  --cloudformation-execution-policies arn:aws:iam::627931492600:policy/photochem-boundary \
  --termination-protection --tags project=photochem -c alarmEmail=<address>

npm run check-isolation   # asks IAM whether any photochem role can reach Rexoner; changes nothing
```

`alarmEmail` is never committed, because the repository is public. Both bootstrap policy flags are required: the template refuses
to deploy without them.

The rest of the account setup is done: `project` is an active cost allocation tag, the repository variable
`AWS_DEPLOY_ROLE_ARN` is set, and day-to-day AWS access goes through `photochem-admin` with this in `~/.aws/config`:

```ini
[profile photochem]
source_profile = rexoner
role_arn = arn:aws:iam::627931492600:role/photochem-admin
region = us-east-1
```

## Prod's domain

Prod is at `https://photo-chemistry.jakeshelby.com` (`PROD_DOMAIN` in `lib/config.ts`). GoDaddy keeps that domain's DNS, with two
CNAMEs added by hand: the certificate's validation record, which has to stay for it to renew, and `photo-chemistry`, pointing at
prod's `Url` output. The certificate is in `PhotochemShared`. To change the name, change `PROD_DOMAIN`, deploy `PhotochemShared` and add
the new validation record while it waits, then merge, and point the new name at prod.

## Letting stages use another AWS service

`lib/boundary.ts` lists everything a stage may touch, by name. To add a service, extend it, redeploy `PhotochemShared` as above, add
cases to `scripts/check-isolation.ts` and run it. A service whose ARNs don't carry the resource's name (CloudFront, API
Gateway, event source mappings) needs a condition on the `project=photochem` tag instead. Rexoner's resources have no `project` tag,
so an untagged resource must be refused, for tagging too. What can't be tagged, such as CloudFront's origin access control, belongs in
`PhotochemShared`.

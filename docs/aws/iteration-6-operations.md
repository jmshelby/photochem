# Iteration 6: Operations and hardening

## Goal

photochem runs unattended at a known cost, and Jake hears about problems before anyone using it does.

## Required behaviours

- **Alarms** (email to Jake) for:
  - messages in any DLQ;
  - the error rate per function;
  - crawl inventory staleness (a search unit with no successful inventory in N−1 days, from
    [iteration 2](iteration-2-crawler.md));
  - the classification spend ceiling being hit;
  - the budget at 80% and 100%.
- **One dashboard** showing:
  - listings active, new and off market per day;
  - photos by status;
  - comparable homes;
  - sessions and comparisons per day;
  - the cost per day trend.
- **API abuse protection** beyond iteration 4's basics (a WAF rate rule or equivalent), if traffic justifies it.
- **Backups.** Point-in-time recovery is confirmed on the prod table, and a restore to a scratch table has been tested
  once.
- **Reviews:**
  - reserved concurrency against actual use, still protecting Rexoner's share of the account;
  - log retention (for example 30 days);
  - a sweep for photochem resources missing the `project=photochem` tag.
- **Optional:** a retention purge for properties that have been off market a long time, and their unreferenced S3
  objects, if the table or bucket growth calls for it.

## Goal posts

1. Each alarm has been triggered once on purpose and the email received.
2. The dashboard has been reviewed with Jake.
3. The cost per day baseline is written into [README.md](README.md).
4. The restore test is recorded here.

## Measured (fill in when done)

- Cost per day (steady state): …
- Restore test date and result: …

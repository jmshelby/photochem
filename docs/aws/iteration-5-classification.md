# Iteration 5: Model classification

This one is split into sub-iterations, because it's where the cost decisions are. Read
[classifier-options.md](classifier-options.md) first.

## Goal

Every photo the tags couldn't decide (`needs_model`) gets a category, subtype and comparable flag from a vision model,
at a known, capped cost. That brings in:
- primary vs secondary bedrooms and bathrooms;
- finished vs unfinished basements;
- Redfin-only homes.

## Required behaviours (all sub-iterations)

- **Classifiers stay pluggable.** Keep the registry (`classify/registry.clj`), the pipeline defined in config, the
  per-classifier result history on each photo, `promote`/`unpromote`, `reclassify --classifier --category` and
  `eval --a --b --n` (`classify/cli.clj`). Swapping models never needs a schema change.
- **Accuracy is measured, not assumed.**
  - Build a **labelled eval set** of about 200 photos with hand-checked category and subtype. Realtor's tags don't
    carry subtypes, so they can't grade primary vs secondary.
  - Store it with the project and score every candidate classifier on it. Record the score in this doc before
    promoting.
  - Format and labelling tool are TBD; a CSV of photo ids and labels may be enough.
- **Cost control.**
  - Record the cost per classified photo for each classifier.
  - A daily spend ceiling pauses classification when it's hit, with an alert at 80%.
  - Only active properties' photos get classified.
  - A bulk `reclassify` prints an estimate (count × cost per photo) and asks before it runs.
- **Throughput.** The backfill (about a third of ~200k photos, so ~70k) finishes within about 2 days. New photos get
  classified within about an hour of download.
- **Downstream.** Applying a result updates the photo's active classification and the property's
  `comparable_categories` (the `classify/pipeline.clj` rollup), so pools grow on their own. The UI needs no change.
- **Failures.** Unparseable or low-confidence results (under `min-confidence`, 0.55) are stored as such and never
  shown in comparisons. Retries, then a DLQ.

## 5a: pipeline + Bedrock

Build the queue-driven model step and a Bedrock backend (`classify/backends/bedrock.clj`, the Converse API with an
image, reusing the prompt and JSON schema from `classify/vlm.clj`). Evaluate at least Nova 2 Lite and Claude Haiku
4.5, plus a Qwen vision model if Bedrock offers one, on the labelled set. Promote the best value.

Goal posts:
1. The eval table is recorded here: accuracy by category and subtype, cost per photo, latency.
2. The backfill completes within the spend ceiling.
3. Bedroom and bathroom comparisons appear in discovery sessions.
4. Cost per day is recorded.

## 5b: GPU on Lambda Managed Instances (only if needed)

Build this only if either:
- 5a's best subtype accuracy is clearly below qwen3.5's on the same labelled set (run qwen3.5 through the Ollama
  backend on the Mac to get that number), or
- volume makes Bedrock cost more than about $30 a month.

Requirements:
- scales to zero;
- the model loads from S3;
- the cold start is measured;
- results go through the same pipeline.

Prerequisite: the GPU quota increase requested in iteration 1.

Goal posts:
1. Eval parity or better against 5a.
2. Cost per photo and cold start recorded next to the estimates in [classifier-options.md](classifier-options.md).

## 5c: tuning

Prompt revisions (`prompts/room-v2.txt`), image width, batching (Bedrock batch inference is about half price, which
suits backfills), confidence thresholds and skip rules. Every change goes through the eval and records its accuracy
and cost before and after.

## Out of scope

Training or fine-tuning our own model.

## Measured (fill in when done)

| Classifier | Category accuracy | Subtype accuracy | $/photo | p50 latency |
|---|---|---|---|---|
| source-tags (baseline) | … | n/a | 0 | — |
| … | | | | |

# Classifier options: Bedrock vs a GPU Lambda

Research from December 2026, for [iteration 5](iteration-5-classification.md). The question was whether to run
the qwen vision models we've been using locally (qwen3.5, ~9.7B, matched 12/12 Realtor tags at ~6 s/photo on the
Mac) on a GPU Lambda, or to call a hosted vision model on Bedrock.

**Short version:** at our volume both come out to roughly $10–25 a month, so cost doesn't decide it. Bedrock is much
simpler to run, and today a GPU Lambda can't even start in this account (the GPU quota is 0). Accuracy is the real
question, so iteration 5a builds on Bedrock and evaluates a few models on a labelled set. The GPU path (5b) only
happens if Bedrock clearly falls short on accuracy, or the volume grows a lot.

## Volume

- Denver metro is about 10k for-sale listings. At up to 20 photos each, that's about 200k photos.
- Realtor's own tags decide about two thirds of them for free (kitchen, living, dining, exteriors and so on). The
  model is needed for bedrooms and bathrooms (primary vs secondary), basements (finished vs not), ambiguous tags, and
  every Redfin photo (Redfin has no tags). That's about 70k photos for the backfill.
- Ongoing: about 2–3k new photos a day.

## Option A: Bedrock (Converse API with an image)

- **Nova 2 Lite:** $0.30 per million input tokens, $2.50 per million output. An image is billed as a flat 230 tokens
  whatever its resolution. With our ~200-token prompt (`prompts/room-v1.txt`) and ~60 tokens of JSON out, that's
  **≈ $0.0003 per photo**.
  - Backfill: about $20, or about $10 with Bedrock batch inference (roughly half price, fine for backfills).
  - Ongoing: about $0.75 a day.
- **Claude Haiku 4.5:** about 2–3× Nova 2 Lite per photo. Worth including in the eval as the accuracy reference.
- **Qwen on Bedrock:** check whether Bedrock offers a Qwen vision model at the time of 5a. If it does, it's the most
  direct comparison to what we validated locally.
- No VPC, no container, no cold start, no quota to request. Scales with the queue.

## Option B: GPU on Lambda Managed Instances (LMI)

AWS added GPU support to LMI on 2026-11-18. Functions ship as container images (base images with vLLM are
provided), run on EC2 G-series instances in your own VPC, can be triggered straight from SQS, and can scale to zero.
Supported GPUs: T4 (G4dn), A10G (G5), L4 (G6/Gr6), fractional L4 (G6f/Gr6f), L40S (G6e).

- **Pricing:** the EC2 on-demand price plus a management fee (9.75% for GPU instances), plus $0.20 per million
  requests. A g6.xlarge (one L4, 24 GB) is roughly $0.80 an hour before the fee.
- **Fit:** qwen 9.7B in bf16 is ~19 GB of weights, too tight for 24 GB once the KV cache is added. fp8 or AWQ
  quantization fits comfortably (and needs re-checking against the eval, since quantization can cost accuracy).
- **Throughput (estimate):** 1–2 photos a second with vLLM batching on one L4.
  - Backfill: about $10–20.
  - A daily batch: about $0.30–0.50, including the cold start.
- **Cold start:** about 4–5 minutes from zero, measured by Classmethod with vLLM and a 30B model on a g6e. That's paid
  instance time on every scale-up, and the reason to classify in batches instead of one photo at a time.
- **Setup:** a container image, a VPC with S3 and DynamoDB gateway endpoints (free, no NAT needed), a capacity
  provider, weights in S3.
- **Blocker:** this account's "Running On-Demand G and VT instances" quota is **0 vCPUs** (checked December 2026).
  An increase has to be requested and approved first. Iteration 1 files the request early, since it's free and can
  be slow.

## Comparison

| | Bedrock (Nova 2 Lite) | GPU LMI (g6.xlarge, qwen fp8) |
|---|---|---|
| Per photo | ≈ $0.0003 | ≈ $0.0001–0.0002 while busy |
| Backfill (~70k) | ≈ $20 (≈ $10 batch) | ≈ $10–20 |
| Ongoing per day | ≈ $0.75 | ≈ $0.30–0.50 |
| Cold start | none | ~4–5 min per scale-up |
| Setup | an API call | container, VPC, capacity provider, weights |
| Blockers | none | GPU quota is 0 |
| Same model we validated | no (unless Bedrock offers Qwen VL) | yes |

## Recommendation

Build 5a on Bedrock and evaluate Nova 2 Lite, Haiku 4.5 and (if available) a Qwen model on a hand-labelled set that
includes subtypes. Build 5b only if Bedrock's best subtype accuracy is clearly below qwen3.5's on the same set
(measured through the archived Ollama backend on the Mac), or if Bedrock spend passes about $30 a month.

## Sources

- [AWS: Lambda adds GPU instances on Lambda Managed Instances](https://aws.amazon.com/about-aws/whats-new/2026/11/aws-lambda-gpu-managed-instances/)
- [AWS News Blog: GPU instances for Event Functions on LMI](https://aws.amazon.com/blogs/aws/aws-lambda-now-supports-gpu-instances-for-event-functions-on-lambda-managed-instances/)
- [Lambda docs: GPU-accelerated functions on LMI](https://docs.aws.amazon.com/lambda/latest/dg/lambda-managed-instances-gpu.html)
- [Lambda docs: LMI scaling (scale to zero)](https://docs.aws.amazon.com/lambda/latest/dg/lambda-managed-instances-scaling.html)
- [Classmethod: LMI GPU + vLLM cold start (~4 min 20 s)](https://dev.classmethod.jp/articles/lambda-managed-instances-gpu-vllm-scale-to-zero/)
- [Nova 2 docs: images billed at 230 tokens](https://docs.aws.amazon.com/nova/latest/nova2-userguide/using-multimodal-models.html)
- [AWS ML Blog: Nova 2 Lite pricing](https://aws.amazon.com/blogs/machine-learning/pair-nova-2-lite-with-claude-for-cost-optimized-document-processing/)

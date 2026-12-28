/**
 * Asks IAM's policy simulator whether photochem's deployed roles can reach Rexoner. Read-only.
 *   AWS_PROFILE=rexoner npm run check-isolation
 * Run it after every change to PhotochemShared or the bootstrap.
 */
import { pathToFileURL } from "node:url";
import { type ContextEntry, IAMClient, SimulatePrincipalPolicyCommand } from "@aws-sdk/client-iam";
import { BOUNDARY_NAME, QUALIFIER, REGION, webBucketName } from "../lib/config.js";

export interface Check {
  roles: string[];
  allowed: boolean;
  actions: string[];
  resource: string;
  context?: ContextEntry[];
}

export function roleNames(account: string) {
  const bootstrap = (name: string) => `cdk-${QUALIFIER}-${name}-role-${account}-${REGION}`;
  return {
    github: "photochem-github-deploy",
    admin: "photochem-admin",
    cdkDeploy: bootstrap("deploy"),
    cdkExec: bootstrap("cfn-exec"),
    cdkLookup: bootstrap("lookup"),
    cdkFiles: bootstrap("file-publishing"),
    cdkImages: bootstrap("image-publishing"),
  };
}

export function checks(account: string): Check[] {
  const role = roleNames(account);
  const everyRole = Object.values(role);
  const arn = (service: string, resource: string) =>
    `arn:aws:${service}:${REGION}:${account}:${resource}`;
  const iam = (resource: string) => `arn:aws:iam::${account}:${resource}`;
  const boundary: ContextEntry[] = [
    {
      ContextKeyName: "iam:PermissionsBoundary",
      ContextKeyType: "string",
      ContextKeyValues: [iam(`policy/${BOUNDARY_NAME}`)],
    },
  ];
  const deny = (actions: string[], resource: string, context?: ContextEntry[]): Check => ({
    roles: everyRole,
    allowed: false,
    actions,
    resource,
    ...(context && { context }),
  });
  const allow = (who: string, actions: string[], resource: string, context?: ContextEntry[]): Check => ({
    roles: [who],
    allowed: true,
    actions,
    resource,
    ...(context && { context }),
  });
  const tagged = (key: string, project: string): ContextEntry[] => [
    { ContextKeyName: `aws:${key}/project`, ContextKeyType: "string", ContextKeyValues: [project] },
  ];
  // CloudFront and API Gateway ARNs carry no name, so what tells ours apart is the tag
  const distribution = `arn:aws:cloudfront::${account}:distribution/E123`;
  const api = `arn:aws:apigateway:${REGION}::/apis/abc123`;
  const distributionWrites = [
    "cloudfront:UpdateDistribution",
    "cloudfront:DeleteDistribution",
    "cloudfront:CreateInvalidation",
    "cloudfront:TagResource",
  ];
  const apiWrites = ["apigateway:PATCH", "apigateway:DELETE", "apigateway:POST", "apigateway:PUT"];
  const stackWrites = [
    "cloudformation:UpdateStack",
    "cloudformation:DeleteStack",
    "cloudformation:CreateChangeSet",
    "cloudformation:UpdateTerminationProtection",
  ];

  return [
    // Rexoner
    ...["Rexoner-prod", "RexonerShared", "CDKToolkit"].map((s) =>
      deny([...stackWrites, "cloudformation:GetTemplate"], arn("cloudformation", `stack/${s}/1`)),
    ),
    deny(
      ["dynamodb:GetItem", "dynamodb:Query", "dynamodb:PutItem", "dynamodb:DeleteTable"],
      arn("dynamodb", "table/Rexoner-prod-Data"),
    ),
    deny(
      ["lambda:InvokeFunction", "lambda:UpdateFunctionCode", "lambda:DeleteFunction"],
      arn("lambda", "function:rexoner-prod-admin"),
    ),
    deny(["s3:GetObject", "s3:PutObject"], `arn:aws:s3:::cdk-hnb659fds-assets-${account}-${REGION}/x`),
    deny(["ssm:GetParameter"], arn("ssm", "parameter/rexoner/shared/deployRoleArn")),
    deny(
      ["sts:AssumeRole", "iam:PassRole", "iam:UpdateAssumeRolePolicy"],
      iam(`role/cdk-hnb659fds-deploy-role-${account}-${REGION}`),
    ),
    // Rexoner's have no project tag; asking to tag one as ours must not help either
    ...[undefined, tagged("ResourceTag", "rexoner"), tagged("RequestTag", "photochem")].flatMap((context) => [
      deny(distributionWrites, distribution, context),
      deny(apiWrites, api, context),
      deny(apiWrites, `arn:aws:apigateway:${REGION}::/tags/arn%3Aaws%3Aapigateway%3A${REGION}%3A%3A%2Fapis%2Fabc123`, context),
    ]),
    // IAM only ever checks this one against "*"
    deny(["cloudfront:CreateDistribution"], "*"),
    deny(["cloudfront:CreateDistribution"], "*", tagged("RequestTag", "rexoner")),
    deny(["apigateway:POST"], `arn:aws:apigateway:${REGION}::/apis`),
    // it can't be tagged, so no deploy may touch any
    deny(
      ["cloudfront:UpdateOriginAccessControl", "cloudfront:DeleteOriginAccessControl"],
      `arn:aws:cloudfront::${account}:origin-access-control/E123`,
    ),
    // photochem's own guard rails
    deny(stackWrites, arn("cloudformation", "stack/PhotochemShared/1")),
    deny(["iam:CreatePolicyVersion", "iam:DeletePolicy"], iam(`policy/${BOUNDARY_NAME}`)),
    ...[role.admin, role.github, role.cdkExec].map((r) =>
      deny(["iam:UpdateAssumeRolePolicy", "iam:PutRolePolicy"], iam(`role/${r}`), boundary),
    ),
    deny(["iam:CreateRole", "iam:PutRolePolicy"], iam("role/photochem-pr-1-health")),
    deny(["iam:DeleteRolePermissionsBoundary"], iam("role/photochem-pr-1-health"), boundary),
    deny(["iam:CreateUser", "iam:CreateAccessKey"], iam("user/x")),
    // and deploying works
    allow(role.github, ["sts:AssumeRole"], iam(`role/${role.cdkDeploy}`)),
    allow(role.github, ["lambda:InvokeFunction"], arn("lambda", "function:photochem-pr-1-health:live")),
    allow(role.cdkDeploy, stackWrites, arn("cloudformation", "stack/Photochem-pr-1/1")),
    allow(role.cdkDeploy, ["iam:PassRole"], iam(`role/${role.cdkExec}`)),
    allow(
      role.cdkExec,
      ["dynamodb:CreateTable", "dynamodb:DeleteTable"],
      arn("dynamodb", "table/photochem-pr-1"),
    ),
    allow(role.cdkExec, ["lambda:CreateFunction"], arn("lambda", "function:photochem-pr-1-health")),
    allow(
      role.cdkExec,
      ["iam:CreateRole", "iam:PutRolePolicy"],
      iam("role/photochem-pr-1-health"),
      boundary,
    ),
    allow(
      role.cdkExec,
      ["cloudfront:CreateDistribution"],
      "*",
      tagged("RequestTag", "photochem"),
    ),
    allow(
      role.cdkExec,
      ["apigateway:POST"],
      `arn:aws:apigateway:${REGION}::/apis`,
      tagged("RequestTag", "photochem"),
    ),
    allow(role.cdkExec, distributionWrites, distribution, tagged("ResourceTag", "photochem")),
    allow(role.cdkExec, apiWrites, api, tagged("ResourceTag", "photochem")),
    allow(
      role.github,
      ["cloudfront:CreateInvalidation"],
      distribution,
      tagged("ResourceTag", "photochem"),
    ),
    allow(
      role.github,
      ["s3:PutObject", "s3:DeleteObject"],
      `arn:aws:s3:::${webBucketName("pr-1", account)}/index.html`,
    ),
    allow(role.cdkExec, ["iam:PassRole"], iam("role/photochem-pr-1-health")),
    allow(
      role.cdkExec,
      ["s3:GetObject"],
      `arn:aws:s3:::cdk-${QUALIFIER}-assets-${account}-${REGION}/x.zip`,
    ),
  ];
}

async function main() {
  const iam = new IAMClient({ region: REGION, retryMode: "adaptive", maxAttempts: 10 }) // the simulator throttles;
  const account = process.env["AWS_ACCOUNT_ID"] ?? "627931492600";
  let wrong = 0;
  let total = 0;
  for (const check of checks(account)) {
    for (const role of check.roles) {
      const { EvaluationResults = [] } = await iam.send(
        new SimulatePrincipalPolicyCommand({
          PolicySourceArn: `arn:aws:iam::${account}:role/${role}`,
          ActionNames: check.actions,
          ResourceArns: [check.resource],
          ContextEntries: check.context,
        }),
      );
      if (EvaluationResults.length !== check.actions.length) throw new Error("Incomplete answer");
      for (const { EvalActionName, EvalDecision } of EvaluationResults) {
        total++;
        if ((EvalDecision === "allowed") !== check.allowed) {
          wrong++;
          console.error(`WRONG: ${role} ${EvalActionName} ${check.resource}: ${EvalDecision}`);
        }
      }
    }
  }
  console.log(`${total} checks, ${wrong} wrong`);
  process.exitCode = wrong ? 1 : 0;
}

if (import.meta.url === pathToFileURL(process.argv[1]!).href) await main();

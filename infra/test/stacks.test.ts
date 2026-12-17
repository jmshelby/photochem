import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { App, Stack } from "aws-cdk-lib";
import { Match, Template } from "aws-cdk-lib/assertions";
import { CfnInclude } from "aws-cdk-lib/cloudformation-include";
import { describe, expect, it } from "vitest";
import { parse } from "yaml";
import { SharedStack } from "../lib/shared-stack.js";

const account = "123456789012";
const app = new App();
const shared = new SharedStack(app, "PhotochemShared", {
  env: { account, region: "us-east-1" },
  alarmEmail: "alerts@example.test",
});
const template = Template.fromStack(shared);

interface Statement {
  Sid?: string;
  Effect: string;
  Action: string | string[];
  Resource: unknown;
  Condition?: Record<string, Record<string, unknown>>;
}
const list = <T>(x: T | T[]): T[] => (Array.isArray(x) ? x : [x]);

describe("PhotochemShared", () => {
  it("can be deployed before CDK is bootstrapped", () => {
    expect(template.toJSON()["Parameters"]).toBeUndefined(); // no BootstrapVersion
    const artifact = app.synth().getStackArtifact("PhotochemShared");
    expect(artifact.assumeRoleArn).toBeUndefined();
    expect(artifact.cloudFormationExecutionRoleArn).toBeUndefined();
    expect(artifact.stackTemplateAssetObjectUrl).toBeUndefined();
    expect(shared.terminationProtection).toBe(true);
  });

  it("lets only this repository's pull requests and master deploy", () => {
    template.hasResourceProperties("AWS::IAM::Role", {
      RoleName: "photochem-github-deploy",
      AssumeRolePolicyDocument: {
        Statement: [
          {
            Effect: "Allow",
            Action: "sts:AssumeRoleWithWebIdentity",
            Principal: {
              Federated: `arn:aws:iam::${account}:oidc-provider/token.actions.githubusercontent.com`,
            },
            Condition: {
              StringEquals: {
                "token.actions.githubusercontent.com:aud": "sts.amazonaws.com",
                "token.actions.githubusercontent.com:sub": [
                  "repo:jmshelby/photochem:pull_request",
                  "repo:jmshelby/photochem:ref:refs/heads/master",
                ],
              },
            },
          },
        ],
      },
    });
  });

  it("emails about the budget, counting only photochem's costs", () => {
    template.hasResourceProperties("AWS::Budgets::Budget", {
      Budget: Match.objectLike({
        BudgetName: "photochem-monthly-20",
        BudgetLimit: { Amount: 20, Unit: "USD" },
        CostFilters: { TagKeyValue: ["user:project$photochem"] },
      }),
      NotificationsWithSubscribers: Match.arrayWith([
        Match.objectLike({
          Subscribers: [{ SubscriptionType: "EMAIL", Address: "alerts@example.test" }],
        }),
      ]),
    });
  });
});

describe("the boundary", () => {
  const policy = Object.values(
    template.findResources("AWS::IAM::ManagedPolicy", {
      Properties: { ManagedPolicyName: "photochem-boundary" },
    }),
  )[0]!["Properties"].PolicyDocument as { Statement: Statement[] };

  it("fits in a managed policy", () => {
    expect(JSON.stringify(policy).length).toBeLessThan(6144);
  });

  it("names photochem in every resource it allows", () => {
    for (const s of policy.Statement) {
      expect(s.Effect).toBe("Allow");
      if (s.Sid === "ReadsWithoutAResource") {
        expect(list(s.Action)).toEqual(["logs:DescribeLogGroups"]);
      } else {
        for (const r of list(s.Resource)) expect(r).toMatch(/hotochem|phchem/);
      }
    }
  });

  it("only changes roles of stages, and only ones that carry the boundary", () => {
    const iam = policy.Statement.filter((s) => list(s.Action).some((a) => a.startsWith("iam:")));
    const risky = /^iam:(\*|Create|Put|Attach|Detach|DeleteRolePol)/;
    for (const s of iam) {
      // never photochem-admin, photochem-github-deploy or the bootstrap roles
      expect(list(s.Resource)).toEqual([
        `arn:aws:iam::${account}:role/?hotochem-prod-*`,
        `arn:aws:iam::${account}:role/?hotochem-pr-*`,
      ]);
      if (list(s.Action).some((a) => risky.test(a))) {
        expect(s.Condition).toEqual({
          StringEquals: {
            "iam:PermissionsBoundary": `arn:aws:iam::${account}:policy/photochem-boundary`,
          },
        });
      }
    }
    const actions = iam.flatMap((s) => list(s.Action));
    expect(actions).toContain("iam:CreateRole");
    expect(actions.filter((a) => /Policy(Version)?$/.test(a) && /Create|SetDefault/.test(a))).toEqual([]);
    expect(actions).not.toContain("iam:DeleteRolePermissionsBoundary");
  });
});

describe("the trimmed bootstrap template", () => {
  const bootstrap = parse(
    readFileSync(new URL("../bootstrap/template.yaml", import.meta.url), "utf8"),
  ) as {
    Parameters: Record<string, { Default?: string }>;
    Resources: Record<string, { Type: string; Properties: Record<string, any> }>;
  };
  const statements = Object.values(bootstrap.Resources)
    .filter((r) => r.Type.startsWith("AWS::IAM::"))
    .flatMap((r) => [r.Properties["PolicyDocument"], ...(r.Properties["Policies"] ?? []).map((p: any) => p.PolicyDocument)])
    .filter(Boolean)
    .flatMap((d) => d.Statement as Statement[]);

  it("has no references to parts that were trimmed", () => {
    // throws on the first one it can't resolve
    new CfnInclude(new Stack(), "Bootstrap", {
      templateFile: fileURLToPath(new URL("../bootstrap/template.yaml", import.meta.url)),
    });
  });

  it("only touches photochem's stacks", () => {
    const cfn = statements.filter((s) => list(s.Action).some((a) => a.startsWith("cloudformation:")));
    expect(cfn.length).toBeGreaterThan(0);
    for (const s of cfn) expect(JSON.stringify(s.Resource)).toContain(":stack/Photochem-*/*");
  });

  it("allows nothing on every resource, except logging in to ECR", () => {
    const open = statements.filter((s) => s.Effect === "Allow" && s.Resource === "*");
    expect(open.flatMap((s) => list(s.Action))).toEqual(["ecr:GetAuthorizationToken"]);
  });

  it("gives no role an AWS managed policy", () => {
    expect(JSON.stringify(bootstrap)).not.toContain(":iam::aws:policy/");
  });

  it("can't be deployed without the boundary", () => {
    expect(bootstrap.Parameters["InputPermissionsBoundary"]).toMatchObject({
      AllowedValues: ["photochem-boundary"],
    });
    expect(bootstrap.Parameters["InputPermissionsBoundary"]).not.toHaveProperty("Default");
    expect(bootstrap.Parameters["CloudFormationExecutionPolicies"]).not.toHaveProperty("Default");
    expect(bootstrap.Parameters["Qualifier"]!.Default).toBe("phchem");
  });
});

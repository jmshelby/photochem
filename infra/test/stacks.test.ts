import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { App, Stack } from "aws-cdk-lib";
import { Match, Template } from "aws-cdk-lib/assertions";
import { CfnInclude } from "aws-cdk-lib/cloudformation-include";
import { describe, expect, it } from "vitest";
import { parse } from "yaml";
import { SharedStack } from "../lib/shared-stack.js";
import { StageStack } from "../lib/stage-stack.js";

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
      } else if (s.Sid === "CreateTaggedDistribution") {
        // IAM knows no resource for it, so the tag is the only limit
        expect(list(s.Action)).toEqual(["cloudfront:CreateDistribution"]);
        expect(s.Condition).toEqual({ StringEquals: { "aws:RequestTag/project": "photochem" } });
      } else if (s.Sid === "CreateTagged" || s.Sid === "ManageTagged") {
        // no name in these ARNs: only the tag tells them from Rexoner's, and it has to be there
        const key = s.Sid === "CreateTagged" ? "aws:RequestTag/project" : "aws:ResourceTag/project";
        expect(s.Condition).toEqual({ StringEquals: { [key]: "photochem" } });
        for (const r of list(s.Resource)) expect(r).toMatch(/^arn:aws:(cloudfront|apigateway):/);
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

describe("stages", () => {
  const stage = (name: string) =>
    new StageStack(new App(), `Photochem-${name}`, {
      env: { account, region: "us-east-1" },
      stage: name,
      jar: undefined,
    });
  const previewStack = stage("pr-7");
  const prodStack = stage("prod");
  const preview = Template.fromStack(previewStack);
  const prod = Template.fromStack(prodStack);

  it("are only prod and pr-<n>", () => {
    for (const bad of ["local", "pr-", "pr-x", "production", "prod-2"]) {
      expect(() => stage(bad)).toThrow(/stage must be/);
    }
  });

  it("cap every role with the boundary", () => {
    for (const t of [preview, prod]) {
      const roles = Object.values(t.findResources("AWS::IAM::Role"));
      expect(roles.length).toBeGreaterThan(0);
      for (const role of roles) {
        expect(role["Properties"].PermissionsBoundary).toBe(
          `arn:aws:iam::${account}:policy/photochem-boundary`,
        );
      }
    }
  });

  it("build the table the code expects, from the same file the tests use", () => {
    const table = Object.values(preview.findResources("AWS::DynamoDB::Table"))[0]!["Properties"];
    expect(table.TableName).toBe("photochem-pr-7");
    expect(table.BillingMode).toBe("PAY_PER_REQUEST");
    expect(table.TimeToLiveSpecification).toEqual({ AttributeName: "expiresAt", Enabled: true });
    expect(table.KeySchema.map((k: any) => k.AttributeName)).toEqual(["PK", "SK"]);
    expect(
      table.GlobalSecondaryIndexes.map((i: any) => [
        i.IndexName,
        i.KeySchema.map((k: any) => k.AttributeName).join(),
        i.Projection.ProjectionType,
      ]),
    ).toEqual([
      ["GSI1", "GSI1PK,GSI1SK", "INCLUDE"],
      ["GSI2", "GSI2PK,GSI2SK", "KEYS_ONLY"],
      ["GSI3", "GSI3PK,GSI3SK", "ALL"],
      ["GSI4", "GSI4PK,GSI4SK", "INCLUDE"],
    ]);
  });

  it("keep prod's data and throw previews away", () => {
    prod.hasResource("AWS::DynamoDB::Table", {
      DeletionPolicy: "Retain",
      Properties: {
        DeletionProtectionEnabled: true,
        PointInTimeRecoverySpecification: { PointInTimeRecoveryEnabled: true },
      },
    });
    preview.hasResource("AWS::DynamoDB::Table", { DeletionPolicy: "Delete" });
    expect(prodStack.terminationProtection).toBe(true);
    expect(previewStack.terminationProtection).toBe(false);
  });

  it("run health with SnapStart behind an alias, and can't starve Rexoner", () => {
    preview.hasResourceProperties("AWS::Lambda::Function", {
      FunctionName: "photochem-pr-7-health",
      SnapStart: { ApplyOn: "PublishedVersions" },
      ReservedConcurrentExecutions: Match.anyValue(),
      Environment: { Variables: { PHOTOCHEM_STAGE: "pr-7" } },
    });
    preview.hasResourceProperties("AWS::Lambda::Alias", { Name: "live" });
  });

  // the statements of the role named photochem-pr-7-<fn>
  const tableActions = (fn: string) => {
    const [roleId] = Object.keys(
      preview.findResources("AWS::IAM::Role", { Properties: { RoleName: `photochem-pr-7-${fn}` } }),
    );
    return Object.values(preview.findResources("AWS::IAM::Policy"))
      .filter((p) => p["Properties"].Roles.some((r: any) => r.Ref === roleId))
      .flatMap((p) => p["Properties"].PolicyDocument.Statement as Statement[])
      .filter((s) => list(s.Action).some((a) => a.startsWith("dynamodb:")));
  };

  it("serve everything from one CloudFront address", () => {
    const [distribution] = Object.values(preview.findResources("AWS::CloudFront::Distribution"));
    const { DistributionConfig: config, Tags } = distribution!["Properties"];
    expect(config.CacheBehaviors.map((b: any) => b.PathPattern)).toEqual(["/api/*", "/img/*"]);
    expect(config.DefaultRootObject).toBe("index.html");
    // CloudFront's managed CachingDisabled policy
    expect(config.CacheBehaviors[0].CachePolicyId).toBe("4135ea2d-6df8-44a3-9df3-4b5a84be39ad");
    expect(Tags).toBeUndefined(); // added by the app (bin/), which these stacks aren't in
    for (const name of ["Url", "DistributionId", "WebBucket"]) preview.hasOutput(name, {});
  });

  it("give prod its own domain, and previews none", () => {
    const config = (template: Template) =>
      Object.values(template.findResources("AWS::CloudFront::Distribution"))[0]!["Properties"].DistributionConfig;
    expect(config(prod).Aliases).toEqual(["photo-chemistry.jakeshelby.com"]);
    expect(config(prod).ViewerCertificate).toMatchObject({
      MinimumProtocolVersion: "TLSv1.2_2021",
      SslSupportMethod: "sni-only",
    });
    expect(config(preview).Aliases).toBeUndefined();
    expect(config(preview).ViewerCertificate).toBeUndefined();
  });

  it("keep the UI's bucket private and named for the deploy role", () => {
    preview.hasResource("AWS::S3::Bucket", {
      DeletionPolicy: "Delete",
      Properties: {
        BucketName: `photochem-pr-7-web-${account}`,
        PublicAccessBlockConfiguration: { BlockPublicAcls: true, RestrictPublicBuckets: true },
      },
    });
    // only CDK's upload Lambda would need more than the boundary allows
    preview.resourceCountIs("AWS::Lambda::LayerVersion", 0);
    // one per account, in PhotochemShared, because it can't be tagged
    preview.resourceCountIs("AWS::CloudFront::OriginAccessControl", 0);
  });

  it("throttle the API, and let it neither delete nor scan", () => {
    preview.hasResourceProperties("AWS::ApiGatewayV2::Stage", {
      DefaultRouteSettings: { ThrottlingRateLimit: 50, ThrottlingBurstLimit: 100 },
    });
    const actions = tableActions("api").flatMap((s) => list(s.Action));
    expect(actions.sort()).toEqual([
      "dynamodb:GetItem",
      "dynamodb:PutItem",
      "dynamodb:Query",
      "dynamodb:UpdateItem",
    ]);
  });

  it("let health only read single items", () => {
    expect(tableActions("health").flatMap((s) => list(s.Action))).toEqual(["dynamodb:GetItem"]);
  });

  it("run the crawler for up to 15 minutes, never twice for one wake-up", () => {
    preview.hasResourceProperties("AWS::Lambda::Function", {
      FunctionName: "photochem-pr-7-crawl",
      Handler: "photochem.aws.handlers.crawl",
      Timeout: 900,
      SnapStart: { ApplyOn: "PublishedVersions" },
      ReservedConcurrentExecutions: 2,
      Environment: { Variables: { PHOTOCHEM_STAGE: "pr-7" } },
    });
    preview.hasResourceProperties("AWS::Lambda::EventInvokeConfig", {
      FunctionName: Match.anyValue(),
      MaximumRetryAttempts: 0,
    });
  });

  it("let the crawler read and write items of its table, but never scan or change the table", () => {
    const [statement, ...rest] = tableActions("crawl");
    expect(rest).toEqual([]);
    expect(list(statement!.Action).sort()).toEqual([
      "dynamodb:BatchGetItem",
      "dynamodb:DeleteItem",
      "dynamodb:GetItem",
      "dynamodb:PutItem",
      "dynamodb:Query",
      "dynamodb:TransactWriteItems",
      "dynamodb:UpdateItem",
    ]);
    expect(JSON.stringify(statement!.Resource)).toMatch(/\/index\/\*/);
  });

  it("crawl on a schedule only on prod: realtor in a daily window", () => {
    expect(preview.findResources("AWS::Events::Rule")).toEqual({});
    prod.resourceCountIs("AWS::Events::Rule", 1);
    const [aliasId] = Object.keys(
      prod.findResources("AWS::Lambda::Alias", {
        Properties: { Name: "live", FunctionName: { Ref: Match.stringLikeRegexp("^Crawl") } },
      }),
    );
    expect(aliasId).toBeDefined();
    prod.hasResourceProperties("AWS::Events::Rule", {
      Name: "photochem-prod-crawl-realtor",
      ScheduleExpression: "cron(0/15 9-10 * * ? *)",
      State: "ENABLED",
      Targets: [
        Match.objectLike({
          Arn: { Ref: aliasId },
          Input: JSON.stringify({ source: "realtor" }),
          RetryPolicy: { MaximumRetryAttempts: 0 },
        }),
      ],
    });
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

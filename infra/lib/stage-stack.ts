import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { CfnOutput, Duration, RemovalPolicy, Stack, type StackProps, Validations } from "aws-cdk-lib";
import * as dynamodb from "aws-cdk-lib/aws-dynamodb";
import * as events from "aws-cdk-lib/aws-events";
import * as targets from "aws-cdk-lib/aws-events-targets";
import * as iam from "aws-cdk-lib/aws-iam";
import * as lambda from "aws-cdk-lib/aws-lambda";
import * as logs from "aws-cdk-lib/aws-logs";
import type { Construct } from "constructs";
import { BOUNDARY_NAME } from "./config.js";
import { Web } from "./web.js";

interface Index {
  name: string;
  partitionKey: string;
  sortKey: string;
  projection: "ALL" | "INCLUDE" | "KEYS_ONLY";
  attributes?: string[];
}
/** The code creates its local and test tables from this same file. */
const tableDefinition = JSON.parse(
  readFileSync(new URL("../../backend/resources/table.json", import.meta.url), "utf8"),
) as { partitionKey: string; sortKey: string; ttlAttribute: string; indexes: Index[] };

const stringKey = (name: string) => ({ name, type: dynamodb.AttributeType.STRING });

export interface StageStackProps extends StackProps {
  readonly env: { account: string; region: string };
  /** `prod` or `pr-<n>`. */
  readonly stage: string;
  /** The built backend jar. Undefined only where nothing is deployed: tests, CI synth, destroy. */
  readonly jar: string | undefined;
}

/** One stage of photochem. Only GitHub Actions deploys it. */
export class StageStack extends Stack {
  constructor(scope: Construct, id: string, props: StageStackProps) {
    const { stage, env } = props;
    if (!/^(prod|pr-\d+)$/.test(stage)) {
      throw new Error(`stage must be "prod" or "pr-<n>", got "${stage}"`);
    }
    const isProd = stage === "prod";
    super(scope, id, { ...props, terminationProtection: isProd });
    const name = `photochem-${stage}`;
    const removalPolicy = isProd ? RemovalPolicy.RETAIN : RemovalPolicy.DESTROY;

    // the deploy is refused without it
    iam.PermissionsBoundary.of(this).apply(
      iam.ManagedPolicy.fromManagedPolicyArn(
        this,
        "Boundary",
        `arn:aws:iam::${env.account}:policy/${BOUNDARY_NAME}`,
      ),
    );

    const table = new dynamodb.Table(this, "Table", {
      tableName: name,
      partitionKey: stringKey(tableDefinition.partitionKey),
      sortKey: stringKey(tableDefinition.sortKey),
      timeToLiveAttribute: tableDefinition.ttlAttribute,
      billingMode: dynamodb.BillingMode.PAY_PER_REQUEST,
      pointInTimeRecoverySpecification: { pointInTimeRecoveryEnabled: isProd },
      deletionProtection: isProd,
      removalPolicy,
    });
    for (const index of tableDefinition.indexes) {
      table.addGlobalSecondaryIndex({
        indexName: index.name,
        partitionKey: stringKey(index.partitionKey),
        sortKey: stringKey(index.sortKey),
        projectionType: dynamodb.ProjectionType[index.projection],
        nonKeyAttributes: index.attributes,
      });
    }
    if (!isProd) {
      Validations.of(table).acknowledge({
        id: "AwsSolutions-DDB3",
        reason: "Previews hold throwaway data, so they have no point-in-time recovery",
      });
    }

    // one Java 21 function with SnapStart, its log group and its role, published behind `live`
    const javaFunction = (id: string, fn: string, opts: {
      description: string;
      handler: string;
      timeout: Duration;
      tablePolicy: iam.PolicyStatement;
      retryAttempts?: number;
      concurrency?: number;
    }) => {
      const logGroup = new logs.LogGroup(this, `${id}Logs`, {
        logGroupName: `/aws/lambda/${name}-${fn}`,
        retention: isProd ? logs.RetentionDays.ONE_MONTH : logs.RetentionDays.ONE_WEEK,
        removalPolicy,
      });
      const role = new iam.Role(this, `${id}Role`, {
        roleName: `${name}-${fn}`,
        assumedBy: new iam.ServicePrincipal("lambda.amazonaws.com"),
      });
      logGroup.grantWrite(role);
      role.addToPolicy(opts.tablePolicy);
      const f = new lambda.Function(this, id, {
        functionName: `${name}-${fn}`,
        description: opts.description,
        runtime: lambda.Runtime.JAVA_21,
        architecture: lambda.Architecture.ARM_64,
        handler: opts.handler,
        // any folder will do where it's never deployed
        code: lambda.Code.fromAsset(props.jar ?? fileURLToPath(new URL("../bin", import.meta.url))),
        snapStart: lambda.SnapStartConf.ON_PUBLISHED_VERSIONS,
        memorySize: 1769, // one full CPU
        timeout: opts.timeout,
        // the account's 1,000 are shared with Rexoner
        reservedConcurrentExecutions: opts.concurrency ?? 2,
        retryAttempts: opts.retryAttempts,
        environment: { PHOTOCHEM_STAGE: stage },
        role,
        logGroup,
      });
      Validations.of(f).acknowledge(
        {
          id: "AwsSolutions-L1",
          reason: "Java 21 on purpose: it's what CI builds and tests with",
        },
        {
          id: "Annotation::@aws-cdk/aws-lambda:snapStartRequirePublish",
          reason: "The live alias below publishes a version",
        },
      );
      return new lambda.Alias(this, `${id}Live`, { aliasName: "live", version: f.currentVersion });
    };

    // table.grant would include every index
    javaFunction("Health", "health", {
      description: "Can this stage read its table? The smoke check after every deploy",
      handler: "photochem.aws.handlers.health",
      timeout: Duration.seconds(30),
      tablePolicy: new iam.PolicyStatement({ actions: ["dynamodb:GetItem"], resources: [table.tableArn] }),
    });

    const crawlPolicy = new iam.PolicyStatement({
      actions: [
        "dynamodb:BatchGetItem",
        "dynamodb:DeleteItem",
        "dynamodb:GetItem",
        "dynamodb:PutItem",
        "dynamodb:Query",
        "dynamodb:TransactWriteItems",
        "dynamodb:UpdateItem",
      ],
      resources: [table.tableArn, `${table.tableArn}/index/*`],
    });
    const crawl = javaFunction("Crawl", "crawl", {
      description: "One wake-up of the crawler: whatever is due for a source, until 2 minutes before the timeout",
      handler: "photochem.aws.handlers.crawl",
      timeout: Duration.minutes(15),
      tablePolicy: crawlPolicy,
      // the next wake-up picks up where a failed one stopped
      retryAttempts: 0,
    });
    Validations.of(crawl.lambda.role!).acknowledge({
      id: "AwsSolutions-IAM5",
      reason: "The only wildcard is the stage table's own indexes, which the crawler queries",
    });

    // Only prod crawls on its own. A preview crawls when someone invokes it, so open PRs don't
    // add to what the listing sites see.
    // An inventory is due every other day (config.edn :inventory-every-hours) and takes one or two
    // wake-ups. The rest of the day's window is for finishing a slow or failed one.
    if (isProd) {
      new events.Rule(this, "CrawlRealtor", {
        ruleName: `${name}-crawl-realtor`,
        description: "Wakes the crawler for realtor.com every 15 minutes from 09:00 to 10:45 UTC",
        schedule: events.Schedule.cron({ minute: "0/15", hour: "9-10" }),
        targets: [
          new targets.LambdaFunction(crawl, {
            event: events.RuleTargetInput.fromObject({ source: "realtor" }),
            retryAttempts: 0,
          }),
        ],
      });
    }

    const api = javaFunction("Api", "api", {
      description: "The app's API, and its photos, fetched from the listing site",
      handler: "photochem.aws.handlers.api",
      timeout: Duration.seconds(20),
      tablePolicy: new iam.PolicyStatement({
        actions: ["dynamodb:GetItem", "dynamodb:PutItem", "dynamodb:Query", "dynamodb:UpdateItem"],
        resources: [table.tableArn, `${table.tableArn}/index/*`],
      }),
      // a comparison is one call and two photos at once
      concurrency: 10,
    });
    Validations.of(api.lambda.role!).acknowledge({
      id: "AwsSolutions-IAM5",
      reason: "The only wildcard is the stage table's own indexes, which the API queries",
    });
    new Web(this, "Web", { stage, account: env.account, isProd, api });

    new CfnOutput(this, "TableName", { value: table.tableName });
  }
}

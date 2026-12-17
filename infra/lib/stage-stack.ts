import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { CfnOutput, Duration, RemovalPolicy, Stack, type StackProps, Validations } from "aws-cdk-lib";
import * as dynamodb from "aws-cdk-lib/aws-dynamodb";
import * as iam from "aws-cdk-lib/aws-iam";
import * as lambda from "aws-cdk-lib/aws-lambda";
import * as logs from "aws-cdk-lib/aws-logs";
import type { Construct } from "constructs";
import { BOUNDARY_NAME } from "./config.js";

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

    const logGroup = new logs.LogGroup(this, "HealthLogs", {
      logGroupName: `/aws/lambda/${name}-health`,
      retention: isProd ? logs.RetentionDays.ONE_MONTH : logs.RetentionDays.ONE_WEEK,
      removalPolicy,
    });
    const role = new iam.Role(this, "HealthRole", {
      roleName: `${name}-health`,
      assumedBy: new iam.ServicePrincipal("lambda.amazonaws.com"),
    });
    logGroup.grantWrite(role);
    // table.grant would include every index
    role.addToPolicy(
      new iam.PolicyStatement({ actions: ["dynamodb:GetItem"], resources: [table.tableArn] }),
    );

    const health = new lambda.Function(this, "Health", {
      functionName: `${name}-health`,
      description: "Can this stage read its table? The smoke check after every deploy",
      runtime: lambda.Runtime.JAVA_21,
      architecture: lambda.Architecture.ARM_64,
      handler: "photochem.aws.handlers.health",
      // any folder will do where it's never deployed
      code: lambda.Code.fromAsset(props.jar ?? fileURLToPath(new URL("../bin", import.meta.url))),
      snapStart: lambda.SnapStartConf.ON_PUBLISHED_VERSIONS,
      memorySize: 1769, // one full CPU; less makes cold starts slower
      timeout: Duration.seconds(30),
      // the account's 1,000 are shared with Rexoner
      reservedConcurrentExecutions: 2,
      environment: { PHOTOCHEM_STAGE: stage },
      role,
      logGroup,
    });
    Validations.of(health).acknowledge(
      {
        id: "AwsSolutions-L1",
        reason: "Java 21 on purpose: it's what CI builds and tests with",
      },
      {
        id: "Annotation::@aws-cdk/aws-lambda:snapStartRequirePublish",
        reason: "The live alias below publishes a version",
      },
    );
    new lambda.Alias(this, "HealthLive", { aliasName: "live", version: health.currentVersion });

    new CfnOutput(this, "TableName", { value: table.tableName });
  }
}

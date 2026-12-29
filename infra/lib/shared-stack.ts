import {
  CfnOutput,
  Duration,
  LegacyStackSynthesizer,
  Stack,
  type StackProps,
  Validations,
} from "aws-cdk-lib";
import * as budgets from "aws-cdk-lib/aws-budgets";
import * as acm from "aws-cdk-lib/aws-certificatemanager";
import * as cloudfront from "aws-cdk-lib/aws-cloudfront";
import * as iam from "aws-cdk-lib/aws-iam";
import * as ssm from "aws-cdk-lib/aws-ssm";
import type { Construct } from "constructs";
import { boundaryStatements } from "./boundary.js";
import {
  BOUNDARY_NAME,
  GITHUB_OIDC_HOST,
  GITHUB_OIDC_SUBJECTS,
  PROD_DOMAIN,
  QUALIFIER,
  SHARED_PARAMS,
  webBucketName,
} from "./config.js";

export interface SharedStackProps extends StackProps {
  readonly env: { account: string; region: string };
  /** Where budget alerts go. The repository is public, so it's passed in and never committed. */
  readonly alarmEmail: string;
}

/**
 * What keeps photochem apart from Rexoner in their shared account, plus its budget. Deployed by hand
 * with an admin's credentials, before photochem's CDK bootstrap, which needs the boundary. No
 * workflow can change it.
 */
export class SharedStack extends Stack {
  constructor(scope: Construct, id: string, props: SharedStackProps) {
    super(scope, id, {
      ...props,
      terminationProtection: true,
      // deploys with the caller's own credentials; the others, even BootstraplessSynthesizer, use
      // roles from a bootstrap
      synthesizer: new LegacyStackSynthesizer(),
    });
    const { account, region } = props.env;

    const boundary = new iam.ManagedPolicy(this, "Boundary", {
      managedPolicyName: BOUNDARY_NAME,
      description: "Everything photochem may touch in this account. Caps all of its stage roles",
      statements: boundaryStatements(account, region),
    });

    const admin = new iam.Role(this, "AdminRole", {
      roleName: "photochem-admin",
      description: "For looking at and fixing photochem's resources from a laptop",
      assumedBy: new iam.AccountPrincipal(account),
      managedPolicies: [boundary],
    });
    admin.addToPolicy(
      new iam.PolicyStatement({
        sid: "ReadOwnStacks",
        actions: ["cloudformation:Describe*", "cloudformation:Get*", "cloudformation:List*"],
        resources: [`arn:aws:cloudformation:${region}:${account}:stack/Photochem-*/*`],
      }),
    );

    const deploy = new iam.Role(this, "GithubDeployRole", {
      roleName: "photochem-github-deploy",
      description: "Assumed by photochem's GitHub Actions to deploy stages with CDK",
      maxSessionDuration: Duration.hours(1),
      // the provider exists once per account and belongs to RexonerShared
      assumedBy: new iam.WebIdentityPrincipal(
        `arn:aws:iam::${account}:oidc-provider/${GITHUB_OIDC_HOST}`,
        {
          StringEquals: {
            [`${GITHUB_OIDC_HOST}:aud`]: "sts.amazonaws.com",
            [`${GITHUB_OIDC_HOST}:sub`]: GITHUB_OIDC_SUBJECTS,
          },
        },
      ),
    });
    deploy.addToPolicy(
      new iam.PolicyStatement({
        sid: "AssumeOwnBootstrapRoles",
        actions: ["sts:AssumeRole"],
        resources: [`arn:aws:iam::${account}:role/cdk-${QUALIFIER}-*-${account}-${region}`],
      }),
    );
    deploy.addToPolicy(
      new iam.PolicyStatement({
        sid: "SmokeCheck",
        actions: ["lambda:InvokeFunction"],
        // with and without an alias
        resources: ["", ":*"].map(
          (alias) => `arn:aws:lambda:${region}:${account}:function:photochem-*-health${alias}`,
        ),
      }),
    );

    const webBuckets = `arn:aws:s3:::${webBucketName("*", account)}`;
    deploy.addToPolicy(
      new iam.PolicyStatement({
        sid: "UploadUi",
        actions: ["s3:DeleteObject", "s3:ListBucket", "s3:PutObject"],
        resources: [webBuckets, `${webBuckets}/*`],
      }),
    );
    deploy.addToPolicy(
      new iam.PolicyStatement({
        sid: "RefreshUi",
        actions: ["cloudfront:CreateInvalidation", "cloudfront:GetInvalidation"],
        resources: [`arn:aws:cloudfront::${account}:distribution/*`],
        conditions: { StringEquals: { "aws:ResourceTag/project": "photochem" } },
      }),
    );

    // How distributions sign their requests to the web buckets. It can't be tagged, so a stage
    // allowed to manage its own could change Rexoner's too. All stages share this one.
    const accessControl = new cloudfront.S3OriginAccessControl(this, "WebAccessControl", {
      originAccessControlName: "photochem-web",
      description: "photochem's distributions reading their web buckets",
    });
    new ssm.StringParameter(this, "WebAccessControlId", {
      parameterName: SHARED_PARAMS.originAccessControlId,
      stringValue: accessControl.originAccessControlId,
    });

    // A deploy that creates it waits until its validation CNAME is at GoDaddy. Leave that record
    // there: the certificate renews itself with it
    const certificate = new acm.Certificate(this, "ProdCertificate", {
      domainName: PROD_DOMAIN,
      validation: acm.CertificateValidation.fromDns(),
    });
    new ssm.StringParameter(this, "ProdCertificateArn", {
      parameterName: SHARED_PARAMS.prodCertificateArn,
      stringValue: certificate.certificateArn,
    });

    for (const construct of [boundary, admin, deploy]) {
      Validations.of(construct).acknowledge({
        id: "AwsSolutions-IAM5",
        reason:
          "The wildcards come after a photochem name or need the project=photochem tag, which is the isolation this stack is for",
      });
    }

    const alert = (notificationType: string, threshold: number) => ({
      notification: {
        notificationType,
        threshold,
        thresholdType: "PERCENTAGE",
        comparisonOperator: "GREATER_THAN",
      },
      subscribers: [{ subscriptionType: "EMAIL", address: props.alarmEmail }],
    });
    new budgets.CfnBudget(this, "Budget", {
      budget: {
        budgetName: "photochem-monthly-20",
        budgetType: "COST",
        timeUnit: "MONTHLY",
        budgetLimit: { amount: 20, unit: "USD" },
        // needs `project` activated as a cost allocation tag
        costFilters: { TagKeyValue: ["user:project$photochem"] },
      },
      notificationsWithSubscribers: [alert("ACTUAL", 80), alert("FORECASTED", 100)],
    });

    new CfnOutput(this, "DeployRoleArn", {
      value: deploy.roleArn,
      description: "Set as the AWS_DEPLOY_ROLE_ARN variable on the GitHub repository",
    });
  }
}

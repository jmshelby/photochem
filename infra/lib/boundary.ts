import * as iam from "aws-cdk-lib/aws-iam";
import { BOUNDARY_NAME, QUALIFIER } from "./config.js";

/**
 * Everything photochem may touch in the account it shares with Rexoner. It's both the policy of the
 * CloudFormation role that deploys stages and the permissions boundary of every role a stage
 * creates, so whatever a stage's template says, it can't reach anything else.
 *
 * It allows by name: physical names start with photochem-<stage>-, and the ones CloudFormation
 * makes up start with the stack's name, Photochem-<stage>-. `?hotochem` matches both.
 *
 * CloudFront's and API Gateway's ARNs don't carry a name, so those are limited by the
 * project=photochem tag: to create one it has to be in the request, and for everything else on the
 * resource already. Rexoner's resources have no project tag, so never treat an untagged one as ours,
 * least of all for tagging: tagging it would make it ours.
 */
export function boundaryStatements(account: string, region: string): iam.PolicyStatement[] {
  const arn = (service: string, resource: string) =>
    `arn:aws:${service}:${region}:${account}:${resource}`;
  const stageRoles = ["prod", "pr"].map(
    (stage) => `arn:aws:iam::${account}:role/?hotochem-${stage}-*`,
  );

  const ours = (key: "RequestTag" | "ResourceTag") => ({
    StringEquals: { [`aws:${key}/project`]: "photochem" },
  });
  const distributions = `arn:aws:cloudfront::${account}:distribution/*`;
  // API Gateway's ARNs have no account
  const apis = (path: string) => `arn:aws:apigateway:${region}::${path}`;

  return [
    new iam.PolicyStatement({
      sid: "CreateTagged",
      actions: ["apigateway:POST"],
      resources: [apis("/apis")],
      conditions: ours("RequestTag"),
    }),
    // Has no resource to name: with anything but "*" it's always denied. The tag is what limits it
    new iam.PolicyStatement({
      sid: "CreateTaggedDistribution",
      actions: ["cloudfront:CreateDistribution"],
      resources: ["*"],
      conditions: ours("RequestTag"),
    }),
    new iam.PolicyStatement({
      sid: "ManageTagged",
      actions: [
        "apigateway:*",
        "cloudfront:CreateInvalidation",
        "cloudfront:DeleteDistribution",
        "cloudfront:Get*",
        "cloudfront:ListTagsForResource",
        "cloudfront:TagResource",
        "cloudfront:UpdateDistribution",
      ],
      resources: [apis("/apis/*"), apis("/tags/*"), distributions],
      conditions: ours("ResourceTag"),
    }),
    new iam.PolicyStatement({
      sid: "OwnResources",
      actions: [
        "cloudwatch:*",
        "dynamodb:*",
        "events:*",
        "lambda:*",
        "logs:*",
        "s3:*",
        "scheduler:*",
        "sns:*",
        "sqs:*",
        "ssm:*",
        "states:*",
      ],
      resources: [
        arn("cloudwatch", "alarm:?hotochem-*"),
        `arn:aws:cloudwatch::${account}:dashboard/?hotochem-*`,
        arn("dynamodb", "table/photochem-*"),
        arn("events", "rule/?hotochem-*"),
        arn("lambda", "function:?hotochem-*"),
        arn("logs", "log-group:?hotochem-*"),
        arn("logs", "log-group:/aws/lambda/?hotochem-*"),
        "arn:aws:s3:::photochem-*",
        arn("scheduler", "schedule/*/?hotochem-*"),
        arn("scheduler", "schedule-group/?hotochem-*"),
        arn("sns", "?hotochem-*"),
        arn("sqs", "?hotochem-*"),
        arn("ssm", "parameter/photochem/*"),
        arn("states", "stateMachine:?hotochem-*"),
        arn("states", "execution:?hotochem-*"),
      ],
    }),
    new iam.PolicyStatement({
      sid: "ReadsWithoutAResource",
      actions: ["logs:DescribeLogGroups"],
      resources: ["*"],
    }),
    new iam.PolicyStatement({
      sid: "ReadOwnBootstrap",
      actions: ["s3:GetObject", "s3:GetObjectVersion", "ssm:GetParameter", "ssm:GetParameters"],
      resources: [
        `arn:aws:s3:::cdk-${QUALIFIER}-assets-${account}-${region}/*`,
        arn("ssm", `parameter/cdk-bootstrap/${QUALIFIER}/version`),
      ],
    }),
    // Only roles of stages: photochem-admin, photochem-github-deploy and the bootstrap's roles
    // stay out of a deploy's reach.
    new iam.PolicyStatement({
      sid: "GiveStageRolesPermissions",
      actions: [
        "iam:AttachRolePolicy",
        "iam:CreateRole",
        "iam:DeleteRolePolicy",
        "iam:DetachRolePolicy",
        "iam:PutRolePermissionsBoundary",
        "iam:PutRolePolicy",
      ],
      resources: stageRoles,
      conditions: {
        StringEquals: { "iam:PermissionsBoundary": `arn:aws:iam::${account}:policy/${BOUNDARY_NAME}` },
      },
    }),
    new iam.PolicyStatement({
      sid: "ManageStageRoles",
      actions: [
        "iam:DeleteRole",
        "iam:GetRole",
        "iam:GetRolePolicy",
        "iam:ListAttachedRolePolicies",
        "iam:ListRolePolicies",
        "iam:ListRoleTags",
        "iam:PassRole",
        "iam:TagRole",
        "iam:UntagRole",
        "iam:UpdateAssumeRolePolicy",
        "iam:UpdateRole",
        "iam:UpdateRoleDescription",
      ],
      resources: stageRoles,
    }),
  ];
}

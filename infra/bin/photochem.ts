import { App, Tags, Validations } from "aws-cdk-lib";
import { AwsSolutionsChecks } from "cdk-nag";
import { REGION, SHARED_STACK_NAME } from "../lib/config.js";
import { SharedStack } from "../lib/shared-stack.js";

const app = new App();
const context = (name: string) => app.node.tryGetContext(name) as string | undefined;
const required = (value: string | undefined, hint: string) => {
  if (!value) throw new Error(hint);
  return value;
};

// CDK sets CDK_DEFAULT_ACCOUNT from credentials; CI has none and passes -c account=
const account = required(
  process.env["CDK_DEFAULT_ACCOUNT"] ?? context("account"),
  "No AWS account: sign in, or pass -c account=<id> to only synthesize",
);

new SharedStack(app, SHARED_STACK_NAME, {
  env: { account, region: REGION },
  alarmEmail: required(
    context("alarmEmail"),
    "Pass -c alarmEmail=<address> for the budget alerts (never commit it)",
  ),
});

Tags.of(app).add("project", "photochem");
Validations.of(app).addPlugins(new AwsSolutionsChecks(app));

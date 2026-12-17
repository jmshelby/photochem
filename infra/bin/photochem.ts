import { existsSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { App, Tags, Validations } from "aws-cdk-lib";
import { AwsSolutionsChecks } from "cdk-nag";
import { REGION, SHARED_STACK_NAME } from "../lib/config.js";
import { SharedStack } from "../lib/shared-stack.js";
import { StageStack } from "../lib/stage-stack.js";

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
const env = { account, region: REGION };

// With a stage, that stage and nothing else, so workflows never see the shared stack
const stage = context("stage");
if (stage) {
  const jar = fileURLToPath(new URL("../../backend/target/photochem.jar", import.meta.url));
  const withoutJar = context("withoutJar") === "true"; // to synthesize or destroy
  if (!withoutJar && !existsSync(jar)) {
    throw new Error("No jar: run `clojure -T:build uber` in backend/ first");
  }
  new StageStack(app, `Photochem-${stage}`, { env, stage, jar: withoutJar ? undefined : jar });
  Tags.of(app).add("stage", stage);
} else {
  new SharedStack(app, SHARED_STACK_NAME, {
    env,
    alarmEmail: required(
      context("alarmEmail"),
      "Pass -c alarmEmail=<address> for the budget alerts (never commit it)",
    ),
  });
}

Tags.of(app).add("project", "photochem");
Validations.of(app).addPlugins(new AwsSolutionsChecks(app));

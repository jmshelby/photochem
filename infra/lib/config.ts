export const REGION = "us-east-1";
export const SHARED_STACK_NAME = "PhotochemShared";
/** Caps every role a stage creates, and is all CloudFormation itself may do. */
export const BOUNDARY_NAME = "photochem-boundary";
/** photochem's own CDK bootstrap, separate from Rexoner's. Also in cdk.json. */
export const QUALIFIER = "phchem";

export const GITHUB_OIDC_HOST = "token.actions.githubusercontent.com";
/** Check with `gh api repos/jmshelby/photochem/actions/oidc/customization/sub`. */
export const GITHUB_OIDC_SUBJECTS = [
  "repo:jmshelby/photochem:pull_request",
  "repo:jmshelby/photochem:ref:refs/heads/master",
];

/** Prod's address. jakeshelby.com's DNS stays at GoDaddy, with two CNAMEs for this name. Previews use CloudFront's own. */
export const PROD_DOMAIN = "photo-chemistry.jakeshelby.com";

/** SSM parameters PhotochemShared writes for the stages, so there are no CloudFormation exports. */
export const SHARED_PARAMS = {
  originAccessControlId: "/photochem/shared/originAccessControlId",
  prodCertificateArn: "/photochem/shared/prodCertificateArn",
};

/** Bucket names are global, hence the account. */
export const webBucketName = (stage: string, account: string) => `photochem-${stage}-web-${account}`;

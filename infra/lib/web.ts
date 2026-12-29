import { CfnOutput, Duration, Fn, RemovalPolicy, Validations } from "aws-cdk-lib";
import * as apigwv2 from "aws-cdk-lib/aws-apigatewayv2";
import { HttpLambdaIntegration } from "aws-cdk-lib/aws-apigatewayv2-integrations";
import * as acm from "aws-cdk-lib/aws-certificatemanager";
import * as cloudfront from "aws-cdk-lib/aws-cloudfront";
import * as origins from "aws-cdk-lib/aws-cloudfront-origins";
import type * as lambda from "aws-cdk-lib/aws-lambda";
import * as s3 from "aws-cdk-lib/aws-s3";
import * as ssm from "aws-cdk-lib/aws-ssm";
import { Construct } from "constructs";
import { PROD_DOMAIN, SHARED_PARAMS, webBucketName } from "./config.js";

export interface WebProps {
  readonly stage: string;
  readonly account: string;
  readonly isProd: boolean;
  readonly api: lambda.IFunction;
}

/**
 * The app's one public address: CloudFront in front of the UI's bucket, the API (/api) and the
 * photos (/img), which the API Lambda serves too. Patterned on Rexoner's constructs/web.ts.
 */
export class Web extends Construct {
  constructor(scope: Construct, id: string, { stage, account, isProd, api }: WebProps) {
    super(scope, id);

    // The deploy workflow fills it, and empties it before a preview is destroyed
    const bucket = new s3.Bucket(this, "Bucket", {
      bucketName: webBucketName(stage, account),
      blockPublicAccess: s3.BlockPublicAccess.BLOCK_ALL,
      encryption: s3.BucketEncryption.S3_MANAGED,
      enforceSSL: true,
      removalPolicy: isProd ? RemovalPolicy.RETAIN : RemovalPolicy.DESTROY,
    });
    Validations.of(bucket).acknowledge({
      id: "AwsSolutions-S1",
      reason: "It holds only the built UI, and only CloudFront reads it",
    });

    const httpApi = new apigwv2.HttpApi(this, "HttpApi", {
      apiName: `photochem-${stage}`,
      createDefaultStage: false,
    });
    const routes = httpApi.addRoutes({
      path: "/{proxy+}",
      methods: [apigwv2.HttpMethod.ANY],
      integration: new HttpLambdaIntegration("Api", api),
    });
    const apiStage = httpApi.addStage("LiveStage", {
      stageName: "$default",
      autoDeploy: true,
      // for everyone together: what a script could cost at most
      throttle: { rateLimit: 50, burstLimit: 100 },
    });
    for (const route of routes) {
      Validations.of(route).acknowledge({
        id: "AwsSolutions-APIG4",
        reason: "The app has no logins. Visitors are told apart by a signed cookie the API checks",
      });
    }
    Validations.of(apiStage).acknowledge({
      id: "AwsSolutions-APIG1",
      reason: "The API Lambda logs what matters, and access logs need account-wide log permissions",
    });

    const apiOrigin = new origins.HttpOrigin(Fn.select(2, Fn.split("/", httpApi.apiEndpoint)), {
      protocolPolicy: cloudfront.OriginProtocolPolicy.HTTPS_ONLY,
      readTimeout: Duration.seconds(30),
    });
    const distribution = new cloudfront.Distribution(this, "Distribution", {
      comment: `photochem ${stage}`,
      ...(isProd && {
        domainNames: [PROD_DOMAIN],
        certificate: acm.Certificate.fromCertificateArn(
          this,
          "Certificate",
          ssm.StringParameter.valueForStringParameter(this, SHARED_PARAMS.prodCertificateArn),
        ),
      }),
      httpVersion: cloudfront.HttpVersion.HTTP2_AND_3,
      priceClass: cloudfront.PriceClass.PRICE_CLASS_100,
      defaultRootObject: "index.html",
      defaultBehavior: {
        origin: origins.S3BucketOrigin.withOriginAccessControl(bucket, {
          originAccessControl: cloudfront.S3OriginAccessControl.fromOriginAccessControlId(
            this,
            "AccessControl",
            ssm.StringParameter.valueForStringParameter(this, SHARED_PARAMS.originAccessControlId),
          ),
        }),
        viewerProtocolPolicy: cloudfront.ViewerProtocolPolicy.REDIRECT_TO_HTTPS,
        cachePolicy: cloudfront.CachePolicy.CACHING_OPTIMIZED,
        responseHeadersPolicy: cloudfront.ResponseHeadersPolicy.SECURITY_HEADERS,
      },
      additionalBehaviors: {
        "/api/*": {
          origin: apiOrigin,
          viewerProtocolPolicy: cloudfront.ViewerProtocolPolicy.HTTPS_ONLY,
          allowedMethods: cloudfront.AllowedMethods.ALLOW_ALL,
          cachePolicy: cloudfront.CachePolicy.CACHING_DISABLED,
          originRequestPolicy: cloudfront.OriginRequestPolicy.ALL_VIEWER_EXCEPT_HOST_HEADER,
          responseHeadersPolicy: cloudfront.ResponseHeadersPolicy.SECURITY_HEADERS,
        },
        // cached for as long as the API says, by path alone: no cookie reaches it
        "/img/*": {
          origin: apiOrigin,
          viewerProtocolPolicy: cloudfront.ViewerProtocolPolicy.HTTPS_ONLY,
          cachePolicy: cloudfront.CachePolicy.CACHING_OPTIMIZED,
          responseHeadersPolicy: cloudfront.ResponseHeadersPolicy.SECURITY_HEADERS,
        },
      },
    });
    Validations.of(distribution).acknowledge(
      { id: "AwsSolutions-CFR1", reason: "No geo restriction wanted" },
      { id: "AwsSolutions-CFR2", reason: "A WAF's fixed cost isn't worth it for a throttled prototype" },
      { id: "AwsSolutions-CFR3", reason: "Access logs would add a bucket per stage, for a prototype" },
    );
    if (!isProd) {
      Validations.of(distribution).acknowledge({
        id: "AwsSolutions-CFR4",
        reason: "Previews use CloudFront's own address and certificate",
      });
    }

    // read by the deploy workflow. Url is CloudFront's own on prod too, so its checks don't need GoDaddy
    const output = (name: string, value: string) =>
      new CfnOutput(this, name, { value }).overrideLogicalId(name);
    output("Url", `https://${distribution.distributionDomainName}`);
    output("DistributionId", distribution.distributionId);
    output("WebBucket", bucket.bucketName);
  }
}

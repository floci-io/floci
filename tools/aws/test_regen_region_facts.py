"""Tests for regen_region_facts.

Run with: pytest tools/aws -q  (or: make aws-data-test)
"""
from __future__ import annotations

import json
from pathlib import Path

import pytest

import regen_region_facts as r


GO_ELB = '''
// See https://docs.aws.amazon.com/general/latest/gr/elb.html#elb_region.
var hostedZoneIDPerRegionMap = map[string]string{
	endpoints.UsEast1RegionID:      "Z35SXDOTRQ7X7K",
	endpoints.UsGovEast1RegionID:   "Z166TLBEWOO7G0",
	endpoints.CnNorthwest1RegionID: "ZM7IZAIOVVDZF",
	// endpoints.MxCentral1RegionID: "",
}
'''
GO_ELBV2 = GO_ELB.replace("hostedZoneIDPerRegionMap", "hostedZoneIDPerRegionALBMap") + '''
var hostedZoneIDPerRegionNLBMap = map[string]string{
	endpoints.UsEast1RegionID:      "Z26RNL4JYFTOTI",
	endpoints.UsGovEast1RegionID:   "Z1ZSMQQ6Q24QQ8",
	endpoints.CnNorthwest1RegionID: "ZQEIKTCZ8352D",
}
'''
GO_S3 = '''
var hostedZoneIDsMap = map[string]string{
	endpoints.UsEast1RegionID:      "Z3AQBSTGFYJSTF",
	endpoints.AfSouth1RegionID:     "Z83WF9RJE8B12",
}
'''
GO_CLIENT = '''
func (c *AWSClient) CloudFrontDistributionHostedZoneID(ctx context.Context) string {
	if c.Partition(ctx) == endpoints.AwsCnPartitionID {
		return "Z3RFFRIM2A3IF5" // See https://docs.amazonaws.cn/en_us/aws/latest/userguide/route53.html
	}
	return "Z2FDTNDATAQYW2" // See https://docs.aws.amazon.com/Route53/latest/APIReference/API_AliasTarget.html
}
'''
TS_FACTS = '''
export const ROUTE_53_BUCKET_WEBSITE_ZONE_IDS: { [region: string]: string } = {
  'af-south-1': 'Z11KHD8FBVPUYU',
  'us-isof-south-1': 'Z03376072I8GXC2DXUFXI',
};

enum Partition {
  Default = 'aws',
  Cn = 'aws-cn',
  UsGov = 'aws-us-gov',
  UsIso = 'aws-iso',
  UsIsoB = 'aws-iso-b',
  UsIsoF = 'aws-iso-f',
  EuIsoE = 'aws-iso-e',
  Eusc = 'aws-eusc',
}

export const PARTITION_SAML_SIGN_ON_URL: Partial<Record<Partition, string>> = {
  [Partition.Default]: 'https://signin.aws.amazon.com/saml',
  [Partition.Cn]: 'https://signin.amazonaws.cn/saml',
};
'''
TS_CLOUDFRONT = '''
        mapping: {
          ['aws']: {
            zoneId: 'Z2FDTNDATAQYW2', // docs
          },
          ['aws-cn']: {
            zoneId: 'Z3RFFRIM2A3IF5', // docs
          },
        },
'''
TS_VPCE = '''
  private getDefaultEndpointPrefix(name: string, region: string) {
    const VPC_ENDPOINT_SERVICE_EXCEPTIONS: { [region: string]: string[] } = {
      'cn-northwest-1': ['s3', 'ecr.api',
        'sts'],
      'us-isof-south-1': ['ebs', 'ecr.api'],
    };
    if (VPC_ENDPOINT_SERVICE_EXCEPTIONS[region]?.includes(name)) {
      switch (region) {
        case 'us-isof-south-1':
        case 'us-isof-east-1':
          return 'gov.ic.hci.csp';
        case 'cn-north-1':
        case 'cn-northwest-1':
          return 'cn.com.amazonaws';
      }
    }
    return 'com.amazonaws';
  }

  private getDefaultEndpointSuffix(name: string, region: string) {
    const VPC_ENDPOINT_SERVICE_EXCEPTIONS: { [region: string]: string[] } = {
      'cn-north-1': ['transcribe'],
      'cn-northwest-1': ['transcribe'],
    };
    return VPC_ENDPOINT_SERVICE_EXCEPTIONS[region]?.includes(name) ? '.cn' : '';
  }
'''
GUIDE_COMMERCIAL = """
From the management account of your organization in the commercial Region, sign in to the Organizations console at https://console.aws.amazon.com/organizations
"""
GUIDE_CHINA = """
The Amazon Web Services Management Console is available in both Chinese and English and can be accessed at https://console.amazonaws.cn . The console is dedicated to the China Regions.
"""
GUIDE_GOVCLOUD = """
Sign in to the AWS GovCloud (US) console and open the IAM console at https://console.amazonaws-us-gov.com/iam.

IAM users can now use either the account alias or account number.

Sign in to the AWS GovCloud (US) console and open the IAM console at https://console.amazonaws-us-gov.com/iam.
"""
# the same sentence in the Markdown AWS serves at .../userguide/console.md
GUIDE_CHINA_MARKDOWN = """
The Amazon Web Services Management Console is available in both Chinese and English and can be accessed at [https://console.amazonaws.cn](https://console.amazonaws.cn). The Amazon Web Services Management Console is dedicated to the China Regions.
"""
# the EUSC IAM guide's sign-in page, as the aws-refs docs TextExtractor renders it
GUIDE_EUSC = """
You can also sign in at the following general sign-in endpoint and type your
account ID or account alias manually:

https://eusc-de-east-1.console.amazonaws-eusc.eu/
"""
GUIDES = {"aws": GUIDE_COMMERCIAL, "aws-cn": GUIDE_CHINA, "aws-us-gov": GUIDE_GOVCLOUD, "aws-eusc": GUIDE_EUSC}
# the EUSC IAM guide's SAML console page: the extractor sets each inline code span apart with spaces
GUIDE_EUSC_SAML = """
"Condition": {
"StringEquals": {
"saml:edupersonorgdn": "ExampleOrg",
"saml:aud": "https:// region-code .signin. amazonaws-eusc.eu /saml/acs/ SAMLSP4SHN3UIS2D558H46 "
}
}
"""
# the commercial IAM guide's SAML console page, which gives the same regional form
GUIDE_COMMERCIAL_SAML = """
"Condition": {
"StringEquals": {
"saml:edupersonorgdn": "ExampleOrg",
"saml:aud": "https:// region-code .signin. aws.amazon.com /saml/acs/ SAMLSP4SHN3UIS2D558H46 "
}
}
"""
# the commercial and EUSC IAM guides' SAML assertions pages: the sign-in URL without the provider id
GUIDE_COMMERCIAL_SAML_ASSERTIONS = """
assigns to your SAML provider, which you can find on the Identity provider detail page. The
following example shows the sign-in URL format with the optional region-code .

https:// region-code .signin.aws.amazon.com/saml

https:// region-code .signin.aws.amazon.com/saml/acs/ IdP-ID
"""
GUIDE_EUSC_SAML_ASSERTIONS = """
following example shows the sign-in URL format with the required region-code .

https:// region-code .signin.amazonaws-eusc.eu/saml

https:// region-code .signin.amazonaws-eusc.eu/saml/acs/ IdP-ID
"""
GUIDE_CHINA_CLOUDFRONT = """
You can\u2019t use the default CloudFront domain, *.cloudfront.cn, to serve content. You must add an alternate domain name.
"""
GUIDE_GOVCLOUD_APIGATEWAY = (
    "Amazon API Gateway edge-optimized API and edge-optimized custom domain name are not available.\n\n"
    "The Amazon Route\u00a053 Hosted Zone ID for the regional endpoint in the AWS GovCloud (US-West) Region is"
    " Z1K6XKP9SAGWDV. The Amazon Route\u00a053 Hosted Zone ID for the regional endpoint in the AWS GovCloud (US-East)"
    " Region is Z3SE9ATJYCRCZJ.\n")
GENERAL_REFERENCE_APIGATEWAY = """
Amazon API Gateway control plane

| Region Name  | Region  | Endpoint  | Protocol

| US East (N. Virginia)  | us-east-1  |
apigateway.us-east-1.amazonaws.com

apigateway-fips.us-east-1.amazonaws.com
|
HTTPS

HTTPS

Amazon API Gateway data plane

| Region Name  | Region  | Endpoint  | Protocol  | Route 53 Hosted Zone ID

| US East (N. Virginia)  | us-east-1  | execute-api.us-east-1.amazonaws.com  | HTTPS  |
Z1UJRXOUMOOFQ8

| AWS GovCloud (US-East)  | us-gov-east-1  | execute-api.us-gov-east-1.amazonaws.com  | HTTPS  |
Z3SE9ATJYCRCZJ

| AWS GovCloud (US-West)  | us-gov-west-1  | execute-api.us-gov-west-1.amazonaws.com  | HTTPS  |
Z1K6XKP9SAGWDV

Service quotas
"""
RDS_CLI_EXAMPLE = '''
"Endpoint": {
    "Address": "mydbinstancecf.abcexample.us-east-1.rds.amazonaws.com",
    "Port": 3306,
    "HostedZoneId": "Z2R2ITUGPM61AM"
}
'''
BOTOCORE_CLOUDFRONT = json.dumps({"shapes": {
    "Distribution": {"members": {"DomainName": {"shape": "string", "documentation":
        "<p>The distribution's CloudFront domain name. For example: <code>d111111abcdef8.cloudfront.net</code>.</p>"}}},
    "DistributionSummary": {"members": {"DomainName": {"shape": "string", "documentation":
        "<p>The domain name that corresponds to the distribution, for example,"
        " <code>d111111abcdef8.cloudfront.net</code>.</p>"}}},
}})
PARTITIONS = {"partitions": [
    {"id": "aws", "dnsSuffix": "amazonaws.com", "regions": [{"id": "us-east-1"}, {"id": "af-south-1"}]},
    {"id": "aws-cn", "dnsSuffix": "amazonaws.com.cn", "regions": [{"id": "cn-north-1"}, {"id": "cn-northwest-1"}]},
    {"id": "aws-us-gov", "dnsSuffix": "amazonaws.com", "regions": [
        {"id": "us-gov-east-1", "description": "AWS GovCloud (US-East)"},
        {"id": "us-gov-west-1", "description": "AWS GovCloud (US-West)"}]},
    {"id": "aws-iso-f", "dnsSuffix": "csp.hci.ic.gov", "regions": [{"id": "us-isof-south-1"}]},
    {"id": "aws-eusc", "dnsSuffix": "amazonaws.eu", "regions": [{"id": "eusc-de-east-1"}]},
]}


def write_sources(tmp_path: Path) -> tuple[Path, Path, Path, Path]:
    tf = tmp_path / "terraform"
    cdk = tmp_path / "cdk"
    guides = tmp_path / "guides"
    botocore = tmp_path / "botocore"
    for root, rel, body in [
        (tf, r.TF_ELB, GO_ELB), (tf, r.TF_ELBV2, GO_ELBV2), (tf, r.TF_S3, GO_S3), (tf, r.TF_CLIENT, GO_CLIENT),
        (cdk, r.CDK_FACT_TABLES, TS_FACTS), (cdk, r.CDK_CLOUDFRONT_TARGET, TS_CLOUDFRONT), (cdk, r.CDK_VPC_ENDPOINT, TS_VPCE),
        (guides, r.CLOUDFRONT_SUFFIX_SENTENCES["aws-cn"][0], GUIDE_CHINA_CLOUDFRONT),
        (guides, r.APIGATEWAY_REGIONAL_ZONE_PAGE, GUIDE_GOVCLOUD_APIGATEWAY),
        (guides, r.RDS_ZONE_SENTENCES["us-east-1"][0], RDS_CLI_EXAMPLE),
        (guides, r.SAML_REGIONAL_ACS_SENTENCES["aws-eusc"][0], GUIDE_EUSC_SAML),
        (guides, r.SAML_REGIONAL_ACS_SENTENCES["aws"][0], GUIDE_COMMERCIAL_SAML),
        (guides, r.SAML_REGIONAL_SIGN_IN_SENTENCES["aws"][0], GUIDE_COMMERCIAL_SAML_ASSERTIONS),
        (guides, r.SAML_REGIONAL_SIGN_IN_SENTENCES["aws-eusc"][0], GUIDE_EUSC_SAML_ASSERTIONS),
        (botocore, r.BOTOCORE_CLOUDFRONT, BOTOCORE_CLOUDFRONT),
        (tmp_path, r.APIGATEWAY_ENDPOINTS_PAGE, GENERAL_REFERENCE_APIGATEWAY),
    ] + [(guides, r.CONSOLE_HOST_SENTENCES[partition][0], body) for partition, body in GUIDES.items()]:
        path = root / rel
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(body, encoding="utf-8")
    return tf, cdk, guides, botocore


@pytest.mark.parametrize("camel,region", [
    ("UsEast1", "us-east-1"), ("UsGovEast1", "us-gov-east-1"), ("CnNorthwest1", "cn-northwest-1"),
    ("IlCentral1", "il-central-1"), ("MxCentral1", "mx-central-1"), ("ApSoutheast7", "ap-southeast-7"),
    ("CaWest1", "ca-west-1"), ("EuIsoeWest1", "eu-isoe-west-1"),
])
def test_go_constants_become_region_ids(camel, region):
    assert r.region_id_from_go_constant(camel) == region


def test_parse_go_map_skips_commented_rows():
    assert r.parse_go_map(GO_ELB, "hostedZoneIDPerRegionMap") == {
        "us-east-1": "Z35SXDOTRQ7X7K", "us-gov-east-1": "Z166TLBEWOO7G0", "cn-northwest-1": "ZM7IZAIOVVDZF"}


def test_parse_ts_tables_and_partition_enum():
    assert r.parse_ts_table(TS_FACTS, "ROUTE_53_BUCKET_WEBSITE_ZONE_IDS") == {
        "af-south-1": "Z11KHD8FBVPUYU", "us-isof-south-1": "Z03376072I8GXC2DXUFXI"}
    enum = r.parse_ts_partition_enum(TS_FACTS)
    assert enum["UsIsoB"] == "aws-iso-b" and enum["Eusc"] == "aws-eusc"
    assert r.parse_ts_partition_table(TS_FACTS, "PARTITION_SAML_SIGN_ON_URL", enum) == {
        "aws": "https://signin.aws.amazon.com/saml", "aws-cn": "https://signin.amazonaws.cn/saml"}


def test_cloudfront_zones_from_both_sources_agree():
    assert r.parse_go_cloudfront_zones(GO_CLIENT) == {"aws": "Z2FDTNDATAQYW2", "aws-cn": "Z3RFFRIM2A3IF5"}
    assert r.parse_cdk_cloudfront_zones(TS_CLOUDFRONT) == r.parse_go_cloudfront_zones(GO_CLIENT)


def test_cloudfront_zones_accept_partition_switch_and_eusc():
    source = """
func (c *AWSClient) CloudFrontDistributionHostedZoneID(ctx context.Context) string {
    switch c.Partition(ctx) {
    case endpoints.AwsCnPartitionID:
        return "Z3RFFRIM2A3IF5"
    case endpoints.AwsEuscPartitionID:
        return "Z02010231DDS20FNRTLEC"
    default:
        return "Z2FDTNDATAQYW2" // See https://docs.aws.amazon.com/Route53/latest/APIReference/API_AliasTarget.html
    }
}
"""
    assert r.parse_go_cloudfront_zones(source) == {
        "aws": "Z2FDTNDATAQYW2", "aws-cn": "Z3RFFRIM2A3IF5", "aws-eusc": "Z02010231DDS20FNRTLEC"}


def test_vpc_endpoint_exceptions_are_per_region_and_service():
    services, prefixes, cn_suffix = r.parse_vpc_endpoint_exceptions(TS_VPCE)
    assert services == {"cn-northwest-1": ["ecr.api", "s3", "sts"], "us-isof-south-1": ["ebs", "ecr.api"]}
    assert prefixes["cn-northwest-1"] == "cn.com.amazonaws"
    assert prefixes["us-isof-east-1"] == "gov.ic.hci.csp"
    assert cn_suffix == {"cn-north-1": ["transcribe"], "cn-northwest-1": ["transcribe"]}


def test_console_hosts_come_from_the_guide_sentences(tmp_path):
    _, _, guides, _ = write_sources(tmp_path)
    assert r.parse_console_hosts(guides) == {"aws": "console.aws.amazon.com", "aws-cn": "console.amazonaws.cn",
                                             "aws-us-gov": "console.amazonaws-us-gov.com",
                                             "aws-eusc": "eusc-de-east-1.console.amazonaws-eusc.eu"}
    assert r.guides_present(guides)
    assert not r.guides_present(tmp_path / "nowhere")


def test_the_regional_saml_endpoints_are_the_acs_form_with_placeholders(tmp_path):
    _, _, guides, _ = write_sources(tmp_path)
    assert r.parse_saml_regional_acs_urls(guides) == {
        "aws": "https://{region}.signin.aws.amazon.com/saml/acs/{id}",
        "aws-eusc": "https://{region}.signin.amazonaws-eusc.eu/saml/acs/{id}"}
    page, sentence = r.SAML_REGIONAL_ACS_SENTENCES["aws-eusc"]
    with pytest.raises(ValueError):
        r.parse_guide_sentence('"saml:aud": "https://signin.aws.amazon.com/saml"', sentence, page)


def test_the_regional_saml_sign_in_urls_are_the_form_without_the_provider_id(tmp_path):
    _, _, guides, _ = write_sources(tmp_path)
    assert r.parse_saml_regional_sign_in_urls(guides) == {
        "aws": "https://{region}.signin.aws.amazon.com/saml",
        "aws-eusc": "https://{region}.signin.amazonaws-eusc.eu/saml"}
    page, sentence = r.SAML_REGIONAL_SIGN_IN_SENTENCES["aws"]
    with pytest.raises(ValueError):
        r.parse_guide_sentence("the sign-in URL format with the optional region-code .\n\n"
                               "https:// region-code .signin.aws.amazon.com/saml/acs/ IdP-ID", sentence, page)


@pytest.mark.parametrize(("partition", "domain", "qualifier"), [
    ("aws", "aws.amazon.com", "optional"),
    ("aws-eusc", "amazonaws-eusc.eu", "required"),
])
def test_regional_saml_urls_accept_native_markdown(tmp_path, partition, domain, qualifier):
    _, _, guides, _ = write_sources(tmp_path)
    acs_page, _ = r.SAML_REGIONAL_ACS_SENTENCES[partition]
    acs_example = '"saml:aud": "https://{{region-code}}.signin.DOMAIN/saml/acs/{{SAMLSP4SHN3UIS2D558H46}}"'
    (guides / acs_page).write_text(acs_example.replace("DOMAIN", domain))
    sign_in_page, _ = r.SAML_REGIONAL_SIGN_IN_SENTENCES[partition]
    (guides / sign_in_page).write_text(
        f"The following example shows the sign-in URL format with the {qualifier}\n"
        "`region-code`.\n\n`https://{{region-code}}.signin." + domain + "/saml`\n")

    assert r.parse_saml_regional_acs_urls(guides)[partition] == f"https://{{region}}.signin.{domain}/saml/acs/{{id}}"
    assert r.parse_saml_regional_sign_in_urls(guides)[partition] == f"https://{{region}}.signin.{domain}/saml"


@pytest.mark.parametrize("url", [
    "`https://{{region-code}}.signin.aws.amazon.com/saml",
    "https://{{region-code}}.signin.aws.amazon.com/saml`",
])
def test_regional_saml_sign_in_rejects_an_unpaired_code_delimiter(url):
    page, pattern = r.SAML_REGIONAL_SIGN_IN_SENTENCES["aws"]
    document = f"sign-in URL format with the optional `region-code`.\n\n{url}\n"
    with pytest.raises(ValueError, match="expected one value"):
        r.parse_guide_sentence(document, pattern, page)


@pytest.mark.parametrize("placeholder", ["{{region-code}", "{region-code}}"])
def test_regional_saml_acs_rejects_unbalanced_replaceable_placeholders(placeholder):
    page, pattern = r.SAML_REGIONAL_ACS_SENTENCES["aws"]
    document = GUIDE_COMMERCIAL_SAML.replace("region-code", placeholder)
    with pytest.raises(ValueError, match="expected one value"):
        r.parse_guide_sentence(document, pattern, page)


def test_the_china_cloudfront_suffix_parses_from_the_markdown_escaped_form():
    page, sentence = r.CLOUDFRONT_SUFFIX_SENTENCES["aws-cn"]
    markdown = GUIDE_CHINA_CLOUDFRONT.replace("*.cloudfront.cn", "\\*.cloudfront.cn")
    assert "\\*.cloudfront.cn" in markdown
    assert r.parse_guide_sentence(markdown, sentence, page) == "cloudfront.cn"


def test_the_china_console_host_parses_from_the_markdown_link_form():
    page, sentence = r.CONSOLE_HOST_SENTENCES["aws-cn"]
    assert r.parse_guide_sentence(GUIDE_CHINA_MARKDOWN, sentence, page) == "console.amazonaws.cn"


def test_a_guide_page_without_its_sentence_or_with_two_hosts_is_an_error():
    page, sentence = r.CONSOLE_HOST_SENTENCES["aws-us-gov"]
    with pytest.raises(ValueError, match="configure-account"):
        r.parse_guide_sentence("Sign in to the AWS GovCloud (US) console.", sentence, page)
    with pytest.raises(ValueError, match="console.example.com"):
        r.parse_guide_sentence(GUIDE_GOVCLOUD + GUIDE_GOVCLOUD.replace("console.amazonaws-us-gov.com", "console.example.com"),
                             sentence, page)
    # the China guide's other spelling sits in a different sentence and is not picked up
    page, sentence = r.CONSOLE_HOST_SENTENCES["aws-cn"]
    with pytest.raises(ValueError, match="console.md"):
        r.parse_guide_sentence("a graphical user interface that you access online at https://console.www.amazonaws.cn .",
                             sentence, page)


def test_cloudfront_suffixes_come_from_the_model_example_and_the_china_guide(tmp_path):
    _, _, guides, botocore = write_sources(tmp_path)
    assert r.parse_cloudfront_suffixes(botocore, guides) == {"aws": "cloudfront.net", "aws-cn": "cloudfront.cn"}
    with pytest.raises(ValueError, match="disagree"):
        r.parse_botocore_cloudfront_suffix(BOTOCORE_CLOUDFRONT.replace("cloudfront.net", "cloudfront.example", 1))
    with pytest.raises(ValueError, match="DistributionSummary"):
        r.parse_botocore_cloudfront_suffix(BOTOCORE_CLOUDFRONT.replace(
            "for example, <code>d111111abcdef8.cloudfront.net</code>", "a CloudFront name"))
    page, sentence = r.CLOUDFRONT_SUFFIX_SENTENCES["aws-cn"]
    with pytest.raises(ValueError, match="cloudfront.md"):
        r.parse_guide_sentence("CloudFront is available in the China Regions.", sentence, page)


def test_api_gateway_regional_zones_resolve_the_region_by_its_description():
    assert r.parse_apigateway_regional_zones(GUIDE_GOVCLOUD_APIGATEWAY, PARTITIONS) == {
        "us-gov-west-1": "Z1K6XKP9SAGWDV", "us-gov-east-1": "Z3SE9ATJYCRCZJ"}
    with pytest.raises(ValueError, match="no regional endpoint hosted zone"):
        r.parse_apigateway_regional_zones("Portals are not available.", PARTITIONS)
    with pytest.raises(ValueError, match="not a region description"):
        r.parse_apigateway_regional_zones(GUIDE_GOVCLOUD_APIGATEWAY.replace("(US-West)", "(US-North)"), PARTITIONS)
    with pytest.raises(ValueError, match="two regional hosted zones for us-gov-east-1"):
        r.parse_apigateway_regional_zones(GUIDE_GOVCLOUD_APIGATEWAY.replace("(US-West)", "(US-East)"), PARTITIONS)
    # a page that loses one region's sentence is refused rather than dropping that zone
    west_only = GUIDE_GOVCLOUD_APIGATEWAY.replace(
        " The Amazon Route\u00a053 Hosted Zone ID for the regional endpoint in the AWS GovCloud (US-East)"
        " Region is Z3SE9ATJYCRCZJ.", "")
    assert "(US-West)" in west_only and "(US-East)" not in west_only
    with pytest.raises(ValueError, match="no regional endpoint hosted zone for us-gov-east-1"):
        r.parse_apigateway_regional_zones(west_only, PARTITIONS)


@pytest.mark.parametrize("ending", [" |", " |  ", " |\r\n", "\r\n"])
def test_api_gateway_endpoint_table_accepts_markdown_row_endings(ending):
    table = "| US East | us-east-1 | execute-api.us-east-1.amazonaws.com | HTTPS | Z1UJRXOUMOOFQ8" + ending
    assert r.parse_apigateway_endpoint_zones(table) == {"us-east-1": "Z1UJRXOUMOOFQ8"}


def test_api_gateway_endpoint_table_reads_the_data_plane_rows_only():
    assert r.parse_apigateway_endpoint_zones(GENERAL_REFERENCE_APIGATEWAY) == {
        "us-east-1": "Z1UJRXOUMOOFQ8", "us-gov-east-1": "Z3SE9ATJYCRCZJ", "us-gov-west-1": "Z1K6XKP9SAGWDV"}
    with pytest.raises(ValueError, match="no data plane hosted zone row"):
        r.parse_apigateway_endpoint_zones("Amazon API Gateway control plane\n")
    # a row that loses its zone is refused rather than read as a region AWS does not list
    with pytest.raises(ValueError, match="3 execute-api hosts but 2 readable rows"):
        r.parse_apigateway_endpoint_zones(GENERAL_REFERENCE_APIGATEWAY.replace("Z1UJRXOUMOOFQ8\n", "\n"))
    # a host of another region in the row is not that row's zone
    with pytest.raises(ValueError, match="3 execute-api hosts but 2 readable rows"):
        r.parse_apigateway_endpoint_zones(GENERAL_REFERENCE_APIGATEWAY.replace(
            "execute-api.us-east-1.", "execute-api.us-east-2."))
    with pytest.raises(ValueError, match="two hosted zones for us-east-1"):
        r.parse_apigateway_endpoint_zones(GENERAL_REFERENCE_APIGATEWAY.replace("Service quotas", """
| US East (N. Virginia)  | us-east-1  | execute-api.us-east-1.amazonaws.com  | HTTPS  |
Z9ZZZZZZZZZZZZ
"""))


def test_build_refuses_an_endpoint_table_the_govcloud_guide_contradicts(tmp_path):
    tf, cdk, guides, botocore = write_sources(tmp_path)
    page = tmp_path / r.APIGATEWAY_ENDPOINTS_PAGE
    page.write_text(GENERAL_REFERENCE_APIGATEWAY.replace("Z1K6XKP9SAGWDV", "Z9ZZZZZZZZZZZZ"), encoding="utf-8")
    with pytest.raises(ValueError, match="us-gov-west-1 is Z9ZZZZZZZZZZZZ but gov/govcloud-abp.md states Z1K6XKP9SAGWDV"):
        r.build(tf, cdk, guides, botocore, PARTITIONS)
    # nor one that dropped a GovCloud row
    page.write_text(GENERAL_REFERENCE_APIGATEWAY.replace(
        "| AWS GovCloud (US-East)  | us-gov-east-1  | execute-api.us-gov-east-1.amazonaws.com  | HTTPS  |\nZ3SE9ATJYCRCZJ\n",
        ""), encoding="utf-8")
    with pytest.raises(ValueError, match="us-gov-east-1 is None"):
        r.build(tf, cdk, guides, botocore, PARTITIONS)


def test_rds_example_requires_one_zone_for_the_matching_region():
    page, pattern = r.RDS_ZONE_SENTENCES["us-east-1"]
    assert r.parse_guide_sentence(RDS_CLI_EXAMPLE, pattern, page) == "Z2R2ITUGPM61AM"
    with pytest.raises(ValueError, match="expected one value"):
        r.parse_guide_sentence(RDS_CLI_EXAMPLE.replace("us-east-1", "eu-west-1"), pattern, page)
    with pytest.raises(ValueError, match="expected one value"):
        r.parse_guide_sentence(RDS_CLI_EXAMPLE + RDS_CLI_EXAMPLE.replace("Z2R2ITUGPM61AM", "ZOTHER"), pattern, page)


def test_build_merges_sources_with_terraform_winning_the_s3_conflicts(tmp_path):
    tf, cdk, guides, botocore = write_sources(tmp_path)
    document = r.build(tf, cdk, guides, botocore, PARTITIONS)
    regions = document["regions"]
    assert document["_source"]["rds"] == "https://docs.aws.amazon.com/cli/v1/reference/rds/describe-db-instances.html"
    assert regions["us-east-1"] == {"albHostedZoneId": "Z35SXDOTRQ7X7K", "classicElbHostedZoneId": "Z35SXDOTRQ7X7K",
                                    "nlbHostedZoneId": "Z26RNL4JYFTOTI", "s3WebsiteHostedZoneId": "Z3AQBSTGFYJSTF",
                                    "apiGatewayRegionalHostedZoneId": "Z1UJRXOUMOOFQ8",
                                    "rdsHostedZoneId": "Z2R2ITUGPM61AM"}
    assert regions["af-south-1"]["s3WebsiteHostedZoneId"] == "Z83WF9RJE8B12"
    assert regions["us-isof-south-1"] == {"s3WebsiteHostedZoneId": "Z03376072I8GXC2DXUFXI",
                                          "vpcEndpointExceptionPrefix": "gov.ic.hci.csp",
                                          "vpcEndpointPrefixServices": ["ebs", "ecr.api"]}
    assert regions["cn-northwest-1"]["vpcEndpointCnSuffixServices"] == ["transcribe"]
    assert "cn-north-1" not in regions or "albHostedZoneId" not in regions["cn-north-1"]
    partitions = document["partitions"]
    assert partitions["aws-cn"] == {"vpcEndpointServiceNamePrefix": "cn.com.amazonaws.vpce",
                                    "cloudfrontHostedZoneId": "Z3RFFRIM2A3IF5",
                                    "samlSignOnUrl": "https://signin.amazonaws.cn/saml",
                                    "consoleHost": "console.amazonaws.cn",
                                    "cloudfrontDomainSuffix": "cloudfront.cn"}
    assert partitions["aws"]["cloudfrontDomainSuffix"] == "cloudfront.net"
    assert partitions["aws"]["samlSignOnUrl"] == "https://signin.aws.amazon.com/saml"
    assert partitions["aws"]["samlRegionalAcsUrl"] == "https://{region}.signin.aws.amazon.com/saml/acs/{id}"
    assert partitions["aws"]["samlRegionalSignInUrl"] == "https://{region}.signin.aws.amazon.com/saml"
    assert partitions["aws-us-gov"] == {"vpcEndpointServiceNamePrefix": "com.amazonaws.vpce",
                                        "consoleHost": "console.amazonaws-us-gov.com"}
    assert regions["us-gov-west-1"] == {"apiGatewayRegionalHostedZoneId": "Z1K6XKP9SAGWDV"}
    assert regions["us-gov-east-1"]["apiGatewayRegionalHostedZoneId"] == "Z3SE9ATJYCRCZJ"
    assert regions["us-east-1"]["apiGatewayRegionalHostedZoneId"] == "Z1UJRXOUMOOFQ8"
    assert "apiGatewayRegionalHostedZoneId" not in regions["af-south-1"], "a region with no row stays absent"
    assert document["_source"]["apiGatewayRegionalHostedZones"].startswith(r.APIGATEWAY_ENDPOINTS_URL)
    assert partitions["aws-iso-f"] == {"vpcEndpointServiceNamePrefix": "gov.ic.hci.csp.vpce"}
    assert partitions["aws-eusc"] == {"vpcEndpointServiceNamePrefix": "eu.amazonaws.vpce",
                                      "samlRegionalAcsUrl": "https://{region}.signin.amazonaws-eusc.eu/saml/acs/{id}",
                                      "samlRegionalSignInUrl": "https://{region}.signin.amazonaws-eusc.eu/saml",
                                      "consoleHost": "eusc-de-east-1.console.amazonaws-eusc.eu"}


def test_build_refuses_a_region_the_partition_data_does_not_publish(tmp_path):
    tf, cdk, guides, botocore = write_sources(tmp_path)
    with pytest.raises(ValueError, match="af-south-1"):
        r.build(tf, cdk, guides, botocore, {"partitions": [p for p in PARTITIONS["partitions"] if p["id"] != "aws"]
                          + [{"id": "aws", "dnsSuffix": "amazonaws.com", "regions": [{"id": "us-east-1"}]}]})


def test_cli_write_check_and_self_check(tmp_path, capsys):
    tf, cdk, guides, botocore = write_sources(tmp_path)
    partitions = tmp_path / "partitions.json"
    partitions.write_text(json.dumps(PARTITIONS))
    output = tmp_path / "out" / "region-facts.json"
    common = ["--terraform", str(tf), "--cdk", str(cdk), "--guides", str(guides), "--botocore-data", str(botocore),
              "--partitions", str(partitions), "--output", str(output)]
    assert r.main(["--check"] + common) == 1
    assert r.main(common) == 0
    assert r.main(["--check"] + common) == 0
    assert "is up to date" in capsys.readouterr().out
    # without the checkouts, --check verifies the shape only
    assert r.main(["--check", "--terraform", str(tmp_path / "nowhere"), "--cdk", str(tmp_path / "nowhere"),
                   "--partitions", str(partitions), "--output", str(output)]) == 0
    assert "shape verified only" in capsys.readouterr().out
    # nor with the checkouts but without the guide snapshots, or without the botocore model
    for absent in ("--guides", "--botocore-data"):
        partial = [str(tmp_path / "nowhere") if previous == absent else argument
                   for previous, argument in zip([""] + common, common)]
        assert r.main(["--check"] + partial) == 0, absent
        assert "shape verified only" in capsys.readouterr().out
    output.write_text('{"partitions": {}, "regions": {"us-east-1": {"albHostedZoneId": "nope"}}}')
    assert r.main(["--check", "--terraform", str(tmp_path / "nowhere"), "--cdk", str(tmp_path / "nowhere"),
                   "--partitions", str(partitions), "--output", str(output)]) == 1


def test_repo_file_matches_the_local_checkouts_when_present():
    if (not (r.LOCAL_TERRAFORM / r.TF_ELB).exists() or not (r.LOCAL_CDK / r.CDK_FACT_TABLES).exists()
            or not r.guides_present(r.LOCAL_GUIDES)
            or not (r.LOCAL_BOTOCORE_DATA / r.BOTOCORE_CLOUDFRONT).exists()):
        pytest.skip("local/aws checkouts not present")
    document = r.build(r.LOCAL_TERRAFORM, r.LOCAL_CDK, r.LOCAL_GUIDES, r.LOCAL_BOTOCORE_DATA, json.loads(r.PARTITIONS.read_text(encoding="utf-8")))
    assert r.strip_source(r.render(document)) == r.strip_source(r.OUTPUT.read_text(encoding="utf-8"))


def test_self_check_holds_the_values_to_what_partitions_json_publishes(tmp_path):
    partitions = tmp_path / "partitions.json"
    partitions.write_text(json.dumps(PARTITIONS))
    tf, cdk, guides, botocore = write_sources(tmp_path)
    good = r.build(tf, cdk, guides, botocore, PARTITIONS)
    output = tmp_path / "region-facts.json"

    def problems(mutate):
        document = json.loads(json.dumps(good))
        mutate(document)
        output.write_text(json.dumps(document))
        return r.self_check(output, partitions)

    region = next(iter(good["regions"]))
    partition = next(iter(good["partitions"]))
    accepted = {
        "unchanged": lambda d: None,
        # ap-southeast-1's NLB zone is twelve characters; real zone ids run from twelve to twenty-one
        "twelve-character zone": lambda d: d["regions"][region].update(nlbHostedZoneId="ZKVM4W9LS7TM"),
    }
    rejected = {
        "not a zone id": lambda d: d["regions"][region].update(nlbHostedZoneId="nope"),
        "unpublished region": lambda d: d["regions"].update({"xx-nowhere-1": {}}),
        "wrong endpoint prefix": lambda d: d["partitions"][partition].update(
            vpcEndpointServiceNamePrefix="com.example.vpce"),
        "plain-http SAML URL": lambda d: d["partitions"][partition].update(
            samlSignOnUrl="http://signin.example/saml"),
        "console host with a scheme": lambda d: d["partitions"][partition].update(
            consoleHost="https://console.aws.amazon.com"),
        "console host that is not a console": lambda d: d["partitions"][partition].update(consoleHost="example.com"),
        "missing China console host": lambda d: d["partitions"]["aws-cn"].pop("consoleHost"),
        "missing GovCloud console host": lambda d: d["partitions"]["aws-us-gov"].pop("consoleHost"),
        "missing commercial console host": lambda d: d["partitions"]["aws"].pop("consoleHost"),
        "missing EUSC console host": lambda d: d["partitions"]["aws-eusc"].pop("consoleHost"),
        "missing EUSC SAML endpoint": lambda d: d["partitions"]["aws-eusc"].pop("samlRegionalAcsUrl"),
        "EUSC SAML endpoint without its placeholders": lambda d: d["partitions"]["aws-eusc"].update(
            samlRegionalAcsUrl="https://eusc-de-east-1.signin.amazonaws-eusc.eu/saml/acs/SAMLSP4SHN3UIS2D558H46"),
        "missing commercial CloudFront suffix": lambda d: d["partitions"]["aws"].pop("cloudfrontDomainSuffix"),
        "missing China CloudFront suffix": lambda d: d["partitions"]["aws-cn"].pop("cloudfrontDomainSuffix"),
        "missing us-gov-west-1 API Gateway zone": lambda d: d["regions"]["us-gov-west-1"].pop(
            "apiGatewayRegionalHostedZoneId"),
        "missing us-gov-east-1 API Gateway zone": lambda d: d["regions"]["us-gov-east-1"].pop(
            "apiGatewayRegionalHostedZoneId"),
        "CloudFront suffix that is a whole name": lambda d: d["partitions"][partition].update(
            cloudfrontDomainSuffix="d111111abcdef8.cloudfront.net"),
        "API Gateway zone that is not a zone id": lambda d: d["regions"][region].update(
            apiGatewayRegionalHostedZoneId="regional"),
        "missing partition": lambda d: d["partitions"].pop(partition),
        "partition entry not an object": lambda d: d["partitions"].update({partition: "invalid"}),
        "region entry not an object": lambda d: d["regions"].update({region: ["invalid"]}),
    }
    for label, mutate in accepted.items():
        found = problems(mutate)
        assert found == [], label
    for label, mutate in rejected.items():
        found = problems(mutate)
        assert found, label

"""Tests for partition_literals.

Run with: pytest tools/partition -q  (or: make partition-test)
"""
from __future__ import annotations

import json
from collections import Counter
from pathlib import Path

import pytest

import partition_literals as p


# --------------------------------------------------------------------------- #
# Lexer
# --------------------------------------------------------------------------- #
def literal_texts(src: str) -> list[str]:
    return [literal.text for literal in p.scan_java(src)[0]]


def test_scan_java_extracts_plain_string_literals_with_line_numbers():
    src = 'String a = "arn:aws:s3:::b";\nString b = "x";\n'
    literals, escapes = p.scan_java(src)
    assert [(l.line, l.text) for l in literals] == [(1, "arn:aws:s3:::b"), (2, "x")]
    assert escapes == {}


def test_scan_java_ignores_line_and_block_comments():
    src = (
        '// "arn:aws:iam::123:root" in a line comment\n'
        '/* "arn:aws:iam::123:root"\n   spanning lines */\n'
        '/** {@code arn:aws-us-gov:iam::...} */\n'
        'String a = "kept";\n'
    )
    literals, _ = p.scan_java(src)
    assert [(l.line, l.text) for l in literals] == [(5, "kept")]


def test_scan_java_keeps_double_slash_inside_a_string():
    # A URL is not a comment start, so the host after it must still be seen.
    assert literal_texts('String u = "https://sts.amazonaws.com/x";') == ["https://sts.amazonaws.com/x"]


def test_scan_java_handles_escaped_quotes_and_char_literals():
    src = "char q = '\"'; String s = \"say \\\"hi\\\" arn:aws:sqs\"; char b = '\\\\';"
    assert literal_texts(src) == ['say \\"hi\\" arn:aws:sqs']


def test_scan_java_splits_text_blocks_per_line():
    src = (
        'String policy = """\n'
        '    {"Principal": {"Service": "ec2.amazonaws.com"},\n'
        '     "Resource": "arn:aws:s3:::b/*"}\n'
        '    """;\n'
        'String after = "tail";\n'
    )
    literals, _ = p.scan_java(src)
    assert [l.line for l in literals] == [2, 3, 5]
    assert "ec2.amazonaws.com" in literals[0].text
    assert "arn:aws:s3:::b/*" in literals[1].text
    assert literals[2].text == "tail"


def test_scan_java_records_the_escape_comment_by_line():
    src = (
        'String a = "arn:aws:iam::aws:policy/X"; // partition-literal: managed-policy owner is always aws\n'
        'String b = "arn:aws:iam::aws:policy/Y"; // an ordinary comment\n'
    )
    _, escapes = p.scan_java(src)
    assert escapes == {1: "managed-policy owner is always aws"}


def test_scan_java_escape_needs_a_reason():
    _, escapes = p.scan_java('String a = "arn:aws:x"; // partition-literal:   \n')
    assert escapes == {}


def test_scan_java_escape_may_name_the_categories_it_excuses():
    src = (
        'Pattern a = Pattern.compile("arn:.*:kms:"); // partition-literal[arn-regex]: model pattern\n'
        'Pattern b = Pattern.compile("arn:.*:kms:"); // partition-literal[ arn-regex , arn-slice ]: both\n'
        'Pattern c = Pattern.compile("arn:.*:kms:"); // partition-literal: every category\n'
    )
    _, escapes = p.scan_java(src)
    assert escapes == {1: "model pattern", 2: "both", 3: "every category"}
    assert escapes[1].categories == {"arn-regex"}
    assert escapes[2].categories == {"arn-regex", "arn-slice"}
    assert escapes[1].covers("arn-regex") and not escapes[1].covers("arn-literal")
    assert escapes[3].categories == frozenset() and escapes[3].covers("arn-literal")


@pytest.mark.parametrize("comment", [
    "// partition-literal[arn-regexp]: a typo in the category",
    "// partition-literal[]: no category at all",
])
def test_scan_java_escape_rejects_an_unknown_or_empty_category(comment):
    with pytest.raises(ValueError, match="names no known category"):
        p.scan_java(f'String a = "x"; {comment}\n')


# --------------------------------------------------------------------------- #
# Categories
# --------------------------------------------------------------------------- #
def categories_of(text: str) -> list[str]:
    return [c.name for c in p.CATEGORIES if c.regex.search(text)]


@pytest.mark.parametrize("text", [
    "arn:aws:iam::123456789012:role/x",
    "arn:aws:states:::lambda:invoke",
    "arn:aws-cn:greengrass:::runtime/function/executable",
    "arn:aws-us-gov:iam::aws:policy/AdministratorAccess",
    "^arn:aws:iam::(\\d{12}):role/.+$",
])
def test_arn_literal_matches_any_single_partition_prefix(text):
    assert "arn-literal" in categories_of(text)


@pytest.mark.parametrize("text", [
    # A partition alternation anchored on "aws".
    "^arn:aws[a-zA-Z-]*:sns:[a-z0-9-]+:\\d{12}:.+$",
    "^arn:aws(?:-eusc|-cn|-us-gov|-iso|-iso-[a-z])?:iam::",
    "arn:aws(-[^:]+)?:iam::([0-9]{12})?:role/.+",
    "^arn:aws[^:]*:elasticloadbalancing:",
    "arn:aws(?:-[a-z]{1,5}){0,3}:sso:::instance/",
    "arn:aws\\\\-[a-z]+:s3:::",
    # A class, group, wildcard or escape class where the partition goes.
    "^arn:[a-z0-9-]+:iam::\\\\d{12}:role/.+",
    "^arn:(aws[a-zA-Z-]*)?:iam::",
    "arn:[^:]+:",
    "arn:.*:",
    "arn:.+:kms:",
    "arn:\\\\w+:sqs:",
    "arn:\\\\S*:sqs:",
    "\\\\d{12}|\\\\*|arn:(aws[a-zA-Z-]*):iam::\\\\d{12}:root",
])
def test_arn_regex_matches_a_hand_rolled_partition_segment(text):
    assert categories_of(text) == ["arn-regex"]


@pytest.mark.parametrize("text", [
    "arn:aws:iam::123456789012:role/x",
    "arn:partition:service:region:account-id:resource",
    "arn:${AWS::Partition}:iam::${AWS::AccountId}:root",
    "arn:{partition}:sqs:{region}",
    "arn:%s:iam::%s:role/%s",
    "arn:",
    "an ARN looks like arn:...",
    "arn:*",
    "arn:\\n",
])
def test_arn_regex_does_not_match_a_literal_a_template_or_prose(text):
    assert "arn-regex" not in categories_of(text)


def test_arn_regex_ignores_a_pattern_built_from_partition_regex_but_not_a_comment_naming_it(tmp_path):
    write_java(tmp_path, "a/A.java", (
        'class A {\n'
        '    Pattern ok = Pattern.compile("arn:" + AwsArnUtils.PARTITION_REGEX + ":iam::\\\\d{12}:root");\n'
        '    Pattern bad = Pattern.compile("arn:[^:]+:iam::\\\\d{12}:root"); // not PARTITION_REGEX\n'
        '}\n'
    ))
    rules = [p.AllowRule("pattern", r"\bPARTITION_REGEX\b", "the sanctioned pattern")]
    findings = p.collect_findings(tmp_path, rules)
    assert p.count(findings) == Counter({("arn-regex", "a/A.java"): 1})
    assert [(f.line, f.counted) for f in findings] == [(3, True)]


@pytest.mark.parametrize("text,expected", [
    ("ec2.us-east-1.amazonaws.com", True),
    ("https://signin.aws.amazon.com/saml", True),
    ("d111111abcdef8.cloudfront.net", True),
    ("public.ecr.aws/lambda/java", True),
    ("ec2.cn-north-1.amazonaws.com.cn", True),
    ("ec2.eusc-de-east-1.amazonaws.eu", True),
    ("c2s.ic.gov", True),
    ("ec2.us-isob-east-1.sc2s.sgov.gov", True),
    ("cloud.adc-e.uk", True),
    ("csp.hci.ic.gov", True),
    ("ec2.cn-north-1.api.amazonwebservices.com.cn", True),
    ("api.aws.scloud", True),
    # A host written as a Java regex, its dots escaped, is held to the same rule.
    ("[0-9]{12}\\\\.dkr\\\\.ecr\\\\.[a-z0-9-]+\\\\.amazonaws\\\\.com", True),
    ("[a-z]+\\\\.cloudfront\\\\.net", True),
    ("ecr\\\\.[a-z0-9-]+\\\\.amazonaws\\\\.com\\\\.cn", True),
    ("amazon.com", False),
    ("aws.amazon.com/console", False),
    ("example.gov", False),
    ("adc-e.uk", False),
])
def test_dns_suffix_matches_a_host_of_any_partition(text, expected):
    assert ("dns-suffix" in categories_of(text)) is expected


def test_dns_suffix_counts_a_china_host_once():
    category = p.CATEGORY_BY_NAME["dns-suffix"]
    assert len(category.regex.findall("ec2.cn-north-1.amazonaws.com.cn")) == 1
    assert len(category.regex.findall("ec2.us-isob-east-1.sc2s.sgov.gov")) == 1
    assert len(category.regex.findall("ec2.us-isof-south-1.csp.hci.ic.gov")) == 1


def test_dns_suffix_covers_every_suffix_of_the_vendored_partition_data():
    # The category must name no suffix AWS does not publish and miss none it does. The commercial
    # dual-stack suffix (api.aws, shared with GovCloud) is the one deliberately left out.
    data = json.loads((p.REPO_ROOT / "src/main/resources/aws/partitions.json").read_text(encoding="utf-8"))
    category = p.CATEGORY_BY_NAME["dns-suffix"]
    suffixes = {partition[key] for partition in data["partitions"] for key in ("dnsSuffix", "dualStackDnsSuffix")}
    assert len(suffixes) > 8
    missed = sorted(suffix for suffix in suffixes - {"api.aws"} if not category.regex.search("svc.region." + suffix))
    assert missed == []


@pytest.mark.parametrize("text,expected", [
    ("Z2FDTNDATAQYW2", True),
    ("Z35SXDOTRQ7X7K", True),
    ("Z2FDTNDATAQYW2/extra", False),
    ("ZONE", False),
])
def test_hosted_zone_id_matches_whole_literals_only(text, expected):
    assert ("hosted-zone-id" in categories_of(text)) is expected


@pytest.mark.parametrize("text,expected", [
    ("us-east-1", True),
    ("us-gov-west-1", True),
    ("eusc-de-east-1", True),
    ("us-isob-east-1", True),
    ("ec2.eu-central-1.amazonaws.com", True),
    ("us-east-1a", True),
    ("i-us-east-1", False),
    ("us-east-10x", False),
    ("aws-global", False),
])
def test_region_literal_matches_region_and_zone_ids(text, expected):
    assert ("region-literal" in categories_of(text)) is expected


def test_code_text_blanks_comments_and_text_blocks_and_keeps_strings():
    text = (
        'a = Arn.of("iam", "", x, "r"); // Arn.of("s3", "", y\n'
        '/* Arn.of("x", "", z */ s = "// not a comment";\n'
        'String doc = """\n    Arn.of("iam", "", account, "root")\n    """;\n'
    )
    code = p.code_text(text)
    lines = code.split("\n")
    assert len(lines) == len(text.split("\n"))
    assert lines[0].startswith('a = Arn.of("iam", "", x, "r");')
    assert "s3" not in lines[0]
    assert "Arn.of" not in lines[1]
    assert '"// not a comment"' in lines[1]
    assert "Arn.of" not in "\n".join(lines[2:])


@pytest.mark.parametrize("code, expected", [
    ('Arn.of("iam", "", account, "root")', True),
    ('AwsArnUtils.Arn.of( "s3" , null, "", bucket)', True),
    ('Arn.of("sqs", region, account, name)', False),
    ('Arn.global(partition, "iam", account, "root")', False),
    ('Arn.of("lambda", "us-east-1", account, name)', False),
])
def test_blank_region_arn_matches_a_blank_or_null_region_only(code, expected):
    category = p.CATEGORY_BY_NAME["blank-region-arn"]
    assert (category.regex.search(code) is not None) is expected


def test_blank_region_arn_matches_a_call_split_across_lines(tmp_path):
    write_java(tmp_path, "a/A.java", (
        'class A {\n'
        '    String arn = AwsArnUtils.Arn.of(\n'
        '            "iam", "", account, "root").toString();\n'
        '}\n'
    ))
    findings = p.collect_findings(tmp_path, [])
    assert p.count(findings) == Counter({("blank-region-arn", "a/A.java"): 1})
    assert [f.line for f in findings] == [2]


@pytest.mark.parametrize("code, expected", [
    ('"aws".equals(arn.partition())', True),
    ('!"aws".equalsIgnoreCase(partition)', True),
    ('partition.equals("aws")', True),
    ('Objects.equals(parsed.partition(), "aws")', True),
    ('Objects.equals("aws", partition)', True),
    ('Objects.equals(arn.partition(), "aws")', True),
    ('foo(Objects.equals(a, b), "aws")', False),
    ('Objects.equals(a, b) || log("aws")', False),
    ('switch (arn.partition()) { case "aws" -> 1; default -> 2; }', True),
    ('case "aws":', True),
    ('case "aws-cn", "aws" ->', True),
    ('case "aws", "aws-cn" ->', True),
    ('case "aws-cn" ->', False),
    ('AwsRegions.partitionFor(region).equals(arn.partition())', False),
    ('"aws-cn".equals(partition)', False),
    ('name.equals("awsome")', False),
])
def test_aws_partition_compare_matches_comparisons_with_the_literal_aws(code, expected):
    category = p.CATEGORY_BY_NAME["aws-partition-compare"]
    assert (category.regex.search(code) is not None) is expected


def test_aws_partition_compare_is_counted_and_an_escape_excuses_its_line(tmp_path):
    write_java(tmp_path, "a/A.java", (
        'class A {\n'
        '    boolean commercial = "aws".equals(arn.partition());\n'
        '    boolean managed = "aws".equals(arn.accountId()); // partition-literal: the managed-policy account\n'
        '    // "aws".equals(partition) in a comment never counts\n'
        '}\n'
    ))
    findings = p.collect_findings(tmp_path, [])
    assert p.count(findings) == Counter({("aws-partition-compare", "a/A.java"): 1})
    assert [(f.line, f.counted) for f in findings] == [(2, True), (3, False)]


def test_blank_region_arn_is_a_code_category_and_never_matches_literals(tmp_path):
    write_java(tmp_path, "a/A.java", (
        'class A {\n'
        '    String arn = AwsArnUtils.Arn.of("iam", "", account, "root").toString();\n'
        '    // AwsArnUtils.Arn.of("iam", "", account, "root")\n'
        '    String doc = "Arn.of(\\"iam\\", \\"\\", a, b)";\n'
        '}\n'
    ))
    counted = p.count(p.collect_findings(tmp_path, []))
    assert counted == Counter({("blank-region-arn", "a/A.java"): 1})


@pytest.mark.parametrize("code, expected", [
    ('return "arn:" + partition + ":eks:" + region;', True),
    ('String prefix = "arn:"+AwsRegions.partitionFor(region) + ":ses:";', True),
    ('Pattern.compile("arn:" + AwsArnUtils.PARTITION_REGEX + ":iam::\\\\d{12}:root")', False),
    ('Pattern.compile("arn:" + PARTITION_REGEX + ":sso:::instance/.+")', False),
    ('Pattern.compile("arn:"\n            + AwsArnUtils.PARTITION_REGEX + ":logs:")', False),
    ('String partitionRegexName = "arn:" + PARTITION_REGEX_NAME;', True),
    ('String s = "arn:aws:" + name;', False),
    ('String s = prefix + "arn:";', False),
])
def test_arn_concat_matches_a_concatenated_arn_but_not_a_partition_regex(code, expected):
    category = p.CATEGORY_BY_NAME["arn-concat"]
    assert (category.regex.search(code) is not None) is expected


@pytest.mark.parametrize("code, expected", [
    ('if (value.startsWith("arn:")) {', True),
    ('id != null && id . startsWith( "arn:" )', True),
    ('value.startsWith("arn:aws:")', False),
    ('value.startsWith("arn")', False),
    ('AwsArnUtils.isArn(value)', False),
])
def test_arn_probe_matches_a_bare_arn_prefix_check(code, expected):
    category = p.CATEGORY_BY_NAME["arn-probe"]
    assert (category.regex.search(code) is not None) is expected


@pytest.mark.parametrize("code, expected", [
    ('String[] parts = arn.split(":");', True),
    ('String[] parts = roleArn.split(":", 6);', True),
    ('String[] parts = resourceARN.split(":");', True),
    ('String[] parts = ROLE_ARN.split(":");', True),
    ('String[] parts = getResourceARN().split(":");', True),
    # Six parts is the ARN shape, whatever the value is called.
    ('String[] parts = value.split(":", 6);', True),
    ('String account = principal . split( ":" , 6 )[4];', True),
    ('String[] parts = value.split(":", 2);', False),
    ('String[] parts = value.split(":", 60);', False),
    ('String[] parts = WARNING.split(":");', False),
    ('String account = role.getArn().split(":", 6)[4];', True),
    ('String[] p = arnParts . split( ":" , -1);', True),
    ('String[] parts = fn.getFunctionArn().split(":");', True),
    ('String[] parts = arn.split("/");', False),
    ('String[] parts = warning.split(":");', False),
    ('String[] parts = learnerId.split(":");', False),
    ('String[] parts = value.split(":");', False),
])
def test_arn_split_matches_a_colon_split_of_an_arn_named_value(code, expected):
    category = p.CATEGORY_BY_NAME["arn-split"]
    assert (category.regex.search(code) is not None) is expected


def test_arn_split_counts_a_six_part_split_of_an_arn_named_value_once():
    category = p.CATEGORY_BY_NAME["arn-split"]
    assert len(category.regex.findall('roleArn.split(":", 6); other.split(":", 6);')) == 2


@pytest.mark.parametrize("code, expected", [
    ('if (arn.contains(":sns:")) {', True),
    ('int at = value.indexOf(":role/");', True),
    ('int at = value.lastIndexOf(":assumed-role/");', True),
    ('principal.endsWith(":root")', True),
    ('resource . contains( ":function:" )', True),
    ('value.contains(":log-group:")', True),
    ('value.contains(":")', False),
    ('value.contains("::")', False),
    ('value.endsWith(":rooted")', False),
    ('value.contains("role/")', False),
    ('value.startsWith(":sns:")', False),
    ('value.contains(": not an arn :")', False),
    ('AwsArnUtils.isArnFor(value, "sns", null)', False),
])
def test_arn_contains_matches_a_substring_probe_for_an_arn_segment(code, expected):
    category = p.CATEGORY_BY_NAME["arn-contains"]
    assert (category.regex.search(code) is not None) is expected


@pytest.mark.parametrize("code, expected", [
    ("String name = arn.substring(arn.lastIndexOf('/') + 1);", True),
    ("int at = roleArn.lastIndexOf(':');", True),
    ('int at = topicArn.lastIndexOf("/");', True),
    ('int at = resourceARN . lastIndexOf( ":" );', True),
    ('String[] path = role.getArn().split("/");', True),
    ('String[] path = arn.split("/", 2);', True),
    ("int at = path.lastIndexOf('/');", False),
    ("int at = arn.lastIndexOf('.');", False),
    ("int at = arn.indexOf('/');", False),
    ('String[] path = key.split("/");', False),
    ('String[] parts = arn.split(":");', False),
    ("int at = warning.lastIndexOf(':');", False),
])
def test_arn_slice_matches_an_arn_named_value_cut_by_position(code, expected):
    category = p.CATEGORY_BY_NAME["arn-slice"]
    assert (category.regex.search(code) is not None) is expected


@pytest.mark.parametrize("code, expected", [
    ('String.format("arn:%s:sqs:%s:%s:%s", partition, region, account, name)', True),
    ('String . format(\n        "arn:%s:iam::%s:role/%s", partition, account, name)', True),
    ('"arn:%s:iam::%s:role/%s".formatted(partition, account, name)', True),
    ('static final String FORMAT = "arn:%s:sns:%s:%s:%s";', True),
    ('builder.append("arn:").append(partition)', True),
    ('String.join(":", "arn", partition, "sqs", region, account, name)', True),
    ('private static final String ARN_PREFIX = "arn:";', True),
    ('String.format("%s:%s", a, b)', False),
    ('String.format("arn:aws:sqs:%s", region)', False),
    ('builder.append("arn:aws:")', False),
    ('String.join(":", "a", "b")', False),
    ('boolean bare = value.equals("arn:");', False),
    ('String message = "not an arn:%s";', False),
])
def test_arn_format_matches_format_style_minting(code, expected):
    category = p.CATEGORY_BY_NAME["arn-format"]
    assert (category.regex.search(code) is not None) is expected


@pytest.mark.parametrize("code, expected", [
    ('regionResolver.buildArn("iam", region, "root")', True),
    ('resolver.buildArn( "sts" , region, account, "assumed-role/x")', True),
    ('buildArn("cloudfront", region, "distribution/" + id)', True),
    ('buildArn("organizations", region, resource)', True),
    ('buildArn("route53", region, "hostedzone/" + id)', True),
    ('new AwsArnUtils.Arn(partition, "eks", "", accountId, resource)', True),
    ('new Arn(parsed.partition(), parsed.service(), "", parsed.accountId(), parsed.resource())', True),
    ('new AwsArnUtils.Arn(\n        AwsRegions.partitionFor(region), service, "", accountId, resource)', True),
    ('AwsArnUtils.Arn.of("iam", region, accountId, "role/" + name)', True),
    ('Arn.of( "sts" , session.region(), account, resource)', True),
    ('Arn.of("iam", "", accountId, "root")', False),
    ('Arn.of("iam", null, accountId, "root")', False),
    ('Arn.of("sqs", region, accountId, name)', False),
    ('regionResolver.buildGlobalArn("iam", "root")', False),
    ('regionResolver.buildArn("sqs", region, name)', False),
    ('regionResolver.buildArn("iam-roles-anywhere", region, name)', False),
    ('new AwsArnUtils.Arn(partition, "sqs", region, accountId, "")', False),
    ('new AwsArnUtils.Arn(partition, "", region, accountId, resource)', False),
    ('new Arn(partition, service, region, accountId, resource)', False),
    ('Arn.global(partition, "iam", accountId, "root")', False),
])
def test_global_arn_region_matches_a_global_service_minted_with_a_region(code, expected):
    category = p.CATEGORY_BY_NAME["global-arn-region"]
    assert (category.regex.search(code) is not None) is expected


def test_new_arn_shape_categories_count_code_only_and_honour_an_escape(tmp_path):
    write_java(tmp_path, "a/A.java", (
        'class A {\n'
        '    boolean sns = arn.contains(":sns:");\n'
        "    String name = arn.substring(arn.lastIndexOf('/') + 1);\n"
        '    String minted = String.format("arn:%s:sqs:%s", partition, region);\n'
        '    String root = resolver.buildArn("iam", region, "root");\n'
        '    // arn.contains(":sns:"), arn.lastIndexOf(\'/\'), "arn:%s", buildArn("iam", r, x) never count here\n'
        '    String doc = "arn.contains(\\":sns:\\") and buildArn(\\"iam\\", r, x)";\n'
        '    String block = """\n'
        '        arn.contains(":sns:") "arn:%s" buildArn("iam", region, "root")\n'
        '        """;\n'
        '    boolean kept = arn.contains(":sns:"); // partition-literal: a policy condition, not an ARN test\n'
        '}\n'
    ))
    findings = p.collect_findings(tmp_path, [])
    assert p.count(findings) == Counter({
        ("arn-contains", "a/A.java"): 1,
        ("arn-slice", "a/A.java"): 1,
        ("arn-format", "a/A.java"): 1,
        ("global-arn-region", "a/A.java"): 1,
    })
    assert [(f.category, f.line, f.counted) for f in findings if f.category == "arn-contains"] == [
        ("arn-contains", 2, True), ("arn-contains", 11, False)]


def test_arn_shape_categories_count_code_only_and_honour_an_escape(tmp_path):
    write_java(tmp_path, "a/A.java", (
        'class A {\n'
        '    String arn = "arn:" + partition + ":sqs:" + region;\n'
        '    boolean probe = value.startsWith("arn:");\n'
        '    String[] parts = arn.split(":", 6);\n'
        '    // "arn:" + partition, value.startsWith("arn:"), arn.split(":") in a comment never count\n'
        '    String doc = "arn.split(\\":\\")";\n'
        '    String[] kept = arn.split(":", 6); // partition-literal: the one ARN parser\n'
        '}\n'
    ))
    findings = p.collect_findings(tmp_path, [])
    assert p.count(findings) == Counter({
        ("arn-concat", "a/A.java"): 1,
        ("arn-probe", "a/A.java"): 1,
        ("arn-split", "a/A.java"): 1,
    })
    assert [(f.category, f.line, f.counted) for f in findings if f.category == "arn-split"] == [
        ("arn-split", 4, True), ("arn-split", 7, False)]


def test_every_category_is_gated():
    assert {c.name for c in p.CATEGORIES if c.gated} == {c.name for c in p.CATEGORIES}


# --------------------------------------------------------------------------- #
# Findings, allow-list, escapes
# --------------------------------------------------------------------------- #
def write_java(root: Path, rel: str, body: str) -> Path:
    path = root / rel
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(body, encoding="utf-8")
    return path


def test_collect_findings_counts_each_occurrence_and_skips_comments(tmp_path):
    write_java(tmp_path, "a/A.java", (
        'class A {\n'
        '    // "arn:aws:iam::1:root"\n'
        '    String two = "arn:aws:s3:::x arn:aws:s3:::y";\n'
        '    String host = "sqs.us-east-1.amazonaws.com";\n'
        '}\n'
    ))
    findings = p.collect_findings(tmp_path, [])
    counted = p.count(findings)
    assert counted == Counter({
        ("arn-literal", "a/A.java"): 2,
        ("dns-suffix", "a/A.java"): 1,
        ("region-literal", "a/A.java"): 1,
    })
    assert {f.line for f in findings} == {3, 4}


def test_allowlist_file_and_pattern_excuse_but_still_report(tmp_path):
    write_java(tmp_path, "ns/AwsNamespaces.java", 'class N { String s3 = "http://s3.amazonaws.com/doc/2006-03-01/"; }\n')
    # A pattern excuses the whole source line, so the counted host sits on its own line.
    write_java(tmp_path, "s3/Acl.java", (
        'class A {\n'
        '    String g = "http://acs.amazonaws.com/groups/global/AllUsers";\n'
        '    String h = "s3.amazonaws.com";\n'
        '}\n'
    ))
    rules = [
        p.AllowRule("file", "ns/AwsNamespaces.java", "namespaces are invariant"),
        p.AllowRule("pattern", r"acs\.amazonaws\.com/groups/", "canned ACL URIs"),
    ]
    findings = p.collect_findings(tmp_path, rules)
    assert p.count(findings) == Counter({("dns-suffix", "s3/Acl.java"): 1})
    excuses = sorted(f.excuse for f in findings if f.excuse)
    assert excuses == [
        "allowlist file: namespaces are invariant",
        "allowlist pattern 'acs\\\\.amazonaws\\\\.com/groups/': canned ACL URIs",
    ]


def test_escape_comment_excuses_only_its_own_line(tmp_path):
    write_java(tmp_path, "x/X.java", (
        'class X {\n'
        '    String a = "arn:aws:iam::aws:policy/A"; // partition-literal: owner slot is literal aws\n'
        '    String b = "arn:aws:iam::aws:policy/B";\n'
        '}\n'
    ))
    findings = p.collect_findings(tmp_path, [])
    assert p.count(findings) == Counter({("arn-literal", "x/X.java"): 1})
    escaped = [f for f in findings if f.excuse]
    assert [(f.line, f.excuse) for f in escaped] == [(2, "escape: owner slot is literal aws")]


def test_a_category_escape_excuses_only_the_category_it_names(tmp_path):
    write_java(tmp_path, "x/X.java", (
        'class X {\n'
        '    boolean a = Pattern.matches("arn:.*:sns:.*", arn) && arn.contains(":sns:"); '
        '// partition-literal[arn-regex]: model pattern\n'
        '    boolean b = Pattern.matches("arn:.*:sns:.*", arn) && arn.contains(":sns:"); '
        '// partition-literal: both excused\n'
        '}\n'
    ))
    findings = p.collect_findings(tmp_path, [])
    assert p.count(findings) == Counter({("arn-contains", "x/X.java"): 1})
    assert sorted((f.category, f.line, f.excuse) for f in findings) == [
        ("arn-contains", 2, None),
        ("arn-contains", 3, "escape: both excused"),
        ("arn-regex", 2, "escape: model pattern"),
        ("arn-regex", 3, "escape: both excused"),
    ]


def test_collect_findings_names_the_file_of_an_escape_with_an_unknown_category(tmp_path):
    write_java(tmp_path, "x/X.java", 'class X { String a = "x"; } // partition-literal[nope]: typo\n')
    with pytest.raises(ValueError, match=r"x/X\.java: line 1: .*nope"):
        p.collect_findings(tmp_path, [])


def test_allowlist_pattern_is_matched_against_code_not_a_trailing_comment(tmp_path):
    write_java(tmp_path, "a/A.java", (
        'class A {\n'
        '    String a = "arn:" + partition + ":sqs:"; // PARTITION_REGEX\n'
        '    String b = "arn:" + partition + ":sqs:"; /* PARTITION_REGEX */\n'
        '    Pattern c = Pattern.compile("arn:" + PARTITION_REGEX + ":sqs:us-east-1:.*");\n'
        '    String d = "PARTITION_REGEX us-east-1";\n'
        '}\n'
    ))
    rules = [p.AllowRule("pattern", r"\bPARTITION_REGEX\b", "the sanctioned pattern")]
    findings = p.collect_findings(tmp_path, rules)
    assert p.count(findings) == Counter({("arn-concat", "a/A.java"): 2})
    assert sorted((f.category, f.line, f.counted) for f in findings) == [
        ("arn-concat", 2, True), ("arn-concat", 3, True),
        ("region-literal", 4, False), ("region-literal", 5, False)]


def test_allowlist_pattern_still_matches_inside_a_text_block(tmp_path):
    write_java(tmp_path, "a/A.java", (
        'class A {\n'
        '    String xml = """\n'
        '        <Grantee><URI>http://acs.amazonaws.com/groups/global/AllUsers</URI></Grantee>\n'
        '        """;\n'
        '}\n'
    ))
    rules = [p.AllowRule("pattern", r"acs\.amazonaws\.com/groups/", "canned ACL URIs")]
    findings = p.collect_findings(tmp_path, rules)
    assert p.count(findings) == Counter()
    assert [(f.category, f.line) for f in findings] == [("dns-suffix", 3)]


def test_code_text_keeps_text_blocks_on_request_and_still_blanks_comments():
    text = 'String a = """\n    kept // not a comment\n    """; // gone\n/* gone */ String b = "kept";\n'
    kept = p.code_text(text, keep_text_blocks=True)
    assert "kept // not a comment" in kept
    assert "gone" not in kept
    assert len(kept) == len(text)


def test_load_allowlist_rejects_an_entry_without_a_reason(tmp_path):
    allowlist = tmp_path / "allowlist.yaml"
    allowlist.write_text("patterns:\n  - regex: foo\n    reason: '  '\n")
    with pytest.raises(ValueError, match="no reason"):
        p.load_allowlist(allowlist)


def test_load_allowlist_reads_files_and_patterns(tmp_path):
    allowlist = tmp_path / "allowlist.yaml"
    allowlist.write_text(
        "files:\n  - path: a/B.java\n    reason: why\npatterns:\n  - regex: x\\.y\n    reason: because\n"
    )
    assert p.load_allowlist(allowlist) == [
        p.AllowRule("file", "a/B.java", "why"),
        p.AllowRule("pattern", "x\\.y", "because"),
    ]


def test_repo_allowlist_loads_and_every_pattern_compiles():
    import re
    for rule in p.load_allowlist(p.ALLOWLIST):
        if rule.kind == "pattern":
            re.compile(rule.value)


# --------------------------------------------------------------------------- #
# Baseline and the gate
# --------------------------------------------------------------------------- #
def findings_for(tmp_path: Path, files: dict[str, str]) -> list[p.Finding]:
    for rel, body in files.items():
        write_java(tmp_path, rel, body)
    return p.collect_findings(tmp_path, [])


def test_baseline_round_trips_gated_categories(tmp_path):
    findings = findings_for(tmp_path, {
        "a/A.java": 'class A { String r = "us-east-1"; String a = "arn:aws:s3:::b"; }\n',
    })
    baseline = tmp_path / "baseline.tsv"
    written = p.write_baseline(baseline, findings)
    assert written == Counter({("arn-literal", "a/A.java"): 1, ("region-literal", "a/A.java"): 1})
    assert p.read_baseline(baseline) == written
    assert baseline.read_text().startswith("# category\tpath\tcount\n")
    assert all(line.startswith("#") for line in baseline.read_text().splitlines()[:3])


def test_check_gates_every_arn_shape_category_against_an_empty_baseline(tmp_path):
    findings = findings_for(tmp_path, {
        "a/Regex.java": 'class A { Pattern p = Pattern.compile("arn:[^:]+:iam::"); }\n',
        "a/Contains.java": 'class A { boolean b = value.contains(":sns:"); }\n',
        "a/Slice.java": "class A { int at = arn.lastIndexOf('/'); }\n",
        "a/Split.java": 'class A { String[] parts = value.split(":", 6); }\n',
        "a/Format.java": 'class A { String s = "arn:%s:sqs".formatted(partition); }\n',
        "a/Global.java": 'class A { String s = resolver.buildArn("iam", region, "root"); }\n',
        "a/Host.java": 'class A { String s = "ec2.cn-north-1.amazonaws.com.cn"; }\n',
    })
    heads = sorted(problem.split("\n")[0] for problem in p.check(findings, Counter()))
    assert heads == [
        "a/Contains.java: 1 arn-contains literal(s) with no baseline entry for this file",
        "a/Format.java: 1 arn-format literal(s) with no baseline entry for this file",
        "a/Global.java: 1 global-arn-region literal(s) with no baseline entry for this file",
        "a/Host.java: 1 dns-suffix literal(s) with no baseline entry for this file",
        "a/Host.java: 1 region-literal literal(s) with no baseline entry for this file",
        "a/Regex.java: 1 arn-regex literal(s) with no baseline entry for this file",
        "a/Slice.java: 1 arn-slice literal(s) with no baseline entry for this file",
        "a/Split.java: 1 arn-split literal(s) with no baseline entry for this file",
    ]


def test_check_fails_growth_of_a_recorded_arn_shape_count(tmp_path):
    findings = findings_for(tmp_path, {
        "a/A.java": 'class A {\n boolean a = v.contains(":sns:");\n boolean b = v.contains(":sqs:");\n}\n',
    })
    problems = p.check(findings, Counter({("arn-contains", "a/A.java"): 1}))
    assert len(problems) == 1 and "arn-contains grew from 1 to 2" in problems[0]
    assert "isArnFor" in problems[0]


def test_read_baseline_rejects_malformed_rows(tmp_path):
    baseline = tmp_path / "baseline.tsv"
    baseline.write_text("arn-literal\ta/A.java\n")
    with pytest.raises(ValueError, match="malformed"):
        p.read_baseline(baseline)
    baseline.write_text("nope\ta/A.java\t1\n")
    with pytest.raises(ValueError, match="unknown category"):
        p.read_baseline(baseline)


def test_check_is_green_when_counts_match(tmp_path):
    findings = findings_for(tmp_path, {"a/A.java": 'class A { String a = "arn:aws:s3:::b"; }\n'})
    baseline = Counter({("arn-literal", "a/A.java"): 1})
    assert p.check(findings, baseline) == []


def test_check_fails_a_literal_in_a_file_the_baseline_does_not_know(tmp_path):
    findings = findings_for(tmp_path, {"n/New.java": 'class N { String a = "arn:aws:s3:::b"; }\n'})
    problems = p.check(findings, Counter())
    assert len(problems) == 1
    assert "1 arn-literal literal(s) with no baseline entry for this file" in problems[0]
    assert "n/New.java:1:" in problems[0]
    assert "AwsArnUtils" in problems[0]


def test_check_fails_growth_and_lists_every_occurrence(tmp_path):
    findings = findings_for(tmp_path, {
        "a/A.java": 'class A {\n String a = "arn:aws:s3:::b";\n String c = "arn:aws:s3:::d";\n}\n',
    })
    baseline = Counter({("arn-literal", "a/A.java"): 1})
    problems = p.check(findings, baseline)
    assert len(problems) == 1
    assert "arn-literal grew from 1 to 2" in problems[0]
    assert "a/A.java:2:" in problems[0] and "a/A.java:3:" in problems[0]


def test_check_fails_a_drop_until_the_baseline_is_regenerated(tmp_path):
    findings = findings_for(tmp_path, {"a/A.java": 'class A { String a = "clean"; }\n'})
    baseline = Counter({("arn-literal", "a/A.java"): 3})
    problems = p.check(findings, baseline)
    assert len(problems) == 1
    assert "dropped from 3 to 0" in problems[0]
    assert "make partition-baseline" in problems[0]


def test_check_gates_region_literals_too(tmp_path):
    findings = findings_for(tmp_path, {"a/A.java": 'class A { String r = "us-east-1"; String z = "us-west-2"; }\n'})
    problems = p.check(findings, Counter())
    assert len(problems) == 1 and "2 region-literal literal(s)" in problems[0]


def test_check_treats_an_escaped_literal_as_absent(tmp_path):
    findings = findings_for(tmp_path, {
        "a/A.java": 'class A { String a = "arn:aws:s3:::b"; // partition-literal: fixture\n}\n',
    })
    assert p.check(findings, Counter()) == []


# --------------------------------------------------------------------------- #
# Audit and CLI
# --------------------------------------------------------------------------- #
def test_package_of_groups_by_service_and_falls_back_to_the_parent():
    root = p.PACKAGE_ROOT.relative_to(p.REPO_ROOT).as_posix()
    assert p.package_of(f"{root}/services/s3/S3Service.java") == "services/s3"
    assert p.package_of(f"{root}/core/common/AwsArnUtils.java") == "core/common"
    assert p.package_of(f"{root}/config/EmulatorConfig.java") == "config"
    assert p.package_of(f"{root}/services/s3/model/Bucket.java") == "services/s3"
    assert p.package_of("elsewhere/x/Y.java") == "elsewhere/x"


def test_format_audit_lists_totals_escapes_and_allowlist_hits(tmp_path):
    write_java(tmp_path, "a/A.java", (
        'class A {\n'
        ' String a = "arn:aws:s3:::b";\n'
        ' String e = "arn:aws:s3:::c"; // partition-literal: fixture value\n'
        ' String g = "http://acs.amazonaws.com/groups/global/AllUsers";\n'
        '}\n'
    ))
    rules = [p.AllowRule("pattern", r"acs\.amazonaws\.com/groups/", "canned ACL")]
    findings = p.collect_findings(tmp_path, rules)
    report = p.format_audit(findings, Counter({("arn-literal", "a/A.java"): 4}))
    assert "escapes (// partition-literal: <reason>): 1" in report
    assert "fixture value" in report
    assert "allow-listed occurrences: 1" in report
    assert "arn-literal 4 -> 1" in report


def test_cli_check_and_write_baseline(tmp_path, capsys):
    write_java(tmp_path / "src", "a/A.java", 'class A { String a = "arn:aws:s3:::b"; }\n')
    allowlist = tmp_path / "allowlist.yaml"
    allowlist.write_text("files: []\npatterns: []\n")
    baseline = tmp_path / "baseline.tsv"
    common = ["--source", str(tmp_path / "src"), "--allowlist", str(allowlist), "--baseline", str(baseline)]

    assert p.main(["--check"] + common) == 1
    assert "no baseline entry" in capsys.readouterr().out

    assert p.main(["--write-baseline"] + common) == 0
    assert "1 gated literal(s) across 1 file(s)" in capsys.readouterr().out

    assert p.main(["--check"] + common) == 0
    assert "match baseline.tsv (1 gated occurrence(s) remaining)" in capsys.readouterr().out

    assert p.main(["--audit"] + common) == 0
    out = capsys.readouterr().out
    assert "arn-literal" in out and "total" in out

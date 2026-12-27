#!/usr/bin/env python3
"""Tests for fetch_iam_global_condition_keys.py, on pages in the IAM user guide's markup."""
from __future__ import annotations

import pytest

import fetch_iam_global_condition_keys as f


def entry(key: str, anchor: str, *paragraphs: str, availability: str, data_type: str = "String",
          services: tuple[str, ...] = (), example: str | None = None) -> str:
    """A key entry as the global condition keys page lays one out, with the list of the services supporting its key
    after the paragraphs when it gives one, and its example value last when it gives one."""
    listed = ("" if not services else "<p>The following services support this key:</p>"
              + '<div class="itemizedlist"><ul class="itemizedlist">'
              + "".join(f'<li class="listitem"><p>{service}</p></li>' for service in services) + "</ul></div>")
    return (f'<h3 id="condition-keys-{anchor}">{key}</h3>' + "".join(f"<p>{p}</p>" for p in paragraphs) + listed
            + '<div class="itemizedlist"><ul class="itemizedlist">'
            + f'<li class="listitem"><p><b>Availability</b> – {availability}</p></li>'
            + f'<li class="listitem"><p><b>Data type</b> – <a href="x">{data_type}</a></p></li>'
            + '<li class="listitem"><p><b>Value type</b> – Single-valued</p></li>'
            + ("" if example is None else f'<li class="listitem"><p><b>Example value</b> – {example}</p></li>')
            + "</ul></div>")


# The sentence of each key's entry giving what it takes its value from, of the keys the page lays out alike.
OTHER_VALUE_SENTENCES = (
    ("aws:PrincipalOrgID", "Use this key to compare the identifier of the organization in AWS Organizations to which "
                           "the requesting principal belongs with the identifier specified in the policy."),
    ("aws:PrincipalOrgPaths", "Use this key to compare the AWS Organizations path for the principal who is making the "
                              "request to the path in the policy."),
    ("aws:PrincipalTag/tag-key", "Use this key to compare the tag attached to the principal making the request with "
                                 "the tag that you specify in the policy."),
    ("aws:PrincipalType", "Use this key to compare the type of principal making the request with the principal type "
                          "that you specify in the policy."),
    ("aws:userid", "Use this key to compare the requester's principal identifier with the ID that you specify in the "
                   "policy."),
    ("aws:username", "Use this key to compare the requester's user name with the user name that you specify in the "
                     "policy."),
    ("aws:PrincipalIsAWSService", "Use this key to check whether the call to your resource is being made directly by "
                                  "an AWS service principal."),
    ("aws:PrincipalServiceName", "Use this key to compare the service principal name in the policy with the service "
                                 "principal that is making requests to your resources."),
    ("aws:PrincipalServiceNamesList", "This key provides a list of all service principal names that belong to the "
                                      "service."),
    ("aws:SourceAccount", "Use this key to compare the account ID of the resource making a service-to-service request "
                          "with the account ID that you specify in the policy, but only when the request is made by "
                          "an AWS service principal."),
    ("aws:SourceArn", "Use this key to compare the Amazon Resource Name (ARN) of the resource making a "
                      "service-to-service request with the ARN that you specify in the policy, but only when the "
                      "request is made by an AWS service principal."),
    ("aws:TokenIssueTime", "Use this key to compare the date and time that temporary security credentials were issued "
                           "with the date and time that you specify in the policy."),
    ("aws:MultiFactorAuthAge", "Use this key to compare the number of seconds since the requesting principal was "
                               "authorized using MFA with the number that you specify in the policy."),
    ("aws:MultiFactorAuthPresent", "Use this key to check whether multi-factor authentication (MFA) was used to "
                                   "validate the temporary security credentials that made the request."),
    ("aws:SourceIdentity", "Use this key to compare the source identity that was set by the principal with the source "
                           "identity that you specify in the policy."),
    ("aws:CurrentTime", "Use this key to compare the date and time of the request with the date and time that you "
                        "specify in the policy."),
    ("aws:EpochTime", "Use this key to compare the date and time of the request in epoch or Unix time with the value "
                      "that you specify in the policy."),
    ("aws:RequestTag/tag-key", "Use this key to compare the tag key-value pair that was passed in the request with the "
                               "tag pair that you specify in the policy."),
    ("aws:TagKeys", "Use this key to compare the tag keys in a request with the keys that you specify in the policy."),
    ("aws:ResourceAccount", "Use this key to compare the requested resource owner's AWS account ID with the resource "
                            "account in the policy."),
    ("aws:ResourceTag/tag-key", "Use this key to compare the tag key-value pair that you specify in the policy with "
                                "the key-value pair attached to the resource."))

KEYS = ('<html><body><h2 id="condition-keys-principal-properties">Properties of the principal</h2>'
        + entry("aws:PrincipalAccount", "principalaccount",
                "Use this key to compare the account to which the requesting principal belongs with the account "
                "identifier that you specify in the policy. For anonymous requests, the request context returns "
                "anonymous.",
                availability="This key is included in the request context for all requests, including anonymous "
                             "requests.")
        + entry("aws:PrincipalArn", "principalarn", "Use this key to compare the Amazon Resource Name (ARN) of the "
                "principal that made the request with the ARN that you specify in the policy.",
                availability="This key is included in the request context for all signed requests. Anonymous "
                             "requests do not include this key.", data_type="ARN")
        + "".join(entry(key, key.lower().removeprefix("aws:").replace("/", "-"), sentence,
                        availability="This key is included in the request context.")
                  for key, sentence in OTHER_VALUE_SENTENCES)
        + '<h2 id="condition-keys-network-properties">Properties of the network</h2>'
        + entry("aws:SourceIp", "sourceip",
                "Use this key to compare the requester's IP address with the IP address that you specify in the "
                "policy.",
                "When AWS services make calls to other AWS services on your behalf (service-to-service calls), "
                "certain network-specific authorization context is redacted.",
                availability="This key is included in the request context, except when the requester uses a VPC "
                             "endpoint to make the request.", data_type="IP address")
        + entry("aws:SourceVpc", "sourcevpc", "Use this key to check whether the request travels through the VPC that "
                "the VPC endpoint is attached to.",
                availability="This key is included in the request context only if the requester uses a VPC endpoint "
                             "to make the request.")
        + entry("aws:SourceVpcArn", "sourcevpcarn", "Use this key to verify the ARN of the VPC that a request passed "
                "through using a VPC endpoint. This key returns the ARN of the VPC to which the VPC endpoint is "
                "attached.",
                availability="This key is included in the request context for supported services when a request is "
                             "made through a VPC endpoint. The key is not included for requests made through public "
                             "service endpoints.", data_type="ARN",
                services=('Amazon Simple Storage Service (prefix: <a href="x"><code class="code">s3</code></a>)',
                          'AWS Identity and Access Management (except for the <code class="code">iam:PassRole</code> '
                          'action) (prefix: <a href="x"><code class="code">iam</code></a>)'),
                example='<code class="code">arn:aws:ec2:us-east-1:123456789012:vpc/vpc-0e9801d129EXAMPLE</code>')
        + entry("aws:SourceVpce", "sourcevpce", "Use this key to compare the VPC endpoint identifier of the request "
                "with the endpoint ID that you specify in the policy.",
                availability="This key is included in the request context only if the requester uses a VPC endpoint "
                             "to make the request.")
        + entry("aws:VpceAccount", "vpceaccount", "Use this key to compare the AWS account ID that owns the VPC "
                "endpoint through which the request was made with the account ID that you specify in the policy.",
                availability="This key is included in the request context when a request is made through a VPC "
                             "endpoint.")
        + entry("aws:VpceOrgID", "vpceorgid", "Use this key to compare the identifier of the organization in AWS "
                "Organizations that owns the VPC endpoint from which the request was made with the identifier that "
                "you specify in the policy.",
                availability="This key is included in the request context when a request is made through a VPC "
                             "endpoint and the VPC endpoint owner account is a member of an AWS organization.")
        + entry("aws:VpceOrgPaths", "vpceorgpaths", "Use this key to compare the AWS Organizations path for the VPC "
                "endpoint from which the request was made with the path that you specify in the policy.",
                availability="This key is included in the request context when a request is made through a VPC "
                             "endpoint and the VPC endpoint owner account is a member of an organization.")
        + entry("aws:VpcSourceIp", "vpcsourceip", "Use this key to compare the IP address from which a request was "
                "made with the IP address that you specify in the policy.",
                availability="This key is included in the request context only if the request is made using a VPC "
                             "endpoint.", data_type="IP address")
        + entry("aws:ViaAWSService", "viaawsservice", "Use this key to check whether an AWS service makes a request.",
                "The request context key returns true when a service uses forward access sessions to make a request "
                "on behalf of the original IAM principal. The request context key also returns false when the "
                "principal makes the call directly.",
                availability="This key is always included in the request context.", data_type="Boolean")
        + '<h2 id="condition-keys-request-properties">Properties of the request</h2>'
        + entry("aws:RequestedRegion", "requestedregion",
                "Use this key to compare the AWS Region that was called in the request with the Region that you "
                "specify in the policy.", availability="This key is always included in the request context.")
        + entry("aws:SecureTransport", "securetransport",
                "Use this key to check whether the request was sent using TLS. The request context returns true or "
                "false.", availability="This key is always included in the request context.", data_type="Boolean")
        + entry("aws:CalledVia", "calledvia", "Use this key to compare the services in the policy with the services "
                "that made requests on behalf of the IAM principal (user or role). When the request is made using "
                "forward access sessions (FAS), this key is set with the value of the service principal. The "
                "aws:CalledVia key contains an ordered list of each service in the chain that made requests on the "
                "principal's behalf.",
                availability="This key is present in the request when a service that supports aws:CalledVia uses the "
                             "credentials of an IAM principal to make a request to another service.",
                data_type="String (list)")
        + entry("aws:CalledViaFirst", "calledviafirst", "Use this key to compare the service in the policy with the "
                "first service that made a request on behalf of the IAM principal (user or role).",
                availability="This key is present in the request when a service uses the credentials of an IAM "
                             "principal to make at least one other request to a different service.")
        + entry("aws:CalledViaLast", "calledvialast", "Use this key to compare the service in the policy with the last "
                "service that made a request on behalf of the IAM principal (user or role).",
                availability="This key is present in the request when a service uses the credentials of an IAM "
                             "principal to make at least one other request to a different service.")
        + entry("aws:referer", "referer", "The aws:referer request context value is provided by the caller in an "
                "HTTP header. The Referer header is included in a web browser request when you select a link.",
                availability="This key is included in the request context only if the request was invoked by "
                             "linking from a web page URL in the browser.")
        + entry("aws:UserAgent", "useragent", "Use this key to compare the requester's client application.",
                availability="This key is always included in the request context.")
        + '<div class="awsdocs-note-text"><p>Since the <code class="code">aws:UserAgent</code> value is provided by '
          'the caller in an HTTP header, unauthorized parties can provide any value.</p></div>'
        + '<h2 id="condition-keys-other">Other cross-service condition keys</h2><p>AWS STS supports more.</p>'
        + "</body></html>")
VARIABLES = ('<html><body><h3 id="principaltable">Principal key values</h3><table>'
             '<tr><th>Principal</th><th>aws:username</th><th>aws:userid</th><th>aws:PrincipalType</th></tr>'
             '<tr><td>IAM user</td><td>IAM-user-name</td><td>unique ID</td><td>User</td></tr>'
             '<tr><td>Anonymous caller (Amazon SQS, Amazon SNS, and Amazon S3 only)</td><td>(not present)</td>'
             '<td>anonymous</td><td>Anonymous</td></tr></table></body></html>')


NOTES = ('<html><body><h3>2.1.0</h3><p>Action required: User-Agent header change</p>'
         '<p>This release changes the driver <code class="code">User-Agent</code> header for Athena, AWS Glue, Amazon '
         'S3, and supported identity provider requests.</p>'
         '<p>If you match the driver\'s <code class="code">User-Agent</code> in IAM\n <code class="code">aws:UserAgent'
         '</code> policy conditions, log filters, or identity provider sign-on rules, update the pattern to <code '
         'class="code">*lib/AmazonAthenaODBC#*</code>. This pattern does not match Windows Integrated Authentication '
         'requests.</p></body></html>')
S3_ENDPOINTS = ('<html><body><h2>Path-style requests</h2><p>For all other Regions, the path-style syntax requires '
                'that you use the Region-specific endpoint when attempting to access a bucket. If you try to access a '
                'bucket with the legacy global endpoint or another endpoint that is different than the one for the '
                'Region where the bucket resides, you receive an HTTP response code 301 Permanent Redirect error and '
                'a message that indicates the correct URI for your resource.</p></body></html>')
S3_PAGE = f.RESOURCE_REGION_PAGES["s3"][0]
S3_GATEWAY = ('<html><body><h2>Considerations</h2><p>A gateway endpoint is available only in the Region where you '
              'created it. Be sure to create your gateway endpoint in the same Region as your S3 buckets.</p>'
              '<p>The source IPv4 or IPv6 addresses from instances in your affected subnets as received by Amazon S3 '
              'change from public addresses to the private addresses in your VPC.</p>'
              '<p>If your Amazon S3 data is stored in general purpose buckets, select com.amazonaws.region.s3.</p>'
              '<p>If your Amazon S3 data is stored in directory buckets, select com.amazonaws.region.s3express.</p>'
              '</body></html>')
DYNAMODB_GATEWAY = ('<html><body><h2>Considerations</h2><p>A gateway endpoint is available only in the Region where '
                    'you created it.</p><p>For Services, add the filter Type = Gateway and select '
                    'com.amazonaws.region.dynamodb.</p></body></html>')
GATEWAY_ROUTING = ('<html><body><p>All instances in the subnets associated with a route table associated with a '
                   'gateway endpoint automatically use the gateway endpoint to access the service.</p></body></html>')
ENDPOINT_ACCESS = ('<html><body><p>An endpoint policy does not override or replace identity-based policies or '
                   'resource-based policies.</p><h2>Default endpoint policy</h2><p>The default endpoint policy grants '
                   'full access to the endpoint.</p><pre class="programlisting"><code class="json">{\n  "Statement": '
                   '[\n    {\n      "Effect": "Allow",\n      "Principal": "*",\n      "Action": "*",\n      '
                   '"Resource": "*"\n    }\n  ]\n}</code></pre></body></html>')


FAS = ('<html><body><p>For example, FAS is used by Amazon S3 to make calls to AWS Key Management Service to decrypt an '
       'object when SSE-KMS was used to encrypt it.</p><h2 id="access_fas_policy_conditions">FAS Requests and IAM '
       'policy conditions</h2><p>When FAS requests are made, <code class="code">aws:CalledVia</code>, <code '
       'class="code">aws:CalledViaFirst</code>, and <code class="code">aws:CalledViaLast</code> condition keys are '
       'populated with the service principal of the service that initiated the FAS call. The <code class="code">'
       'aws:ViaAWSService</code> condition key value is set to <code class="code">true</code> whenever a FAS request '
       'is made.</p><div class="awsdocs-note awsdocs-important"><div class="awsdocs-note-text"><p>When a FAS request '
       'is made after an initial request is made through a VPC endpoint, the condition key values for <code '
       'class="code">aws:SourceVpce</code>, <code class="code">aws:SourceVpc</code>, and <code class="code">'
       'aws:VpcSourceIp</code> from the initial request are not used in FAS requests. When writing policies using '
       '<code class="code">aws:VpcSourceIp</code> to conditionally grant access, you must also use <code '
       'class="code">aws:ViaAWSService</code> to allow FAS requests. A FAS request can occur after\n an initial '
       'request reaches a public AWS service endpoint. In this case, subsequent\n FAS requests use the same <code '
       'class="code">aws:SourceIP</code> condition key value.</p></div></div></body></html>')

CONDITION = ('<html><body><p>Context key names are not case-sensitive. For example, including the <code class="code">'
             'aws:SourceIP</code> context key is equivalent to testing for <code class="code">AWS:SourceIp</code>.'
             '</p></body></html>')


SIMULATOR = ('<html><body><h6>Context that the simulator populates automatically</h6><p>The simulator populates the '
             'following principal and organization context keys for the\n        evaluation:</p><div><ul '
             'class="itemizedlist"><li class="listitem"><p>Principal context: <code class="code">aws:PrincipalAccount'
             '</code>, <code class="code">aws:PrincipalArn</code></p></li><li class="listitem"><p>Organization '
             'context: <code class="code">aws:PrincipalOrgID</code>,\n <code class="code">'
             'aws:PrincipalOrgMasterAccountId</code>, <code class="code">aws:PrincipalOrgPaths</code></p></li></ul>'
             '</div><p>Because these keys are populated for you, SCPs are evaluated correctly.</p></body></html>')


def fetcher(keys: str = KEYS, variables: str = VARIABLES, notes: str = NOTES, s3: str = S3_ENDPOINTS,
            s3_gateway: str = S3_GATEWAY, access: str = ENDPOINT_ACCESS, simulator: str = SIMULATOR, fas: str = FAS,
            condition: str = CONDITION):
    pages = {f.GLOBAL_KEYS_PAGE: keys, f.VARIABLES_PAGE: variables, f.HEADER_KEYS_PAGE: notes, S3_PAGE: s3,
             f.SIMULATOR_PAGE: simulator, f.FAS_PAGE: fas, f.CONDITION_PAGE: condition,
             f.GATEWAY_ENDPOINT_PAGES[0]: s3_gateway, f.GATEWAY_ENDPOINT_PAGES[1]: DYNAMODB_GATEWAY,
             f.GATEWAY_ROUTING_PAGE: GATEWAY_ROUTING, f.ENDPOINT_POLICY_PAGE: access}
    return lambda url: pages[url]


def test_every_context_the_simulator_fills_in_is_copied_with_its_keys():
    context = f.build(fetcher())["simulatorContext"]
    assert context["page"] == f.SIMULATOR_PAGE
    assert context["sentence"] == f.SIMULATOR_POPULATES
    assert context["contexts"] == {"Principal": ["aws:PrincipalAccount", "aws:PrincipalArn"],
                                   "Organization": ["aws:PrincipalOrgID", "aws:PrincipalOrgMasterAccountId",
                                                    "aws:PrincipalOrgPaths"]}


def test_a_reworded_simulator_page_is_refused():
    with pytest.raises(ValueError, match="no longer says 'The simulator populates"):
        f.build(fetcher(simulator=SIMULATOR.replace("populates", "fills in")))
    with pytest.raises(ValueError, match="as no context of keys"):
        f.build(fetcher(simulator=SIMULATOR.replace("Organization context:", "Organization:")))
    # A context listed twice would leave the first list's keys out.
    with pytest.raises(ValueError, match="lists the Organization context twice"):
        f.build(fetcher(simulator=SIMULATOR.replace("Principal context:", "Organization context:")))


def test_every_key_the_forward_access_sessions_page_says_holds_the_calling_service_is_copied():
    built = f.build(fetcher())
    assert built["forwardedCallService"] == {
        "page": f.FAS_PAGE,
        "sentence": "When FAS requests are made, aws:CalledVia, aws:CalledViaFirst, and aws:CalledViaLast condition "
                    "keys are populated with the service principal of the service that initiated the FAS call.",
        "keys": ["aws:CalledVia", "aws:CalledViaFirst", "aws:CalledViaLast"]}
    assert f.FAS_PAGE in built["_source"]["pages"]


def test_a_reworded_forward_access_sessions_page_or_a_key_the_keys_page_lacks_is_refused():
    with pytest.raises(ValueError, match="no longer says which keys a forward access session's call holds"):
        f.build(fetcher(fas=FAS.replace("initiated the FAS call", "made the FAS call")))
    with pytest.raises(ValueError, match="names no key"):
        f.build(fetcher(fas=FAS.replace('<code class="code">aws:CalledVia</code>, <code class="code">'
                                        'aws:CalledViaFirst</code>, and <code class="code">aws:CalledViaLast</code>',
                                        "the CalledVia keys")))
    with pytest.raises(ValueError, match=r"\['aws:CalledViaLast'\], which .* does not describe"):
        f.build(fetcher(keys=KEYS.replace('<h3 id="condition-keys-calledvialast">aws:CalledViaLast</h3>',
                                          '<h3 id="condition-keys-calledvialast">aws:CalledViaFinal</h3>')))


def test_the_keys_of_the_initial_request_a_forward_access_sessions_call_carries_are_copied():
    built = f.build(fetcher())
    assert built["forwardedConnection"] == {
        "page": f.FAS_PAGE,
        "notUsed": {"sentence": "When a FAS request is made after an initial request is made through a VPC endpoint, "
                                "the condition key values for aws:SourceVpce, aws:SourceVpc, and aws:VpcSourceIp from "
                                "the initial request are not used in FAS requests.",
                    "keys": ["aws:SourceVpce", "aws:SourceVpc", "aws:VpcSourceIp"]},
        # aws:SourceIP, as the page spells it, is the keys page's aws:SourceIp: names match whatever their case.
        "same": {"sentence": "A FAS request can occur after an initial request reaches a public AWS service endpoint. "
                             "In this case, subsequent FAS requests use the same aws:SourceIP condition key value.",
                 "keys": ["aws:SourceIp"]}}
    assert built["keyNameCase"] == {"page": f.CONDITION_PAGE, "sentence": "Context key names are not case-sensitive."}
    assert f.CONDITION_PAGE in built["_source"]["pages"]


def test_a_forward_access_sessions_page_no_longer_saying_which_keys_its_call_carries_is_refused():
    with pytest.raises(ValueError, match="no longer says once which keys of the initial request"):
        f.build(fetcher(fas=FAS.replace("are not used in FAS requests", "are dropped")))
    with pytest.raises(ValueError, match="no longer says once which keys of the initial request"):
        f.build(fetcher(fas=FAS.replace("reaches a public AWS service endpoint", "reaches an endpoint")))
    with pytest.raises(ValueError, match=r"does not describe \['aws:SourceIPv6'\]"):
        f.build(fetcher(fas=FAS.replace("aws:SourceIP</code>", "aws:SourceIPv6</code>")))
    with pytest.raises(ValueError, match=r"both uses and does not use \['aws:SourceIp'\]"):
        f.build(fetcher(fas=FAS.replace("aws:SourceVpc</code>, and", "aws:SourceIp</code>, and")))
    with pytest.raises(ValueError, match="no longer says 'Context key names are not case-sensitive.'"):
        f.build(fetcher(condition=CONDITION.replace("are not case-sensitive", "are case-insensitive")))


def test_the_sentence_saying_which_services_of_the_chain_a_key_holds_is_copied():
    keys = f.build(fetcher())["keys"]
    assert keys["aws:CalledVia"]["chainPosition"] == {
        "position": "chain", "sentence": "The aws:CalledVia key contains an ordered list of each service in the chain "
                                         "that made requests on the principal's behalf."}
    assert keys["aws:CalledViaFirst"]["chainPosition"]["position"] == "first"
    assert keys["aws:CalledViaLast"]["chainPosition"]["position"] == "last"
    assert "chainPosition" not in keys["aws:ViaAWSService"]


def test_a_keys_page_no_longer_saying_where_in_the_chain_a_key_holds_its_services_is_refused():
    with pytest.raises(ValueError, match="says of no key .*with the last service"):
        f.build(fetcher(keys=KEYS.replace("with the last service that made", "with the final service that made")))
    with pytest.raises(ValueError, match="holds both the first and the last"):
        f.build(fetcher(keys=KEYS.replace("with the last service that made a request on behalf of the IAM principal",
                                          "with the first service that made a request on behalf of the IAM principal, "
                                          "and with the last service that made a request on behalf of the IAM "
                                          "principal")))


def test_every_entry_is_copied_with_the_sentence_stating_each_fact():
    built = f.build(fetcher())
    keys = built["keys"]
    assert list(keys) == ["aws:PrincipalAccount", "aws:PrincipalArn", *(key for key, _ in OTHER_VALUE_SENTENCES),
                          "aws:SourceIp", "aws:SourceVpc",
                          "aws:SourceVpcArn", "aws:SourceVpce", "aws:VpceAccount", "aws:VpceOrgID",
                          "aws:VpceOrgPaths", "aws:VpcSourceIp", "aws:ViaAWSService", "aws:RequestedRegion",
                          "aws:SecureTransport", "aws:CalledVia", "aws:CalledViaFirst", "aws:CalledViaLast",
                          "aws:referer", "aws:UserAgent"]
    assert keys["aws:PrincipalAccount"]["section"] == "Properties of the principal"
    assert keys["aws:PrincipalAccount"]["anonymous"]["included"] is True
    assert keys["aws:PrincipalAccount"]["anonymousValue"] == {
        "value": "anonymous", "sentence": "For anonymous requests, the request context returns anonymous."}
    assert keys["aws:PrincipalArn"]["anonymous"] == {
        "included": False, "sentence": "Anonymous requests do not include this key."}
    assert keys["aws:PrincipalArn"]["dataType"] == "ARN"
    assert "redactedOnServiceCalls" in keys["aws:SourceIp"]
    assert keys["aws:referer"]["fromHeader"]["header"] == "Referer"
    assert keys["aws:UserAgent"]["always"] == "This key is always included in the request context."
    assert "header" not in keys["aws:UserAgent"]["fromHeader"]


def test_the_sentence_giving_what_a_key_takes_its_value_from_is_copied():
    keys = f.build(fetcher())["keys"]
    assert keys["aws:SourceIp"]["requesterAddress"].startswith("Use this key to compare the requester's IP address")
    assert keys["aws:SecureTransport"]["sentOverTls"] == "Use this key to check whether the request was sent using TLS."
    assert keys["aws:RequestedRegion"]["regionCalled"].startswith("Use this key to compare the AWS Region that was")
    assert keys["aws:ViaAWSService"]["forwardedCallValue"]["value"] == "true"
    assert keys["aws:ViaAWSService"]["directCallValue"] == {
        "value": "false",
        "sentence": "The request context key also returns false when the principal makes the call directly."}
    assert not {"requesterAddress", "sentOverTls", "regionCalled"} & set(keys["aws:ViaAWSService"])


def test_what_each_other_key_takes_its_value_from_is_copied_from_its_own_sentence():
    keys = f.build(fetcher())["keys"]
    sources = {name for _, group in f.VALUE_SOURCE_GROUPS for name, _ in group}
    taken = {key: [name for name in sources if name in keys[key]] for key, _ in OTHER_VALUE_SENTENCES}
    assert all(len(names) == 1 for names in taken.values()), taken
    assert len({names[0] for names in taken.values()}) == len(OTHER_VALUE_SENTENCES)
    assert keys["aws:PrincipalArn"]["principalArn"].startswith("Use this key to compare the Amazon Resource Name (ARN) "
                                                               "of the principal that made the request")
    assert keys["aws:SourceArn"]["sourceArn"].endswith("but only when the request is made by an AWS service principal.")
    assert keys["aws:CurrentTime"]["requestTime"].startswith("Use this key to compare the date and time of the "
                                                             "request with")
    assert "requestTime" not in keys["aws:EpochTime"]


def test_the_value_sources_are_listed_with_the_words_each_is_read_by():
    listed = f.build(fetcher())["valueSources"]
    assert set(listed["request"]) == {"requesterAddress", "sentOverTls", "regionCalled", "requestTime",
                                      "requestEpochTime", "requestTag", "requestTagKeys"}
    assert set(listed) == {"request", "endpoint", "principal", "serviceCall", "session", "resource"}
    assert listed["endpoint"]["endpointId"].startswith("Use this key to compare the VPC endpoint identifier")
    assert not set(listed["request"]) & set(listed["endpoint"])


def test_what_a_key_takes_from_the_vpc_endpoint_a_request_is_made_through_is_copied():
    keys = f.build(fetcher())["keys"]
    assert keys["aws:SourceVpce"]["endpointId"].startswith("Use this key to compare the VPC endpoint identifier")
    assert keys["aws:SourceVpc"]["endpointVpc"].endswith("the VPC that the VPC endpoint is attached to.")
    assert keys["aws:SourceVpcArn"]["endpointVpcArn"] == ("This key returns the ARN of the VPC to which the VPC "
                                                          "endpoint is attached.")
    assert keys["aws:SourceVpcArn"]["example"] == "arn:aws:ec2:us-east-1:123456789012:vpc/vpc-0e9801d129EXAMPLE"
    assert "example" not in keys["aws:SourceVpce"]
    assert keys["aws:VpcSourceIp"]["endpointRequesterAddress"].startswith("Use this key to compare the IP address "
                                                                          "from which a request was made")
    assert "endpointOwner" in keys["aws:VpceAccount"]
    assert "endpointOwnerOrganization" in keys["aws:VpceOrgID"]
    assert "endpointOwnerOrganizationPath" in keys["aws:VpceOrgPaths"]
    for key in ("aws:SourceVpc", "aws:SourceVpcArn", "aws:SourceVpce", "aws:VpceAccount", "aws:VpceOrgID",
                "aws:VpceOrgPaths", "aws:VpcSourceIp"):
        assert keys[key]["throughEndpoint"]["included"] is True, key
    assert keys["aws:SourceIp"]["throughEndpoint"] == {
        "included": False, "sentence": "This key is included in the request context, except when the requester uses "
                                       "a VPC endpoint to make the request."}
    assert "throughEndpoint" not in keys["aws:SecureTransport"]


def test_the_services_an_entry_lists_as_supporting_its_key_are_copied_with_the_actions_they_except():
    listed = f.build(fetcher())["keys"]["aws:SourceVpcArn"]["supportedServices"]
    assert listed["sentence"] == "The following services support this key:"
    assert listed["services"] == [
        {"item": "Amazon Simple Storage Service (prefix: s3)", "prefix": "s3", "exceptActions": []},
        {"item": "AWS Identity and Access Management (except for the iam:PassRole action) (prefix: iam)",
         "prefix": "iam", "exceptActions": ["iam:PassRole"]}]


def test_the_gateway_endpoint_pages_and_the_default_endpoint_policy_are_copied():
    built = f.build(fetcher())
    gateways = built["gatewayEndpoints"]
    assert [service["serviceName"] for service in gateways["services"]] == [
        "com.amazonaws.region.s3", "com.amazonaws.region.s3express", "com.amazonaws.region.dynamodb"]
    assert [said["page"] for said in gateways["region"]] == list(f.GATEWAY_ENDPOINT_PAGES)
    assert gateways["routeTables"]["sentence"] == f.GATEWAY_ROUTE_TABLES
    assert "private addresses in your VPC" in gateways["addressesInVpc"]["sentence"]
    assert built["endpointPolicy"]["beside"] == f.ENDPOINT_POLICY_BESIDE
    assert built["endpointPolicy"]["defaultPolicy"] == {
        "Statement": [{"Effect": "Allow", "Principal": "*", "Action": "*", "Resource": "*"}]}
    assert f.ENDPOINT_POLICY_PAGE in built["_source"]["pages"]


@pytest.mark.parametrize("s3_gateway, access, message", [
    (S3_GATEWAY.replace("select com.amazonaws", "pick com.amazonaws"), ENDPOINT_ACCESS, "names no endpoint service"),
    (S3_GATEWAY.replace("only in the Region", "in the Region"), ENDPOINT_ACCESS, "no longer says"),
    (S3_GATEWAY.replace("private addresses", "internal addresses"), ENDPOINT_ACCESS, "no longer says"),
    (S3_GATEWAY, ENDPOINT_ACCESS.replace("does not override", "does not replace"), "no longer says"),
    (S3_GATEWAY, ENDPOINT_ACCESS.replace("<pre", "<div").replace("</pre>", "</div>"), "no longer gives a policy"),
    (S3_GATEWAY, ENDPOINT_ACCESS.replace('"Effect"', "Effect"), "is no JSON"),
])
def test_a_changed_privatelink_page_is_refused(s3_gateway, access, message):
    with pytest.raises(ValueError, match=message):
        f.build(fetcher(s3_gateway=s3_gateway, access=access))


def test_the_release_notes_header_and_the_s3_region_sentence_are_copied():
    built = f.build(fetcher())
    assert built["headerKeys"] == [{
        "key": "aws:UserAgent", "header": "User-Agent",
        "sentence": "If you match the driver's User-Agent in IAM aws:UserAgent policy conditions, log filters, or "
                    "identity provider sign-on rules, update the pattern to *lib/AmazonAthenaODBC#*.",
        "headerSentence": "This release changes the driver User-Agent header for Athena, AWS Glue, Amazon S3, and "
                          "supported identity provider requests."}]
    assert built["calledInResourceRegion"]["s3"]["page"] == S3_PAGE
    assert "different than the one for the Region where the bucket resides" in (
        built["calledInResourceRegion"]["s3"]["sentence"])
    assert S3_PAGE in built["_source"]["pages"] and f.HEADER_KEYS_PAGE in built["_source"]["pages"]


def test_the_principal_key_values_table_is_copied_with_the_anonymous_callers_row():
    values = f.build(fetcher())["principalValues"]
    assert values["rows"][0] == {"principal": "IAM user", "values": {
        "aws:username": "IAM-user-name", "aws:userid": "unique ID", "aws:PrincipalType": "User"}}
    assert values["anonymousCaller"]["values"] == {
        "aws:username": "(not present)", "aws:userid": "anonymous", "aws:PrincipalType": "Anonymous"}


@pytest.mark.parametrize("keys, variables, message", [
    ("<html><body><p>No keys.</p></body></html>", VARIABLES, "gives no key entry"),
    (KEYS.replace("always included", "usually included"), VARIABLES, "was reworded"),
    (KEYS, VARIABLES.replace('id="principaltable"', 'id="other"'), "no principal key values table"),
    (KEYS, VARIABLES.replace("Anonymous caller", "Unsigned caller"), "no one row"),
    (KEYS.replace("requester's IP address", "caller's address"), VARIABLES, "requester's IP address"),
    (KEYS.replace("sent using TLS", "sent over TLS"), VARIABLES, "sent using TLS"),
    (KEYS.replace("Region that was called", "Region called"), VARIABLES, "Region that was called"),
    (KEYS.replace("when the principal makes the call directly", "otherwise"), VARIABLES, "makes the call"),
    (KEYS.replace("uses forward access sessions", "forwards"), VARIABLES, "forward access"),
    (KEYS.replace("VPC endpoint identifier", "endpoint identifier"), VARIABLES, "VPC endpoint identifier"),
    (KEYS.replace("of the principal that made the request", "of the caller"), VARIABLES,
     "of the principal that made the request"),
    (KEYS.replace("tag keys in a request", "keys of the tags in a request"), VARIABLES, "tag keys in a request"),
    (KEYS.replace("only if the request is made using", "if the request is made using").replace(
        "only if the requester uses", "if the requester uses").replace("when a request is made through", "when made"),
     VARIABLES, "only if the requester"),
    (KEYS.replace("except when the requester", "unless the requester"), VARIABLES, "except when the requester"),
    (KEYS.replace("The following services support this key:", "These services support it:"), VARIABLES,
     "The following services support this key"),
    (KEYS.replace("(prefix: ", "(namespace: "), VARIABLES, "without its prefix"),
])
def test_a_changed_page_is_refused(keys, variables, message):
    with pytest.raises(ValueError, match=message):
        f.build(fetcher(keys, variables))


@pytest.mark.parametrize("notes, s3, message", [
    (NOTES.replace("policy conditions", "conditions"), S3_ENDPOINTS, "no longer names the header"),
    (NOTES.replace("User-Agent</code> header", "User-Agent</code> string"), S3_ENDPOINTS,
     "no longer calls that a header"),
    (NOTES, S3_ENDPOINTS.replace("301 Permanent Redirect", "307 Temporary Redirect"), "no longer says"),
])
def test_a_changed_release_note_or_service_page_is_refused(notes, s3, message):
    with pytest.raises(ValueError, match=message):
        f.build(fetcher(notes=notes, s3=s3))


def test_verify_finds_a_page_that_changed_but_not_a_new_date():
    vendored = f.build(fetcher())
    rebuilt = f.build(fetcher())
    rebuilt["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(vendored, rebuilt)
    changed = f.build(fetcher(KEYS.replace("including anonymous requests", "except anonymous requests")))
    assert f.stale(vendored, changed)

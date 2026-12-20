#!/usr/bin/env python3
"""Tests for fetch_eic_tunnel_parameters.py, on a file in the AWS CLI's EC2 Instance Connect signer's layout and a page
in the EC2 user guide's markup."""
from __future__ import annotations

import pytest

import fetch_eic_tunnel_parameters as f

SIGNER = '''
    def get_presigned_url(self):
        qs_components = {
            "instanceConnectEndpointId": self.instance_connect_endpoint_id,
            "remotePort": self.remote_port,
            "privateIpAddress": self.instance_private_ip,
        }
        if self.max_tunnel_duration:
            qs_components["maxTunnelDuration"] = self.max_tunnel_duration
        query_string = urlencode(qs_components)
        presigned_url = self._request_signer.generate_presigned_url(
            request_dict=request_dict,
            operation_name="openTunnel",
            expires_in=60,
        )
'''


GUIDE = """
<h2 id="iam-create">Permissions to create endpoints</h2>
<p>The <code>ec2:CreateInstanceConnectEndpoint</code> action grants permission to create an endpoint.</p>
<h2 id="iam-OpenTunnel">Permissions to use EC2 Instance Connect Endpoint to connect to instances</h2>
<p>The <code class="code">ec2-instance-connect:OpenTunnel</code> action grants permission to
    establish a TCP connection to an instance to connect over the EC2 Instance Connect Endpoint.</p>
<div class="itemizedlist"><h6 class="awsdocs-block-title">Conditions</h6><ul class="itemizedlist">
<li class="listitem"><p><code class="code">ec2-instance-connect:remotePort</code> &#8211; The port on the
    instance that can be used to establish a TCP connection.</p></li>
<li class="listitem"><p><code class="code">ec2-instance-connect:maxTunnelDuration</code> &#8211; The maximum
    duration for an established TCP connection.</p></li>
<li class="listitem"><p><code class="code">ec2-instance-connect:other</code> &#8211; Something else.</p></li>
</ul></div>
<h2 id="iam-next">Permissions to connect only from a specific IP address range</h2>
<p><code class="code">aws:SourceIp</code> &#8211; The TCP connection's source.</p>
"""


def pages(signer: str = SIGNER, guide: str = GUIDE):
    return {f.PAGE: signer, f.GUIDE: guide}.__getitem__


def test_the_operation_and_each_query_parameter_are_read_in_order():
    built = f.build(pages())
    assert built["operation"] == "openTunnel"
    assert built["parameters"] == ["instanceConnectEndpointId", "remotePort", "privateIpAddress",
                                   "maxTunnelDuration"]


def test_each_condition_of_the_tcp_connection_the_action_establishes_is_read():
    keys = {entry["key"]: entry["row"] for entry in f.build(pages())["keys"]}
    assert keys == {
        "ec2-instance-connect:remotePort": "The port on the instance that can be used to establish a TCP connection.",
        "ec2-instance-connect:maxTunnelDuration": "The maximum duration for an established TCP connection."}


@pytest.mark.parametrize("signer, guide", [
    (SIGNER.replace("qs_components = {", "components = {"), GUIDE),
    (SIGNER.replace('operation_name="openTunnel"', "operation_name=name"), GUIDE),
    (SIGNER.replace('qs_components["maxTunnelDuration"]', 'qs_components["remotePort"]'), GUIDE),
    (SIGNER, GUIDE.replace('id="iam-OpenTunnel"', 'id="iam-tunnel"')),
    (SIGNER, GUIDE.replace("TCP connection.</p></li>", "connection.</p></li>")),
])
def test_a_source_whose_layout_changed_is_refused(signer, guide):
    with pytest.raises(ValueError, match="its layout changed"):
        f.build(pages(signer, guide))


def test_a_guide_on_another_action_than_the_one_signed_is_refused():
    with pytest.raises(ValueError, match="gives the conditions of CloseTunnel"):
        f.build(pages(guide=GUIDE.replace("ec2-instance-connect:OpenTunnel</code>",
                                          "ec2-instance-connect:CloseTunnel</code>")))


def test_the_file_is_stale_when_the_source_or_the_guide_says_something_else():
    vendored = f.build(pages())
    assert not f.stale(vendored, SIGNER, GUIDE)
    assert f.stale(vendored, SIGNER.replace('"remotePort"', '"port"'), GUIDE)
    assert f.stale(vendored, SIGNER, GUIDE.replace("The maximum", "The longest"))

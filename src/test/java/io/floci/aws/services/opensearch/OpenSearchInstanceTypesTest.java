package io.floci.aws.services.opensearch;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;

class OpenSearchInstanceTypesTest {

    @Test
    void listForIncludesEbsAndOr1FamiliesFromOpenSearch211() {
        assertThat(OpenSearchInstanceTypes.listFor("OpenSearch_2.11"),
                hasItems("m5.large.search", "m6g.large.search", "m7g.large.search",
                        "or1.medium.search", "or1.2xlarge.search",
                        "i3.large.search"));
        assertThat(OpenSearchInstanceTypes.listFor("OpenSearch_3.0"), hasItem("or1.medium.search"));
        for (String older : List.of("OpenSearch_2.9", "OpenSearch_1.3", "Elasticsearch_7.10")) {
            assertThat(OpenSearchInstanceTypes.listFor(older), hasItem("m5.large.search"));
            assertThat(OpenSearchInstanceTypes.listFor(older), not(hasItem("or1.medium.search")));
        }
    }

    @Test
    void or1FamilyIsS3BackedAndNotEbsAttachable() {
        OpenSearchInstanceTypes.InstanceTypeSpec spec = OpenSearchInstanceTypes.specOf("or1.2xlarge.search");
        assertThat(spec, notNullValue());
        // or1 backs storage by S3 — not EBS. Real fidelity here matters for
        // SDK clients (Terraform, CDK) that reject EBS config on or1.
        assertThat(spec.storageType(), equalTo("s3-backed"));
        assertThat(spec.ebsAttachable(), is(false));
        assertThat(spec.maxVolumeSizeGib(), greaterThan(8000));
    }

    @Test
    void ebsFamilyHas3584GibCeiling() {
        // 3584 GiB ceiling matches AWS's published gp2/gp3 limit; regression
        // here would mislead cost calculators into allowing impossible volume
        // sizes.
        OpenSearchInstanceTypes.InstanceTypeSpec spec = OpenSearchInstanceTypes.specOf("m6g.2xlarge.search");
        assertThat(spec.storageType(), equalTo("ebs"));
        assertThat(spec.ebsAttachable(), is(true));
        assertThat(spec.maxVolumeSizeGib(), equalTo(3584));
    }

    @Test
    void i3FamilyHasInstanceStoreNotEbs() {
        OpenSearchInstanceTypes.InstanceTypeSpec spec = OpenSearchInstanceTypes.specOf("i3.4xlarge.search");
        assertThat(spec.storageType(), equalTo("instance-store"));
    }

    @Test
    void specOfReturnsNullForUnknownType() {
        assertThat(OpenSearchInstanceTypes.specOf("imaginary.10xlarge.search"), nullValue());
    }

    @Test
    void genericFallbackIsEbsWithStandardLimits() {
        OpenSearchInstanceTypes.InstanceTypeSpec spec = OpenSearchInstanceTypes.genericFallback("future.99xlarge.search");
        assertThat(spec.storageType(), equalTo("ebs"));
        assertThat(spec.maxVolumeSizeGib(), equalTo(3584));
        assertThat(spec.ebsAttachable(), is(true));
    }
}

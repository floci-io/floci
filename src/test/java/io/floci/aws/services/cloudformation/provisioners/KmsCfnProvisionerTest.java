package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.CfnHandlerPermissions;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class KmsCfnProvisionerTest {

    private static final String ALIAS = "AWS::KMS::Alias";

    @Test
    void eachAliasHandlerNamesTheOneCallTheSchemaOfItsTypeLists() {
        assertEquals("kms:CreateAlias", CfnHandlerPermissions.call(ALIAS, CfnHandlerPermissions.Handler.CREATE));
        assertEquals("kms:UpdateAlias", CfnHandlerPermissions.call(ALIAS, CfnHandlerPermissions.Handler.UPDATE));
        assertEquals("kms:DeleteAlias", CfnHandlerPermissions.call(ALIAS, CfnHandlerPermissions.Handler.DELETE));
    }

    @Test
    void aBucketPolicysCreateHandlerCallsWhatItListsBesideItsRead() {
        assertEquals("s3:PutBucketPolicy",
                CfnHandlerPermissions.call("AWS::S3::BucketPolicy", CfnHandlerPermissions.Handler.CREATE));
    }
}

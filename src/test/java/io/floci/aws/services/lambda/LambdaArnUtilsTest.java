package io.floci.aws.services.lambda;

import io.floci.aws.core.common.AwsException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

class LambdaArnUtilsTest {

    @ParameterizedTest
    @ValueSource(strings = {"my-fn", "111111111111:function:my-fn",
            "arn:aws:lambda:us-east-1:111111111111:function:my-fn"})
    void resolveWithRegionKeepsAccountAndQualifier(String input) {
        LambdaArnUtils.ResolvedFunctionRef original = LambdaArnUtils.resolveWithQualifier(input, "live");
        assertEquals(original, LambdaArnUtils.resolveWithRegion("us-east-1", input, "live"));
    }

    @Test
    void resolveWithRegionRejectsMismatchAfterQualifierValidation() {
        String arn = "arn:aws-cn:lambda:cn-north-1:111111111111:function:my-fn:live";
        AwsException mismatch = assertThrows(AwsException.class,
                () -> LambdaArnUtils.resolveWithRegion("cn-northwest-1", arn, "live"));
        assertEquals("InvalidParameterValueException", mismatch.getErrorCode());
        assertEquals(400, mismatch.getHttpStatus());
        assertEquals("Region 'cn-north-1' in ARN does not match request region 'cn-northwest-1'",
                mismatch.getMessage());
        AwsException qualifier = assertThrows(AwsException.class,
                () -> LambdaArnUtils.resolveWithRegion("cn-northwest-1", arn, "other"));
        assertEquals("The derived qualifier from the function name does not match the specified qualifier.",
                qualifier.getMessage());
    }

    @ParameterizedTest
    @CsvSource({
            // input, expectedName, expectedQualifier, expectedRegion, expectedAccount
            "my-fn, my-fn, , , ",
            "my-fn:prod, my-fn, prod, , ",
            "my-fn:$LATEST, my-fn, $LATEST, , ",
            "my-fn:42, my-fn, 42, , ",
            "function, function, , , ",
            "function:$LATEST, function, $LATEST, , ",
            "function:my-fn, my-fn, , , ",
            "function:my-fn:42, my-fn, 42, , ",
            "function:function:prod, function, prod, , ",
            "000000000000:function:my-fn, my-fn, , , 000000000000",
            "111122223333:function:my-fn:prod, my-fn, prod, , 111122223333",
            "arn:aws:lambda:us-east-1:000000000000:function:my-fn, my-fn, , us-east-1, 000000000000",
            "arn:aws:lambda:eu-west-1:123456789012:function:my-fn, my-fn, , eu-west-1, 123456789012",
            "arn:aws:lambda:us-east-1:000000000000:function:my-fn:prod, my-fn, prod, us-east-1, 000000000000",
            "arn:aws:lambda:us-east-1:000000000000:function:my-fn:$LATEST, my-fn, $LATEST, us-east-1, 000000000000",
            "arn:aws:lambda:us-east-1:000000000000:function:my_fn-1, my_fn-1, , us-east-1, 000000000000",
    })
    void resolveAcceptsValidForms(String input, String expectedName, String expectedQualifier, String expectedRegion,
                                  String expectedAccount) {
        LambdaArnUtils.ResolvedFunctionRef ref = LambdaArnUtils.resolve(input);
        assertEquals(expectedName, ref.name());
        assertEquals(emptyToNull(expectedQualifier), ref.qualifier());
        assertEquals(emptyToNull(expectedRegion), ref.region());
        assertEquals(emptyToNull(expectedAccount), ref.account());
    }

    @Test
    void resolveNamespacedFunctionNameUsesTheAttachmentTargetAcrossPrefixes() {
        LambdaArnUtils.ResolvedFunctionRef namespaced =
                LambdaArnUtils.resolveNamespacedFunctionName("function:protected:$LATEST");
        assertEquals("protected", namespaced.name());
        assertEquals("$LATEST", namespaced.qualifier());

        LambdaArnUtils.ResolvedFunctionRef partial =
                LambdaArnUtils.resolveNamespacedFunctionName("us-east-1:111111111111:protected");
        assertEquals("protected", partial.name());
        assertEquals("us-east-1", partial.region());
        assertEquals("111111111111", partial.account());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            " ",
            "foo:function:",
            ":function:foo",
            "foo:function:name:q1:q2",
            "arn:aws:lambda:us-east-1:000000000000:function:",
            "arn:aws:lambda::000000000000:function:my-fn",
            "arn:aws:lambda:us-east-1:abc:function:my-fn",
            "arn:aws:lambda:us-east-1:000000000000:layer:my-layer",
            "arn:aws:s3:us-east-1:000000000000:function:my-fn",
            "arn:aws:lambda:us-east-1:000000000000:function:my-fn:q1:q2",
            "my-fn:bad/qualifier",
            "my:fn:extra:segments",
    })
    void resolveRejectsMalformedInputs(String input) {
        AwsException ex = assertThrows(AwsException.class, () -> LambdaArnUtils.resolve(input));
        assertEquals("InvalidParameterValueException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "name with spaces",
            "name!bang",
            "foo.v1",
            "..",
    })
    void resolveRejectsNamesFailingTheFunctionNamePattern(String input) {
        AwsException ex = assertThrows(AwsException.class, () -> LambdaArnUtils.resolve(input));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        assertTrue(ex.getMessage().contains("failed to satisfy constraint"));
    }

    @Test
    void resolveRejectsNameLongerThan64Chars() {
        String tooLong = "a".repeat(65);
        AwsException ex = assertThrows(AwsException.class, () -> LambdaArnUtils.resolve(tooLong));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void resolveAccepts64CharName() {
        String maxLen = "a".repeat(64);
        LambdaArnUtils.ResolvedFunctionRef ref = LambdaArnUtils.resolve(maxLen);
        assertEquals(maxLen, ref.name());
    }

    @Test
    void aBadNameQuotesTheModelsFunctionNamePattern() {
        AwsException ex = assertThrows(AwsException.class, () -> LambdaArnUtils.resolve("bad.name"));

        assertEquals("ValidationException", ex.getErrorCode());
        assertTrue(ex.getMessage().contains("((eusc-)?[a-z]{2}((-gov)|(-iso([a-z]?)))?-[a-z]+-\\d{1}:)?"),
                ex.getMessage());
    }

    @Test
    void resolveAccepts140CharPartialArn() {
        String name = "a".repeat(118);
        String partialArn = "000000000000:function:" + name;
        assertEquals(140, partialArn.length());

        LambdaArnUtils.ResolvedFunctionRef ref = LambdaArnUtils.resolve(partialArn);
        assertEquals(name, ref.name());
    }

    @Test
    void resolveAccepts140CharFullArn() {
        String name = "a".repeat(93);
        String fullArn = "arn:aws:lambda:us-east-1:000000000000:function:" + name;
        assertEquals(140, fullArn.length());

        LambdaArnUtils.ResolvedFunctionRef ref = LambdaArnUtils.resolve(fullArn);
        assertEquals(name, ref.name());
    }

    @Test
    void resolveRejectsFullArnLongerThan140Chars() {
        String name = "a".repeat(94);
        String fullArn = "arn:aws:lambda:us-east-1:000000000000:function:" + name;
        assertEquals(141, fullArn.length());

        AwsException ex = assertThrows(AwsException.class, () -> LambdaArnUtils.resolve(fullArn));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void resolveRejectsPartialArnLongerThan140Chars() {
        String name = "a".repeat(119);
        String partialArn = "000000000000:function:" + name;
        assertEquals(141, partialArn.length());

        AwsException ex = assertThrows(AwsException.class, () -> LambdaArnUtils.resolve(partialArn));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void resolveRejectsNull() {
        assertThrows(AwsException.class, () -> LambdaArnUtils.resolve(null));
    }

    @Test
    void resolveWithQualifierTakesEmbeddedWhenOnlyEmbedded() {
        LambdaArnUtils.ResolvedFunctionRef ref = LambdaArnUtils.resolveWithQualifier("my-fn:prod", null);
        assertEquals("prod", ref.qualifier());
    }

    @Test
    void resolveWithQualifierTakesQueryWhenOnlyQuery() {
        LambdaArnUtils.ResolvedFunctionRef ref = LambdaArnUtils.resolveWithQualifier("my-fn", "prod");
        assertEquals("prod", ref.qualifier());
    }

    @Test
    void resolveWithQualifierAcceptsMatching() {
        LambdaArnUtils.ResolvedFunctionRef ref = LambdaArnUtils.resolveWithQualifier("my-fn:prod", "prod");
        assertEquals("prod", ref.qualifier());
    }

    @Test
    void resolveWithQualifierRejectsConflict() {
        AwsException ex = assertThrows(AwsException.class,
                () -> LambdaArnUtils.resolveWithQualifier("my-fn:prod", "dev"));
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void resolveWithQualifierTreatsBlankQueryAsAbsent() {
        LambdaArnUtils.ResolvedFunctionRef ref = LambdaArnUtils.resolveWithQualifier("my-fn:prod", "");
        assertEquals("prod", ref.qualifier());
    }

    private static String emptyToNull(String s) {
        return (s == null || s.isEmpty()) ? null : s;
    }

    // ──────────────────────────── extractFunctionReferenceFromUri tests ────────────────────────────

    @ParameterizedTest
    @CsvSource({
            // input URI, expected function name
            "arn:aws:lambda:us-east-1:000000000000:function:myFn/invocations, arn:aws:lambda:us-east-1:000000000000:function:myFn",
            "arn:aws:lambda:us-east-1:000000000000:function:myFn, arn:aws:lambda:us-east-1:000000000000:function:myFn",
            "arn:aws:lambda:eu-west-1:123456789012:function:my-handler/invocations, arn:aws:lambda:eu-west-1:123456789012:function:my-handler",
            "arn:aws:lambda:us-east-1:000000000000:function:my_fn-2/invocations, arn:aws:lambda:us-east-1:000000000000:function:my_fn-2",
            "myFn, myFn",
            "my-handler, my-handler",
    })
    void extractFunctionReferenceFromUri_validInputs(String uri, String expectedName) {
        assertEquals(expectedName, LambdaArnUtils.extractFunctionReferenceFromUri(uri));
    }

    @Test
    void extractFunctionReferenceFromUri_nullReturnsNull() {
        assertNull(LambdaArnUtils.extractFunctionReferenceFromUri(null));
    }

    @Test
    void extractFunctionReferenceFromUri_noFunctionPrefixReturnsFull() {
        // When no "function:" prefix, the entire URI is treated as the function name
        assertEquals("just-a-name", LambdaArnUtils.extractFunctionReferenceFromUri("just-a-name"));
    }

    @Test
    void extractFunctionReferenceFromUri_stripsInvocationsSuffix() {
        String uri = "arn:aws:lambda:us-east-1:000000000000:function:handler/invocations";
        assertEquals("arn:aws:lambda:us-east-1:000000000000:function:handler",
                LambdaArnUtils.extractFunctionReferenceFromUri(uri));
    }

    @Test
    void extractFunctionReferenceFromUri_handlesStageVariableSubstitutedUri() {
        // After stage variable substitution, the URI looks like a normal ARN
        String uri = "arn:aws:lambda:us-east-1:000000000000:function:ws-stage-var-fn/invocations";
        assertEquals("arn:aws:lambda:us-east-1:000000000000:function:ws-stage-var-fn",
                LambdaArnUtils.extractFunctionReferenceFromUri(uri));
    }

    @Test
    void extractFunctionReferenceFromUri_handlesApiGatewayStyleUri() {
        // API Gateway v1 uses a longer URI format
        String uri = "arn:aws:apigateway:us-east-1:lambda:path/2015-03-31/functions/arn:aws:lambda:us-east-1:000000000000:function:myFn/invocations";
        assertEquals("arn:aws:lambda:us-east-1:000000000000:function:myFn",
                LambdaArnUtils.extractFunctionReferenceFromUri(uri));
    }

    @ParameterizedTest
    @CsvSource({
            // Qualified targets (alias / numbered version) must preserve the :qualifier
            // so downstream invoke resolves the configured target instead of $LATEST.
            "arn:aws:lambda:us-east-1:000000000000:function:myFn:PROD/invocations, arn:aws:lambda:us-east-1:000000000000:function:myFn:PROD",
            "arn:aws:lambda:us-east-1:000000000000:function:myFn:PROD, arn:aws:lambda:us-east-1:000000000000:function:myFn:PROD",
            "arn:aws:lambda:us-east-1:000000000000:function:myFn:1/invocations, arn:aws:lambda:us-east-1:000000000000:function:myFn:1",
            "arn:aws:apigateway:us-east-1:lambda:path/2015-03-31/functions/arn:aws:lambda:us-east-1:000000000000:function:myFn:PROD/invocations, arn:aws:lambda:us-east-1:000000000000:function:myFn:PROD",
            "arn:aws:apigateway:us-east-1:lambda:path/2015-03-31/functions/arn:aws:lambda:us-east-1:000000000000:function:myFn:42/invocations, arn:aws:lambda:us-east-1:000000000000:function:myFn:42",
    })
    void extractFunctionReferenceFromUri_preservesQualifier(String uri, String expected) {
        assertEquals(expected, LambdaArnUtils.extractFunctionReferenceFromUri(uri));
    }

    @Test
    void extractFunctionReferenceFromUri_qualifiedRef_resolvesToNameAndQualifier() {
        // The complete target identity survives extraction and Lambda validation.
        String extracted = LambdaArnUtils.extractFunctionReferenceFromUri(
                "arn:aws:lambda:us-east-1:000000000000:function:myFn:PROD/invocations");
        LambdaArnUtils.ResolvedFunctionRef ref = LambdaArnUtils.resolve(extracted);
        assertEquals("myFn", ref.name());
        assertEquals("PROD", ref.qualifier());
        assertEquals("000000000000", ref.account());
        assertEquals("us-east-1", ref.region());
    }

    @ParameterizedTest
    @CsvSource({
            // reference, expected full ARN (partition aws, region us-east-1, default account 000000000000)
            "rotator, arn:aws:lambda:us-east-1:000000000000:function:rotator",
            "rotator:live, arn:aws:lambda:us-east-1:000000000000:function:rotator:live",
            "111122223333:function:rotator, arn:aws:lambda:us-east-1:111122223333:function:rotator",
            "111122223333:function:rotator:7, arn:aws:lambda:us-east-1:111122223333:function:rotator:7",
            "arn:aws:lambda:eu-west-1:111122223333:function:rotator, arn:aws:lambda:eu-west-1:111122223333:function:rotator",
    })
    void functionArnCompletesAReferenceTheWayLambdaReadsIt(String reference, String expected) {
        assertEquals(expected, LambdaArnUtils.functionArn(reference, "aws", "us-east-1", "000000000000"));
    }

    @Test
    void functionArnUsesThePartitionItIsGiven() {
        assertEquals("arn:aws-cn:lambda:cn-north-1:000000000000:function:rotator",
                LambdaArnUtils.functionArn("rotator", "aws-cn", "cn-north-1", "000000000000"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "us-east-1:111122223333:function:rotator",
            "arn:aws:lambda:us-east-1:abc:function:rotator",
    })
    void functionArnRefusesAReferenceLambdaCannotRead(String reference) {
        AwsException ex = assertThrows(AwsException.class,
                () -> LambdaArnUtils.functionArn(reference, "aws", "us-east-1", "000000000000"));
        assertEquals("InvalidParameterValueException", ex.getErrorCode());
    }

    @Test
    void invokeReferenceKeepsTheQualifierOfAnArnAndLeavesANameAsItIs() {
        assertEquals("fn", LambdaArnUtils.invokeReference("arn:aws:lambda:us-east-1:000000000000:function:fn"));
        assertEquals("fn:prod",
                LambdaArnUtils.invokeReference("arn:aws-cn:lambda:cn-north-1:000000000000:function:fn:prod"));
        assertEquals("fn", LambdaArnUtils.invokeReference("000000000000:function:fn"));
        assertEquals("fn:7", LambdaArnUtils.invokeReference("fn:7"));
        assertNull(LambdaArnUtils.invokeReference(null));
    }

    @Test
    void unqualifiedArnDropsAVersionOrAliasAndNothingElse() {
        assertEquals("arn:aws:lambda:us-east-1:000000000000:function:fn",
                LambdaArnUtils.unqualifiedArn("arn:aws:lambda:us-east-1:000000000000:function:fn:7"));
        assertEquals("arn:aws-cn:lambda:cn-north-1:000000000000:function:fn",
                LambdaArnUtils.unqualifiedArn("arn:aws-cn:lambda:cn-north-1:000000000000:function:fn"));
    }
}

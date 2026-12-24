package io.floci.aws.services.s3;

import org.junit.jupiter.api.Test;

import static io.floci.aws.testing.S3PublicAccessBlocks.configuration;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class S3BlockPublicAccessSettingsTest {

    @Test
    void parsesAllFourFlags() {
        S3BlockPublicAccessSettings settings = S3BlockPublicAccessSettings.parse(configuration(
                true, true, true, true));

        assertTrue(settings.blockPublicAcls());
        assertTrue(settings.ignorePublicAcls());
        assertTrue(settings.blockPublicPolicy());
        assertTrue(settings.restrictPublicBuckets());
    }

    @Test
    void parsesFlagsIndependently() {
        S3BlockPublicAccessSettings settings = S3BlockPublicAccessSettings.parse(configuration(
                false, true, false, true));

        assertFalse(settings.blockPublicAcls());
        assertTrue(settings.ignorePublicAcls());
        assertFalse(settings.blockPublicPolicy());
        assertTrue(settings.restrictPublicBuckets());
    }

    @Test
    void anOmittedFlagIsOff() {
        S3BlockPublicAccessSettings settings = S3BlockPublicAccessSettings.parse("""
                <PublicAccessBlockConfiguration>
                  <BlockPublicPolicy>true</BlockPublicPolicy>
                </PublicAccessBlockConfiguration>
                """);

        assertTrue(settings.blockPublicPolicy());
        assertFalse(settings.blockPublicAcls());
        assertFalse(settings.ignorePublicAcls());
        assertFalse(settings.restrictPublicBuckets());
    }

    @Test
    void anAbsentConfigurationBlocksNothing() {
        assertEquals(S3BlockPublicAccessSettings.NONE, S3BlockPublicAccessSettings.parse(null));
        assertEquals(S3BlockPublicAccessSettings.NONE, S3BlockPublicAccessSettings.parse(""));
    }

    @Test
    void malformedXmlBlocksNothing() {
        assertEquals(S3BlockPublicAccessSettings.NONE,
                S3BlockPublicAccessSettings.parse("<PublicAccessBlockConfiguration"));
    }

    @Test
    void mostRestrictiveCombinesFlagsFromBothLevels() {
        S3BlockPublicAccessSettings bucket = S3BlockPublicAccessSettings.parse(configuration(
                true, false, false, false));
        S3BlockPublicAccessSettings account = S3BlockPublicAccessSettings.parse(configuration(
                false, false, true, false));

        S3BlockPublicAccessSettings effective = bucket.mostRestrictive(account);

        assertTrue(effective.blockPublicAcls());
        assertTrue(effective.blockPublicPolicy());
        assertFalse(effective.ignorePublicAcls());
        assertFalse(effective.restrictPublicBuckets());
    }

    @Test
    void mostRestrictiveNeverRelaxesAFlag() {
        S3BlockPublicAccessSettings all = S3BlockPublicAccessSettings.parse(configuration(
                true, true, true, true));

        assertEquals(all, all.mostRestrictive(S3BlockPublicAccessSettings.NONE));
        assertEquals(all, S3BlockPublicAccessSettings.NONE.mostRestrictive(all));
    }

    @Test
    void mostRestrictiveTreatsAMissingConfigurationAsNoFlags() {
        S3BlockPublicAccessSettings bucket = S3BlockPublicAccessSettings.parse(configuration(
                false, true, false, false));

        assertEquals(bucket, bucket.mostRestrictive(null));
    }

    @Test
    void anyFlagSetIsReported() {
        assertFalse(S3BlockPublicAccessSettings.NONE.blocksAnything());
        assertTrue(S3BlockPublicAccessSettings.parse(configuration(false, false, false, true))
                .blocksAnything());
    }

    /** The flags are XML Schema booleans, whose values are true, false, 1 and 0, with their whitespace collapsed. */
    @Test
    void aFlagHoldsAnXmlSchemaBoolean() {
        for (String value : new String[] {"true", "false", "1", "0", " true "}) {
            assertTrue(S3BlockPublicAccessSettings.flagsAreBooleans(
                    "<PublicAccessBlockConfiguration><BlockPublicAcls>" + value
                            + "</BlockPublicAcls></PublicAccessBlockConfiguration>"), value);
        }
        for (String value : new String[] {"not-a-boolean", "yes", "TRUE"}) {
            assertFalse(S3BlockPublicAccessSettings.flagsAreBooleans(
                    "<PublicAccessBlockConfiguration><RestrictPublicBuckets>" + value
                            + "</RestrictPublicBuckets></PublicAccessBlockConfiguration>"), value);
        }
        assertTrue(S3BlockPublicAccessSettings.flagsAreBooleans("<PublicAccessBlockConfiguration/>"));
    }

    /** A flag holding elements of its own holds no boolean, whatever they hold, and the flags beside it are read. */
    @Test
    void aFlagHoldingElementsHoldsNoBoolean() {
        assertFalse(S3BlockPublicAccessSettings.flagsAreBooleans("<PublicAccessBlockConfiguration><BlockPublicAcls>"
                + "<Value>true</Value></BlockPublicAcls></PublicAccessBlockConfiguration>"));
        assertFalse(S3BlockPublicAccessSettings.flagsAreBooleans("<PublicAccessBlockConfiguration>"
                + "<BlockPublicAcls>true</BlockPublicAcls><IgnorePublicAcls>true<Value/></IgnorePublicAcls>"
                + "</PublicAccessBlockConfiguration>"));
        assertTrue(S3BlockPublicAccessSettings.flagsAreBooleans("<PublicAccessBlockConfiguration>"
                + "<BlockPublicAcls>true</BlockPublicAcls><RestrictPublicBuckets>0</RestrictPublicBuckets>"
                + "</PublicAccessBlockConfiguration>"));
    }

    @Test
    void aFlagOfOneIsOn() {
        assertTrue(S3BlockPublicAccessSettings.parse(configuration(false, false, false, false)
                .replace("<IgnorePublicAcls>false<", "<IgnorePublicAcls>1<")).ignorePublicAcls());
    }
}

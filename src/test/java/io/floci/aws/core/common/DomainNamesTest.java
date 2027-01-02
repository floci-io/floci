package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DomainNamesTest {

    @Test
    void asciiLowerCasePreservesOtherCharactersAndTheTrailingDot() {
        assertEquals("api.Ä.example.", DomainNames.asciiLowerCase("API.Ä.Example."));
    }

    @Test
    void aDomainIsWithinItselfAndHoldsItsSubdomains() {
        assertTrue(DomainNames.isWithin("example.com", "example.com"));
        assertTrue(DomainNames.isWithin("app.example.com", "example.com"));
        assertTrue(DomainNames.isWithin("a.b.example.com", "example.com"));
    }

    @Test
    void onlyTheFinalDotOfAnAbsoluteNameIsDropped() {
        assertEquals("example.com", DomainNames.withoutTrailingDot("example.com."));
        assertEquals("example.com", DomainNames.withoutTrailingDot("example.com"));
    }

    @Test
    void aCertificatesWildcardStandsForOneLabel() {
        assertTrue(DomainNames.isCertifiedBy("example.com", "example.com"));
        assertTrue(DomainNames.isCertifiedBy("app.example.com", "*.example.com"));
        assertTrue(DomainNames.isCertifiedBy("*.example.com", "*.example.com"));
        assertFalse(DomainNames.isCertifiedBy("a.b.example.com", "*.example.com"));
        assertFalse(DomainNames.isCertifiedBy("example.com", "*.example.com"));
        assertFalse(DomainNames.isCertifiedBy("example", "*.example"));
    }

    @Test
    void aSharedSuffixWithoutALabelBoundaryIsNotASubdomain() {
        assertFalse(DomainNames.isWithin("badexample.com", "example.com"));
        assertFalse(DomainNames.isWithin("example.com", "app.example.com"));
        assertFalse(DomainNames.isWithin("EXAMPLE.com", "example.com"), "names are compared as given");
    }
}

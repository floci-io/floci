package io.floci.aws.services.msk;

import io.floci.aws.core.common.dns.DnsAnswer;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MskDnsRecordSourceTest {

    private static final String CLUSTER = "orders.abc123.c1.kafka.eu-west-1.amazonaws.com";

    private final MskBrokerAddresses addresses = mock(MskBrokerAddresses.class);
    private final MskDnsRecordSource source = new MskDnsRecordSource(addresses);

    // Catches: a served broker's name left to Floci's own AWS names, which answer it with Floci's address.
    @Test
    void aServedNameIsAnsweredWithItsBrokersAddresses() {
        when(addresses.addresses(CLUSTER)).thenReturn(Optional.of(List.of("10.0.1.20", "10.0.1.21")));

        Optional<DnsAnswer> answer = source.resolveAuthoritative(CLUSTER + ".", 1);

        assertEquals(List.of("10.0.1.20", "10.0.1.21"), answer.orElseThrow().addresses());
        assertEquals(DnsAnswer.DEFAULT_TTL_SECONDS, answer.orElseThrow().ttlSeconds());
    }

    // Catches: an owned name answered NXDOMAIN, for another record type or while none of its brokers is served.
    @Test
    void anOwnedNameWithNoServedBrokerOrAskedForAnotherTypeHasNoData() {
        when(addresses.addresses("b-1." + CLUSTER)).thenReturn(Optional.of(List.of()));
        when(addresses.addresses(CLUSTER)).thenReturn(Optional.of(List.of("10.0.1.20")));

        assertTrue(source.resolveAuthoritative("b-1." + CLUSTER, 1).orElseThrow().addresses().isEmpty());
        assertTrue(source.resolveAuthoritative(CLUSTER, 28).orElseThrow().addresses().isEmpty());
    }

    // Catches: a name MSK does not own claimed, or every DNS query sent through the brokers' names.
    @Test
    void aNameNoServedBrokerHasIsLeftToTheNextSource() {
        when(addresses.addresses(anyString())).thenReturn(Optional.empty());

        assertTrue(source.resolveAuthoritative("b-9." + CLUSTER, 1).isEmpty());
        assertTrue(source.resolveAuthoritative("s3.eu-west-1.amazonaws.com", 1).isEmpty());
        verify(addresses, never()).addresses("s3.eu-west-1.amazonaws.com");
    }
}

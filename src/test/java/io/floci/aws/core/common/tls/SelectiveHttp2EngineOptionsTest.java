package io.floci.aws.core.common.tls;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SelectiveHttp2EngineOptionsTest {

    @ParameterizedTest
    @CsvSource({
            "h2;http/1.1,true,h2",
            "http/1.1;h2,true,h2",
            "h2;http/1.1,false,http/1.1",
            "http/1.1,true,http/1.1",
            "h2,false,''",
            "h3,true,''"})
    void picksHttp2OnlyWhenItIsOfferedAndAllowed(String offered, boolean allowed, String selected) {
        assertEquals(selected, SelectiveHttp2EngineOptions.select(List.of(offered.split(";")), allowed));
    }
}

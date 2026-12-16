package io.floci.aws.services.account;

import io.floci.aws.core.common.JacksonConfig;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/** The {@code PutAccountName} request the account information tests send. */
final class AccountNameRequests {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private AccountNameRequests() {
    }

    static ObjectNode accountNameRequest(String name) {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("AccountName", name);
        return request;
    }

    static ObjectNode accountNameRequest(String accountId, String name) {
        return accountNameRequest(name).put("AccountId", accountId);
    }
}

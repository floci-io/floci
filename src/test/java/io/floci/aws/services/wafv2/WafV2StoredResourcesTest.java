package io.floci.aws.services.wafv2;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.wafv2.model.IpSet;
import io.floci.aws.services.wafv2.model.WebAcl;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** What IAM reads of WAF v2: the tags of the resource an ARN names, and the resource an update's lock token holds. */
class WafV2StoredResourcesTest {

    private static final String ACCOUNT = "000000000000";
    private static final String FOREIGN = "111111111111";
    private static final String ARNS = "arn:aws:wafv2:us-east-1:";

    private final AccountAwareStorageBackend<WebAcl> webAcls = AccountAwareStorageBackend.inMemory(ACCOUNT);
    private final AccountAwareStorageBackend<IpSet> ipSets = AccountAwareStorageBackend.inMemory(ACCOUNT);
    private final WafV2Service service = service();

    /**
     * A regional web ACL and a global IP set answer the tags WAF v2 keeps on them, in the account the ARN names;
     * another Region, kind, service or no ARN answers none. The caller's resource whose current lock token an update
     * gives is the one it acts on, of either scope the request's Region reaches; another account's, or a replaced
     * token, none.
     */
    @Test
    void iamReadsTheTagsOfTheResourceItsArnNamesAndTheResourceALockTokenHolds() {
        WebAcl acl = webAcl(ACCOUNT, "data", "token-1");
        IpSet office = globalIpSet("web", "token-2");
        WebAcl foreign = webAcl(FOREIGN, "partner", "token-3");

        assertEquals(Map.of("team", "data"), service.storedTags(acl.getArn()));
        assertEquals(Map.of("team", "web"), service.storedTags(office.getArn()));
        assertEquals(Map.of("team", "partner"), service.storedTags(foreign.getArn()));
        assertEquals(Map.of(), service.storedTags(acl.getArn().replace("us-east-1", "us-west-2")));
        assertEquals(Map.of(), service.storedTags(acl.getArn().replace("/webacl/", "/ipset/")));
        assertEquals(Map.of(), service.storedTags(acl.getArn().replace("/webacl/", "/managedruleset/")));
        assertEquals(Map.of(), service.storedTags(acl.getArn().replace(":wafv2:", ":waf-regional:")));
        assertEquals(Map.of(), service.storedTags("regional/webacl/edge/acl-id"));

        assertEquals(Optional.of(acl.getArn()), service.lockHolder("token-1", "us-east-1"));
        assertEquals(Optional.of(office.getArn()), service.lockHolder("token-2", "us-east-1"));
        assertEquals(Optional.of(office.getArn()), service.lockHolder("token-2", "us-west-2"));
        assertEquals(Optional.empty(), service.lockHolder("token-1", "us-west-2"));
        assertEquals(Optional.empty(), service.lockHolder("token-3", "us-east-1"));
        assertEquals(Optional.empty(), service.lockHolder("replaced", "us-east-1"));
    }

    /** A delete reads only the caller's account: another account's rule naming the ARN holds nothing. */
    @Test
    void anotherAccountsWebAclDoesNotBlockADelete() {
        IpSet set = new IpSet();
        set.setAddresses(List.of("192.0.2.0/24"));
        set.setIpAddressVersion("IPV4");
        service.createIpSet(set, "REGIONAL", "office", "us-east-1");
        webAcl(FOREIGN, "partner", "token")
                .setRules("[{\"Statement\":{\"IPSetReferenceStatement\":{\"ARN\":\"" + set.getArn() + "\"}}}]");

        service.deleteIpSet("REGIONAL", set.getId(), "office", set.getLockToken());

        assertEquals(List.of(), service.listIpSets("REGIONAL"));
    }

    /** A regional web ACL named edge in the account, tagged with the team, holding the lock token. */
    private WebAcl webAcl(String account, String team, String lockToken) {
        WebAcl acl = new WebAcl();
        acl.setId("acl-id");
        acl.setScope("REGIONAL");
        acl.setArn(ARNS + account + ":regional/webacl/edge/acl-id");
        acl.setTags(Map.of("team", team));
        acl.setLockToken(lockToken);
        webAcls.putForAccount(account, "us-east-1::REGIONAL:acl-id", acl);
        return acl;
    }

    /** A global (CLOUDFRONT) IP set named office in the caller's account, tagged with the team, holding the token. */
    private IpSet globalIpSet(String team, String lockToken) {
        IpSet set = new IpSet();
        set.setId("ip-id");
        set.setScope("CLOUDFRONT");
        set.setArn(ARNS + ACCOUNT + ":global/ipset/office/ip-id");
        set.setTags(Map.of("team", team));
        set.setLockToken(lockToken);
        ipSets.put("us-east-1::CLOUDFRONT:ip-id", set);
        return set;
    }

    private WafV2Service service() {
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.create(anyString(), anyString(), any())).thenAnswer(invocation ->
                switch (invocation.getArgument(1, String.class)) {
                    case "wafv2-webacls.json" -> webAcls;
                    case "wafv2-ipsets.json" -> ipSets;
                    default -> AccountAwareStorageBackend.inMemory(ACCOUNT);
                });
        return new WafV2Service(storageFactory, new RegionResolver("us-east-1", ACCOUNT), JacksonConfig.jsonMapper());
    }
}

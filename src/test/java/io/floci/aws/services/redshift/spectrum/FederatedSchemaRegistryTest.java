package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class FederatedSchemaRegistryTest {
    private static final String ACCOUNT = "000000000000";
    private static final String ROLE = "arn:aws:iam::000000000000:role/R";
    private static final String SECRET = "arn:aws:secretsmanager:us-east-1:000000000000:secret:s";
    private FederatedSchemaRegistry registry;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        StorageFactory factory = mock(StorageFactory.class);
        when(factory.create(eq("redshift"), eq("redshift-federated-schemas.json"), any(TypeReference.class)))
                .thenReturn(new AccountAwareStorageBackend<FederatedSchemaBinding>(new InMemoryStorage<>(), null, ACCOUNT));
        registry = new FederatedSchemaRegistry(factory);
    }

    private static FederatedSchemaBinding postgres(String cluster, String schema) {
        return new FederatedSchemaBinding(ACCOUNT, cluster, "dev", schema, FederatedEngine.POSTGRES, "orders",
                "public", "localhost", 5432, ROLE, SECRET);
    }

    @Test
    void bindsFindsListsAndForgetsAClustersSchemas() {
        registry.bind(postgres("c1", "b"));
        registry.bind(postgres("c1", "a"));
        registry.bind(postgres("c2", "a"));

        assertThat(registry.find(ACCOUNT, "c1", "dev", "a").orElseThrow(), equalTo(postgres("c1", "a")));
        assertThat(registry.list(ACCOUNT, "c1", "dev").stream().map(FederatedSchemaBinding::schemaName).toList(),
                contains("a", "b"));

        registry.removeCluster(ACCOUNT, "c1");

        assertThat(registry.list(ACCOUNT, "c1", "dev"), empty());
        assertThat(registry.list(ACCOUNT, "c2", "dev").size(), equalTo(1));
    }

    @Test
    void rejectsADuplicateSchemaInTheSameDatabase() {
        registry.bind(postgres("c1", "apg"));

        SpectrumSqlException error = assertThrows(SpectrumSqlException.class,
                () -> registry.bind(postgres("c1", "apg")));

        assertThat(error.sqlState(), equalTo("42P06"));
    }

    @Test
    void survivesAJsonRoundTrip() {
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        FederatedSchemaBinding mysql = new FederatedSchemaBinding(ACCOUNT, "c1", "dev", "ams", FederatedEngine.MYSQL,
                "shop", null, "mysql.example.com", 3307, ROLE, SECRET);

        FederatedSchemaBinding read = mapper.readValue(mapper.writeValueAsString(mysql), FederatedSchemaBinding.class);

        assertThat(read, equalTo(mysql));
    }

    @Test
    void validatesTheSourceOfTheSchema() {
        assertThrows(IllegalArgumentException.class, () -> new FederatedSchemaBinding(ACCOUNT, "c1", "dev", "apg",
                FederatedEngine.POSTGRES, "orders", null, "localhost", 5432, ROLE, SECRET));
        assertThrows(IllegalArgumentException.class, () -> new FederatedSchemaBinding(ACCOUNT, "c1", "dev", "ams",
                FederatedEngine.MYSQL, "shop", "public", "localhost", 3306, ROLE, SECRET));
        assertThrows(IllegalArgumentException.class, () -> new FederatedSchemaBinding(ACCOUNT, "c1", "dev", "apg",
                null, "orders", "public", "localhost", 5432, ROLE, SECRET));
        assertThrows(IllegalArgumentException.class, () -> new FederatedSchemaBinding(ACCOUNT, "c1", "dev", "apg",
                FederatedEngine.POSTGRES, " ", "public", "localhost", 5432, ROLE, SECRET));
        assertThrows(IllegalArgumentException.class, () -> new FederatedSchemaBinding(ACCOUNT, "c1", "dev", "apg",
                FederatedEngine.POSTGRES, "orders", "public", "", 5432, ROLE, SECRET));
        assertThrows(IllegalArgumentException.class, () -> new FederatedSchemaBinding(ACCOUNT, "c1", "dev", "apg",
                FederatedEngine.POSTGRES, "orders", "public", "localhost", 0, ROLE, SECRET));
        assertThrows(IllegalArgumentException.class, () -> new FederatedSchemaBinding(ACCOUNT, "c1", "dev", "apg",
                FederatedEngine.POSTGRES, "orders", "public", "localhost", 5432, ROLE, " "));
    }
}

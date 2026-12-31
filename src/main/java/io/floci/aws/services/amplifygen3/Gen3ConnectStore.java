package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.amplifygen3.model.Gen3Environment;
import io.floci.aws.services.amplifygen3.model.Gen3Integration;
import io.floci.aws.services.amplifygen3.model.Gen3IntegrationConnection;
import io.floci.aws.services.amplifygen3.model.Gen3NetworkConnector;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/** What environments can be connected to: the network connectors and the integrations of the account. */
@ApplicationScoped
public class Gen3ConnectStore {

    private final AccountAwareStorageBackend<Gen3NetworkConnector> connectors;
    private final AccountAwareStorageBackend<Gen3Integration> integrations;
    private final AccountAwareStorageBackend<Gen3IntegrationConnection> connections;

    @Inject
    public Gen3ConnectStore(StorageFactory storageFactory) {
        this(storageFactory.create(AmplifyGen3Service.SERVICE, "amplifygen3-network-connectors.json",
                        new TypeReference<Map<String, Gen3NetworkConnector>>() {}),
                storageFactory.create(AmplifyGen3Service.SERVICE, "amplifygen3-integrations.json",
                        new TypeReference<Map<String, Gen3Integration>>() {}),
                storageFactory.create(AmplifyGen3Service.SERVICE, "amplifygen3-integration-connections.json",
                        new TypeReference<Map<String, Gen3IntegrationConnection>>() {}));
    }

    Gen3ConnectStore(AccountAwareStorageBackend<Gen3NetworkConnector> connectors,
                     AccountAwareStorageBackend<Gen3Integration> integrations,
                     AccountAwareStorageBackend<Gen3IntegrationConnection> connections) {
        this.connectors = connectors;
        this.integrations = integrations;
        this.connections = connections;
    }

    Optional<Gen3NetworkConnector> connector(String region, String name) {
        return connectors.get(key(region, name));
    }

    Optional<Gen3NetworkConnector> connectorOfArn(String region, String arn) {
        return connector(region, nameIn(arn)).filter(found -> found.arn().equals(arn));
    }

    List<Gen3NetworkConnector> connectors(String region) {
        return connectors.scan(key -> key.startsWith(key(region, "")));
    }

    void put(Gen3NetworkConnector connector) {
        connectors.put(key(connector.region(), connector.name()), connector);
    }

    void delete(Gen3NetworkConnector connector) {
        connectors.delete(key(connector.region(), connector.name()));
    }

    Optional<Gen3Integration> integration(String region, String name) {
        return integrations.get(key(region, name));
    }

    Optional<Gen3Integration> integrationOfArn(String region, String arn) {
        return integration(region, nameIn(arn)).filter(found -> found.arn().equals(arn));
    }

    List<Gen3Integration> integrations(String region) {
        return integrations.scan(key -> key.startsWith(key(region, "")));
    }

    int integrationsOfAccount() {
        return integrations.scan(key -> true).size();
    }

    void put(Gen3Integration integration) {
        integrations.put(key(integration.region(), integration.name()), integration);
    }

    void delete(Gen3Integration integration) {
        integrations.delete(key(integration.region(), integration.name()));
    }

    Optional<Gen3IntegrationConnection> connection(String region, String id) {
        return connections.get(key(region, id));
    }

    /** The connections of the Region, the oldest first. */
    List<Gen3IntegrationConnection> connections(String region) {
        return connections.scan(key -> key.startsWith(key(region, ""))).stream()
                .sorted(Comparator.comparingDouble(Gen3IntegrationConnection::createdAt)).toList();
    }

    void put(Gen3IntegrationConnection connection) {
        connections.put(key(connection.region(), connection.id()), connection);
    }

    void delete(Gen3IntegrationConnection connection) {
        connections.delete(key(connection.region(), connection.id()));
    }

    void disconnect(String region, String environmentArn) {
        connections(region).stream().filter(connection -> connection.environmentArn().equals(environmentArn))
                .forEach(this::delete);
    }

    /**
     * The variables a deployment of {@code environment} gets: its own and those of its integrations. One of an
     * integration goes before one of the environment with its key.
     */
    Map<String, Gen3Environment.Variable> variables(String region, Gen3Environment environment) {
        Map<String, Gen3Environment.Variable> all = new TreeMap<>(environment.variables());
        for (Gen3Integration integration : integrationsOf(region, environment)) {
            integration.variables().forEach((key, variable) -> {
                if (variable.value() != null) {
                    all.put(variable.override() == null ? key : variable.override(),
                            new Gen3Environment.Variable(variable.value(), variable.type(), "ALL", null));
                }
            });
        }
        return all;
    }

    /** The integrations {@code environment} is connected to, the one connected first before the others. */
    List<Gen3Integration> integrationsOf(String region, Gen3Environment environment) {
        return connections(region).stream()
                .filter(connection -> connection.environmentArn().equals(environment.arn()))
                .map(connection -> integration(region, connection.integrationName())).flatMap(Optional::stream)
                .toList();
    }

    void clear() {
        connectors.clear();
        integrations.clear();
        connections.clear();
    }

    private static String nameIn(String arn) {
        return AwsArnUtils.isArn(arn) ? AwsArnUtils.parse(arn).resourceId() : "";
    }

    private static String key(String region, String name) {
        return region + "/" + name;
    }
}

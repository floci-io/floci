package io.floci.aws.services.sagemaker;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.S3Uri;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.sagemaker.SageMakerTrainingRunner.InterruptedContainer;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.EndpointConfigResource;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.EndpointResource;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.ModelResource;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.TrainingJobResource;
import io.floci.aws.testing.StorageTestBackends;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class SageMakerServiceTest {
    private static final String DEFAULT_ACCOUNT = "000000000000";
    private static final String OTHER_ACCOUNT = "111111111111";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    /**
     * IAM reads the tags SageMaker keeps on a resource by its ARN, in the ARN's Region, as a copy; an ARN of another
     * kind, Region or account, or naming nothing it holds, has none, and a name holding another kind's word is read as
     * its own kind.
     */
    @Test
    void storedTagsReadTheResourceTheArnNames() throws Exception {
        SageMakerService service = service();
        String arn = service.createModel(mapper.readTree("""
                {"ModelName":"endpoint-like","PrimaryContainer":{"Image":"busybox:stable"},
                 "Tags":[{"Key":"team","Value":"blue"}]}
                """), "us-east-1").path("ModelArn").asString();

        assertEquals(Map.of("team", "blue"), service.storedTags(arn));
        service.storedTags(arn).put("forged", "yes");
        assertEquals(Map.of("team", "blue"), service.storedTags(arn));
        assertEquals(Map.of(), service.storedTags(arn.replace(":us-east-1:", ":eu-west-1:")));
        assertEquals(Map.of(), service.storedTags(arn.replace(":" + DEFAULT_ACCOUNT + ":", ":" + OTHER_ACCOUNT + ":")));
        assertEquals(Map.of(), service.storedTags(arn.replace(":model/", ":endpoint/")));
        assertEquals(Map.of(), service.storedTags(arn + "-missing"));
        assertEquals(Map.of(), service.storedTags("not-an-arn"));
    }

    /**
     * Each kind of SageMaker resource is read from its own store: a model, an endpoint configuration, an endpoint and a
     * training job of one name, each tagged apart, answer their own tags by their own ARNs.
     */
    @Test
    void storedTagsReadEachKindFromItsOwnStore() throws Exception {
        SageMakerService service = service();
        String model = service.createModel(mapper.readTree("""
                {"ModelName":"same","PrimaryContainer":{"Image":"busybox:stable"},
                 "Tags":[{"Key":"kind","Value":"model"}]}
                """), "us-east-1").path("ModelArn").asString();
        String config = service.createEndpointConfig(mapper.readTree("""
                {"EndpointConfigName":"same","ProductionVariants":[{"VariantName":"AllTraffic","ModelName":"same",
                 "InitialInstanceCount":1,"InstanceType":"ml.t2.medium"}],"Tags":[{"Key":"kind","Value":"config"}]}
                """), "us-east-1").path("EndpointConfigArn").asString();
        String endpoint = service.createEndpoint(mapper.readTree("""
                {"EndpointName":"same","EndpointConfigName":"same","Tags":[{"Key":"kind","Value":"endpoint"}]}
                """), "us-east-1").path("EndpointArn").asString();
        String job = service.createTrainingJob(mapper.readTree("""
                {"TrainingJobName":"same","AlgorithmSpecification":{"TrainingImage":"busybox:stable"},
                 "OutputDataConfig":{"S3OutputPath":"s3://bucket/out"},"Tags":[{"Key":"kind","Value":"job"}]}
                """), "us-east-1").path("TrainingJobArn").asString();

        assertEquals(Map.of("kind", "model"), service.storedTags(model));
        assertEquals(Map.of("kind", "config"), service.storedTags(config));
        assertEquals(Map.of("kind", "endpoint"), service.storedTags(endpoint));
        assertEquals(Map.of("kind", "job"), service.storedTags(job));
    }

    /**
     * A tag operation and IAM's read of the tags reach the same resource the ARN names, its name all of the resource
     * part after the kind's {@code /}: tagging a model named {@code blue/x} by its ARN changes that model, not the one
     * named {@code x}, and its stored tags are the ones the tag operation changed.
     */
    @Test
    void tagOperationsAndStoredTagsReachTheResourceTheArnNames() throws Exception {
        SageMakerService service = service();
        String nested = null;
        for (String[] model : new String[][] {{"x", "red"}, {"blue/x", "blue"}}) {
            String arn = service.createModel(mapper.readTree("""
                    {"ModelName":"%s","PrimaryContainer":{"Image":"busybox:stable"},
                     "Tags":[{"Key":"team","Value":"%s"}]}""".formatted(model[0], model[1])), "us-east-1")
                    .path("ModelArn").asString();
            nested = arn;
        }
        String plain = nested.replace("model/blue/x", "model/x");

        service.addTags(mapper.readTree("{\"ResourceArn\":\"" + nested
                + "\",\"Tags\":[{\"Key\":\"owner\",\"Value\":\"blue\"}]}"));

        assertEquals(Map.of("team", "blue", "owner", "blue"), service.storedTags(nested));
        assertEquals(Map.of("team", "red"), service.storedTags(plain));
        assertEquals(2, service.listTags(mapper.readTree("{\"ResourceArn\":\"" + nested + "\"}"))
                .path("Tags").size());
    }

    @Test
    void modelCrudAndDuplicateValidation() throws Exception {
        SageMakerService service = service();
        service.createModel(mapper.readTree("""
                {"ModelName":"m1","PrimaryContainer":{"Image":"busybox:stable"},"ExecutionRoleArn":"arn:aws:iam::000000000000:role/r"}
                """), "us-east-1");
        assertEquals("m1", service.describeModel(mapper.readTree("{\"ModelName\":\"m1\"}"), "us-east-1").path("ModelName").asString());
        AwsException duplicate = assertThrows(AwsException.class, () -> service.createModel(mapper.readTree("""
                {"ModelName":"m1","PrimaryContainer":{"Image":"busybox:stable"}}
                """), "us-east-1"));
        assertEquals("ValidationException", duplicate.getErrorCode());
        service.deleteModel(mapper.readTree("{\"ModelName\":\"m1\"}"), "us-east-1");
        AwsException missing = assertThrows(AwsException.class,
                () -> service.describeModel(mapper.readTree("{\"ModelName\":\"m1\"}"), "us-east-1"));
        assertEquals("ValidationException", missing.getErrorCode());
        AwsException deleteMissing = assertThrows(AwsException.class,
                () -> service.deleteModel(mapper.readTree("{\"ModelName\":\"m1\"}"), "us-east-1"));
        assertEquals("ValidationException", deleteMissing.getErrorCode());
    }

    @Test
    void modelIsScopedByRegion() throws Exception {
        SageMakerService service = service();
        service.createModel(mapper.readTree("""
                {"ModelName":"m1","PrimaryContainer":{"Image":"busybox:stable"}}
                """), "us-east-1");
        AwsException missingInOtherRegion = assertThrows(AwsException.class,
                () -> service.describeModel(mapper.readTree("{\"ModelName\":\"m1\"}"), "us-west-2"));
        assertEquals("ValidationException", missingInOtherRegion.getErrorCode());
        // Same name, different region: not a collision, since the ARNs are regional.
        service.createModel(mapper.readTree("""
                {"ModelName":"m1","PrimaryContainer":{"Image":"busybox:stable"}}
                """), "us-west-2");
        assertEquals(1, service.listModels(mapper.readTree("{}"), "us-east-1").path("Models").size());
        assertEquals(1, service.listModels(mapper.readTree("{}"), "us-west-2").path("Models").size());
    }

    @Test
    void createModelRejectsEmptyContainers() throws Exception {
        SageMakerService service = service();
        AwsException empty = assertThrows(AwsException.class, () -> service.createModel(mapper.readTree("""
                {"ModelName":"m1","Containers":[]}
                """), "us-east-1"));
        assertEquals("ValidationException", empty.getErrorCode());
    }

    @Test
    void listModelsValidatesMaxResultsAndPaginates() throws Exception {
        SageMakerService service = service();
        for (String name : List.of("a", "b", "c")) {
            service.createModel(mapper.readTree(
                    "{\"ModelName\":\"" + name + "\",\"PrimaryContainer\":{\"Image\":\"busybox:stable\"}}"), "us-east-1");
        }
        AwsException badMax = assertThrows(AwsException.class,
                () -> service.listModels(mapper.readTree("{\"MaxResults\":0}"), "us-east-1"));
        assertEquals("ValidationException", badMax.getErrorCode());

        JsonNode firstPage = service.listModels(mapper.readTree("{\"MaxResults\":2,\"SortBy\":\"Name\",\"SortOrder\":\"Ascending\"}"), "us-east-1");
        assertEquals(2, firstPage.path("Models").size());
        assertEquals("a", firstPage.path("Models").get(0).path("ModelName").asString());
        String nextToken = firstPage.path("NextToken").asString();
        assertEquals("b", nextToken);

        JsonNode secondPage = service.listModels(
                mapper.readTree("{\"MaxResults\":2,\"SortBy\":\"Name\",\"SortOrder\":\"Ascending\",\"NextToken\":\"" + nextToken + "\"}"), "us-east-1");
        assertEquals(1, secondPage.path("Models").size());
        assertEquals("c", secondPage.path("Models").get(0).path("ModelName").asString());
        assertTrue(secondPage.path("NextToken").isMissingNode());
    }

    @Test
    void listModelsSortsByRequestedKeyAndResumesInDescendingOrder() throws Exception {
        InMemoryStorage<String, ModelResource> models = new InMemoryStorage<>();
        for (String name : List.of("a", "m", "z")) {
            ModelResource model = new ModelResource();
            model.modelName = name;
            model.creationTime = switch (name) {
                case "a" -> 2000L;
                case "m" -> 1000L;
                default -> 3000L;
            };
            models.put("us-east-1::" + name, model);
        }
        SageMakerService service = new SageMakerService(models,
                new InMemoryStorage<String, EndpointConfigResource>(),
                new InMemoryStorage<String, EndpointResource>(),
                new InMemoryStorage<String, TrainingJobResource>(),
                new RegionResolver("us-east-1", "000000000000"), mapper,
                mock(SageMakerEndpointManager.class), mock(SageMakerTrainingRunner.class),
                mock(SageMakerEventPublisher.class));

        JsonNode defaultOrder = service.listModels(mapper.readTree("{}"), "us-east-1");
        assertEquals(List.of("z", "a", "m"), modelNames(defaultOrder));
        JsonNode newestPage = service.listModels(mapper.readTree("{\"MaxResults\":2}"), "us-east-1");
        assertEquals(List.of("z", "a"), modelNames(newestPage));
        String creationCursor = newestPage.path("NextToken").asString();
        JsonNode olderPage = service.listModels(
                mapper.createObjectNode().put("MaxResults", 2).put("NextToken", creationCursor), "us-east-1");
        assertEquals(List.of("m"), modelNames(olderPage));
        JsonNode oldestFirst = service.listModels(mapper.readTree("{\"SortBy\":\"CreationTime\",\"SortOrder\":\"Ascending\"}"), "us-east-1");
        assertEquals(List.of("m", "a", "z"), modelNames(oldestFirst));

        JsonNode firstPage = service.listModels(mapper.readTree("{\"SortBy\":\"Name\",\"SortOrder\":\"Descending\",\"MaxResults\":2}"), "us-east-1");
        assertEquals(List.of("z", "m"), modelNames(firstPage));
        JsonNode secondPage = service.listModels(mapper.readTree("{\"SortBy\":\"Name\",\"SortOrder\":\"Descending\",\"MaxResults\":2,\"NextToken\":\"m\"}"), "us-east-1");
        assertEquals(List.of("a"), modelNames(secondPage));
        assertTrue(secondPage.path("NextToken").isMissingNode());

        models.delete("us-east-1::m");
        JsonNode afterCursorDeletion = service.listModels(mapper.readTree("{\"SortBy\":\"Name\",\"SortOrder\":\"Descending\",\"MaxResults\":2,\"NextToken\":\"m\"}"), "us-east-1");
        assertEquals(List.of("a"), modelNames(afterCursorDeletion));
    }

    @Test
    void listModelsCreationTimeCursorResumesEqualTimeTiesAfterDeletion() throws Exception {
        InMemoryStorage<String, ModelResource> models = new InMemoryStorage<>();
        for (String name : List.of("a", "m", "z")) {
            ModelResource model = new ModelResource();
            model.modelName = name;
            model.creationTime = name.equals("z") ? 3000L : 2000L;
            models.put("us-east-1::" + name, model);
        }
        SageMakerService service = new SageMakerService(models,
                new InMemoryStorage<String, EndpointConfigResource>(),
                new InMemoryStorage<String, EndpointResource>(),
                new InMemoryStorage<String, TrainingJobResource>(),
                new RegionResolver("us-east-1", "000000000000"), mapper,
                mock(SageMakerEndpointManager.class), mock(SageMakerTrainingRunner.class),
                mock(SageMakerEventPublisher.class));

        JsonNode firstAscending = service.listModels(
                mapper.createObjectNode().put("MaxResults", 1).put("SortOrder", "Ascending"), "us-east-1");
        assertEquals(List.of("a"), modelNames(firstAscending));
        models.delete("us-east-1::a");
        JsonNode nextAscending = service.listModels(mapper.createObjectNode()
                .put("MaxResults", 1).put("SortOrder", "Ascending")
                .put("NextToken", firstAscending.path("NextToken").asString()), "us-east-1");
        assertEquals(List.of("m"), modelNames(nextAscending));

        JsonNode firstDescending = service.listModels(mapper.createObjectNode().put("MaxResults", 1), "us-east-1");
        assertEquals(List.of("z"), modelNames(firstDescending));
        models.delete("us-east-1::z");
        JsonNode nextDescending = service.listModels(mapper.createObjectNode()
                .put("MaxResults", 1).put("NextToken", firstDescending.path("NextToken").asString()), "us-east-1");
        assertEquals(List.of("m"), modelNames(nextDescending));
    }

    @Test
    void listModelsCreationTimeCursorRejectsChangedRequestContext() throws Exception {
        SageMakerService service = service();
        for (String name : List.of("a", "b")) {
            service.createModel(mapper.readTree(
                    "{\"ModelName\":\"" + name + "\",\"PrimaryContainer\":{\"Image\":\"busybox:stable\"}}"), "us-east-1");
        }
        JsonNode first = service.listModels(mapper.createObjectNode().put("MaxResults", 1), "us-east-1");
        String token = first.path("NextToken").asString();

        AwsException changedRegion = assertThrows(AwsException.class, () -> service.listModels(
                mapper.createObjectNode().put("MaxResults", 1).put("NextToken", token), "us-west-2"));
        assertEquals("ValidationException", changedRegion.getErrorCode());
        AwsException changedOrder = assertThrows(AwsException.class, () -> service.listModels(
                mapper.createObjectNode().put("MaxResults", 1).put("SortOrder", "Ascending")
                        .put("NextToken", token), "us-east-1"));
        assertEquals("ValidationException", changedOrder.getErrorCode());
        AwsException changedFilter = assertThrows(AwsException.class, () -> service.listModels(
                mapper.createObjectNode().put("MaxResults", 1).put("NameContains", "b")
                        .put("NextToken", token), "us-east-1"));
        assertEquals("ValidationException", changedFilter.getErrorCode());
        AwsException invalidToken = assertThrows(AwsException.class, () -> service.listModels(
                mapper.createObjectNode().put("NextToken", "invalid%"), "us-east-1"));
        assertEquals("ValidationException", invalidToken.getErrorCode());
    }

    private static List<String> modelNames(JsonNode response) {
        List<String> names = new ArrayList<>();
        response.path("Models").forEach(model -> names.add(model.path("ModelName").asString()));
        return names;
    }

    @Test
    void listEndpointConfigsStillPaginatesByName() throws Exception {
        InMemoryStorage<String, EndpointConfigResource> configs = new InMemoryStorage<>();
        for (String name : List.of("a", "b")) {
            EndpointConfigResource config = new EndpointConfigResource();
            config.endpointConfigName = name;
            configs.put("us-east-1::" + name, config);
        }
        SageMakerService service = new SageMakerService(new InMemoryStorage<String, ModelResource>(), configs,
                new InMemoryStorage<String, EndpointResource>(),
                new InMemoryStorage<String, TrainingJobResource>(),
                new RegionResolver("us-east-1", "000000000000"), mapper,
                mock(SageMakerEndpointManager.class), mock(SageMakerTrainingRunner.class),
                mock(SageMakerEventPublisher.class));

        JsonNode firstPage = service.listEndpointConfigs(mapper.readTree("{\"MaxResults\":1,\"SortBy\":\"Name\",\"SortOrder\":\"Ascending\"}"), "us-east-1");
        assertEquals("a", firstPage.path("EndpointConfigs").get(0).path("EndpointConfigName").asString());
        assertEquals("a", firstPage.path("NextToken").asString());
        configs.delete("us-east-1::a");
        JsonNode secondPage = service.listEndpointConfigs(mapper.readTree("{\"MaxResults\":1,\"SortBy\":\"Name\",\"SortOrder\":\"Ascending\",\"NextToken\":\"a\"}"), "us-east-1");
        assertEquals("b", secondPage.path("EndpointConfigs").get(0).path("EndpointConfigName").asString());
        assertTrue(secondPage.path("NextToken").isMissingNode());
    }

    @Test
    void deletingAnEndpointDoesNotHoldTheServiceMonitorDuringDockerCleanup() throws Exception {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        SageMakerEndpointManager manager = new SageMakerEndpointManager(mock(ContainerBuilder.class),
                lifecycle, mock(ContainerLogStreamer.class), mock(EmulatorConfig.class, RETURNS_DEEP_STUBS),
                mock(ContainerDetector.class), mock(S3Service.class));
        InMemoryStorage<String, EndpointResource> endpoints = new InMemoryStorage<>();
        SageMakerService service = new SageMakerService(new InMemoryStorage<String, ModelResource>(),
                new InMemoryStorage<String, EndpointConfigResource>(), endpoints,
                new InMemoryStorage<String, TrainingJobResource>(), new RegionResolver("us-east-1", DEFAULT_ACCOUNT),
                mapper, manager, mock(SageMakerTrainingRunner.class),
                mock(SageMakerEventPublisher.class));
        EndpointResource ep = endpoint("InService");
        ep.accountId = DEFAULT_ACCOUNT;
        ep.containerId = "slow";
        endpoints.put("us-east-1::demo-ep", ep);
        CountDownLatch draining = new CountDownLatch(1);
        CompletableFuture<Void> release = new CompletableFuture<>();
        doAnswer(invocation -> {
            draining.countDown();
            release.join();
            return null;
        }).when(lifecycle).stopAndRemove("slow", null);
        JsonNode delete = mapper.readTree("{\"EndpointName\":\"demo-ep\"}");
        JsonNode create = mapper.readTree("{\"ModelName\":\"other\",\"PrimaryContainer\":{\"Image\":\"busybox:stable\"}}");
        CompletableFuture<Void> deletion = CompletableFuture.runAsync(() -> service.deleteEndpoint(delete, "us-east-1"));
        CompletableFuture<Void> modelCreation = null;
        try {
            assertTrue(draining.await(5, TimeUnit.SECONDS));
            modelCreation = CompletableFuture.runAsync(() -> service.createModel(create, "us-east-1"));
            modelCreation.get(2, TimeUnit.SECONDS);
            assertEquals("Deleting", service.endpoint("us-east-1", "demo-ep").orElseThrow().endpointStatus);
        } finally {
            release.complete(null);
            deletion.get(5, TimeUnit.SECONDS);
            if (modelCreation != null) {
                modelCreation.get(5, TimeUnit.SECONDS);
            }
            manager.stopManagedContainers();
        }
        assertTrue(service.endpoint("us-east-1", "demo-ep").isEmpty());
        assertTrue(service.model("us-east-1", "other").isPresent());
    }

    @Test
    void deleteEndpointConfigRequiresExistingConfig() throws Exception {
        SageMakerService service = service();
        AwsException missing = assertThrows(AwsException.class,
                () -> service.deleteEndpointConfig(mapper.readTree("{\"EndpointConfigName\":\"missing\"}"), "us-east-1"));
        assertEquals("ValidationException", missing.getErrorCode());
    }

    @Test
    void endpointConfigRequiresExistingModel() throws Exception {
        SageMakerService service = service();
        AwsException missing = assertThrows(AwsException.class, () -> service.createEndpointConfig(mapper.readTree("""
                {"EndpointConfigName":"cfg","ProductionVariants":[{"VariantName":"AllTraffic","ModelName":"missing","InitialInstanceCount":1,"InstanceType":"ml.t2.medium"}]}
                """), "us-east-1"));
        assertEquals("ValidationException", missing.getErrorCode());
    }

    @Test
    void tagsRoundTrip() throws Exception {
        SageMakerService service = service();
        String arn = service.createModel(mapper.readTree("""
                {"ModelName":"tagged","PrimaryContainer":{"Image":"busybox:stable"},"Tags":[{"Key":"a","Value":"b"}]}
                """), "us-east-1").path("ModelArn").asString();
        service.addTags(mapper.readTree("{\"ResourceArn\":\"" + arn + "\",\"Tags\":[{\"Key\":\"c\",\"Value\":\"d\"}]}"));
        assertEquals(2, service.listTags(mapper.readTree("{\"ResourceArn\":\"" + arn + "\"}")).path("Tags").size());
        service.deleteTags(mapper.readTree("{\"ResourceArn\":\"" + arn + "\",\"TagKeys\":[\"a\"]}"));
        assertEquals("c", service.listTags(mapper.readTree("{\"ResourceArn\":\"" + arn + "\"}")).path("Tags").get(0).path("Key").asString());
    }

    @Test
    void addTags_refusesMoreThanFiftyTagsOnAResource() throws Exception {
        SageMakerService service = service();
        String arn = service.createModel(mapper.readTree("""
                {"ModelName":"full","PrimaryContainer":{"Image":"busybox:stable"},"Tags":[{"Key":"a","Value":"b"}]}
                """), "us-east-1").path("ModelArn").asString();
        ObjectNode request = mapper.createObjectNode().put("ResourceArn", arn);
        for (int i = 0; i < 50; i++) {
            request.withArray("Tags").addObject().put("Key", "key-" + i).put("Value", "");
        }

        AwsException refused = assertThrows(AwsException.class, () -> service.addTags(request));

        assertEquals("ValidationException", refused.getErrorCode());
        assertEquals("Resource cannot have more than 50 tags", refused.getMessage());
        assertEquals(1, service.listTags(request).path("Tags").size());
    }

    @Test
    void tagsWithoutAKeyAreSkippedInsteadOfStoredWithANullKey() throws Exception {
        SageMakerService service = service();
        String arn = service.createModel(mapper.readTree("""
                {"ModelName":"m1","PrimaryContainer":{"Image":"busybox:stable"},"Tags":[{"Value":"orphan"},{"Key":"a","Value":"b"}]}
                """), "us-east-1").path("ModelArn").asString();
        JsonNode tags = service.listTags(mapper.readTree("{\"ResourceArn\":\"" + arn + "\"}")).path("Tags");
        assertEquals(1, tags.size());
        assertEquals("a", tags.get(0).path("Key").asString());
    }

    @Test
    void trainingJobListingFiltersByNameAndStatus() throws Exception {
        SageMakerService service = service();
        for (String name : List.of("job-a", "job-b", "other")) {
            service.createTrainingJob(mapper.readTree("""
                    {"TrainingJobName":"%s",
                     "AlgorithmSpecification":{"TrainingImage":"busybox:stable"},
                     "OutputDataConfig":{"S3OutputPath":"s3://bucket/out"}}
                    """.formatted(name)), "us-east-1");
        }
        JsonNode filtered = service.listTrainingJobs(mapper.readTree("{\"NameContains\":\"job-\"}"), "us-east-1");
        assertEquals(2, filtered.path("TrainingJobSummaries").size());

        JsonNode byStatus = service.listTrainingJobs(mapper.readTree("{\"StatusEquals\":\"Completed\"}"), "us-east-1");
        assertEquals(0, byStatus.path("TrainingJobSummaries").size());
    }

    @Test
    void describeTrainingJobReturnsTheEnvironmentAfterAReload(@TempDir Path directory) throws Exception {
        Path snapshot = directory.resolve("sagemaker-training-jobs.json");
        TypeReference<Map<String, TrainingJobResource>> type = new TypeReference<>() {};
        StorageBackend<String, TrainingJobResource> jobs =
                StorageTestBackends.create("persistent", snapshot, null, type, 0);
        SageMakerService service = service(jobs);
        createTrainingJob(service, "with-env", "{\"MODE\":\"dev\",\"EMPTY\":\"\"}");
        createTrainingJob(service, "without-env", "{}");
        JsonNode environment = mapper.readTree("{\"MODE\":\"dev\",\"EMPTY\":\"\"}");
        assertEquals(environment, describeTrainingJob(service, "with-env").path("Environment"));
        StorageTestBackends.close(jobs);

        StorageBackend<String, TrainingJobResource> reloaded =
                StorageTestBackends.create("persistent", snapshot, null, type, 0);
        reloaded.load();
        SageMakerService restarted = service(reloaded);
        assertEquals(environment, describeTrainingJob(restarted, "with-env").path("Environment"));
        assertFalse(describeTrainingJob(restarted, "without-env").has("Environment"));
    }

    @Test
    void createTrainingJobAcceptsAnEnvironmentAtItsLimits() throws Exception {
        SageMakerService service = service();
        ObjectNode environment = environmentOfSize(99);
        environment.put("K".repeat(512), "v".repeat(512));
        createTrainingJob(service, "at-the-limits", environment.toString());
        assertEquals(environment, describeTrainingJob(service, "at-the-limits").path("Environment"));

        createTrainingJob(service, "null-environment", "null");
        assertFalse(describeTrainingJob(service, "null-environment").has("Environment"));
    }

    @Test
    void createTrainingJobRejectsAnEnvironmentOutsideItsLimits() {
        String tooLong = "k".repeat(513);
        ObjectNode tooMany = environmentOfSize(101);
        String tooManyText = tooMany.properties().stream()
                .map(e -> e.getKey() + "=" + e.getValue().asString()).collect(Collectors.joining(", ", "{", "}"));
        assertEnvironmentRefused(tooMany.toString(), environmentViolation(tooManyText,
                "Member must have length less than or equal to 100"));
        String keyRules = "Map keys must satisfy constraint: [Member must have length less than or equal to 512, "
                + "Member must have length greater than or equal to 0, "
                + "Member must satisfy regular expression pattern: [a-zA-Z_][a-zA-Z0-9_]*]";
        assertEnvironmentRefused("{\"MY-MODE\":\"dev\"}", environmentViolation("{MY-MODE=dev}", keyRules));
        assertEnvironmentRefused("{\"" + tooLong + "\":\"dev\"}",
                environmentViolation("{" + tooLong + "=dev}", keyRules));
        assertEnvironmentRefused("{\"MODE\":\"" + tooLong + "\"}", environmentViolation("{MODE=" + tooLong + "}",
                "Map value must satisfy constraint: [Member must have length less than or equal to 512, "
                        + "Member must have length greater than or equal to 0, "
                        + "Member must satisfy regular expression pattern: [\\S\\s]*, "
                        + "Member must not be null]"));
    }

    private void assertEnvironmentRefused(String environment, String message) {
        SageMakerService service = service();
        AwsException refused = assertThrows(AwsException.class,
                () -> createTrainingJob(service, "refused", environment));
        assertEquals("ValidationException", refused.getErrorCode());
        assertEquals(message, refused.getMessage());
        assertThrows(AwsException.class, () -> describeTrainingJob(service, "refused"));
    }

    private static String environmentViolation(String environment, String constraint) {
        return "1 validation error detected: Value '" + environment
                + "' at 'environment' failed to satisfy constraint: " + constraint;
    }

    private ObjectNode environmentOfSize(int size) {
        ObjectNode environment = mapper.createObjectNode();
        for (int i = 0; i < size; i++) {
            environment.put("KEY_" + i, "value");
        }
        return environment;
    }


    @Test
    void s3UriParsingCoversPrefixesAndValidation() {
        S3Uri object = S3Uri.parse("s3://bucket/path/to/object");
        assertEquals("bucket", object.bucket());
        assertEquals("path/to/object", object.key());
        S3Uri bucketOnly = S3Uri.parse("s3://bucket");
        assertEquals("bucket", bucketOnly.bucket());
        assertEquals("", bucketOnly.key());
        assertThrows(IllegalArgumentException.class, () -> S3Uri.parse("http://bucket/key"));
    }

    @Test
    void trainingRunUpdatesApplyOnlyWhileTheirJobIsStillStored() throws Exception {
        InMemoryStorage<String, TrainingJobResource> jobs = new InMemoryStorage<>();
        SageMakerService service = service(jobs);
        String request = """
                {"TrainingJobName":"reset-job",
                 "AlgorithmSpecification":{"TrainingImage":"busybox:stable"},
                 "OutputDataConfig":{"S3OutputPath":"s3://bucket/out"}}
                """;
        service.createTrainingJob(mapper.readTree(request), "us-east-1");
        TrainingJobResource run = jobs.scan(key -> true).get(0);

        run.trainingJobStatus = "Completed";
        assertTrue(service.updateTrainingJob(run));
        assertEquals("Completed", describeStatus(service, "reset-job"));

        // A state reset wipes the store while the run is still finishing.
        jobs.clear();
        run.trainingJobStatus = "Failed";
        assertFalse(service.updateTrainingJob(run));
        assertTrue(jobs.scan(key -> true).isEmpty());
        assertThrows(AwsException.class, () -> describeStatus(service, "reset-job"));

        // A same-named job created after the reset is not overwritten by the old run.
        service.createTrainingJob(mapper.readTree(request), "us-east-1");
        TrainingJobResource recreated = jobs.scan(key -> true).get(0);
        run.creationTime = recreated.creationTime - 1;
        assertFalse(service.updateTrainingJob(run));
        assertEquals("InProgress", describeStatus(service, "reset-job"));
    }

    @Test
    void endpointWorkerStartsTheModelOfTheEndpointsOwnAccount() {
        WorkerFixture fixture = workerFixture();
        assertEquals("image-of-account-111",
                fixture.service().modelForEndpoint(endpoint("Creating")).primaryContainer.get("Image"));
    }

    @Test
    void endpointWorkerFindsAConfigThatOnlyItsOwnAccountHas() {
        WorkerFixture fixture = workerFixture();
        EndpointResource endpoint = endpoint("Creating");
        endpoint.endpointConfigName = "solo-cfg";
        assertEquals("image-of-account-111",
                fixture.service().modelForEndpoint(endpoint).primaryContainer.get("Image"));
    }

    @Test
    void endpointWorkerSavesItsOutcomeInTheEndpointsOwnAccount() {
        WorkerFixture fixture = workerFixture();
        assertTrue(fixture.service().finalizeEndpointStart(endpoint("InService")));
        assertEquals("InService",
                fixture.endpoints().getForAccount(OTHER_ACCOUNT, "us-east-1::demo-ep").orElseThrow().endpointStatus);
    }

    @Test
    void disabledEventBridgeSkipsTheLegacyConfigLookupForAnEndpointEvent() {
        InMemoryStorage<String, EndpointConfigResource> configs = spy(new InMemoryStorage<>());
        InMemoryStorage<String, EndpointResource> endpoints = new InMemoryStorage<>();
        SageMakerEventPublisher publisher = mock(SageMakerEventPublisher.class);
        SageMakerService service = new SageMakerService(new InMemoryStorage<>(), configs, endpoints,
                new InMemoryStorage<>(), new RegionResolver("us-east-1", DEFAULT_ACCOUNT), mapper,
                mock(SageMakerEndpointManager.class), mock(SageMakerTrainingRunner.class), publisher);
        EndpointResource previous = endpoint("Creating");
        endpoints.put("us-east-1::demo-ep", previous);

        assertTrue(service.finalizeEndpointStart(endpoint("InService")));
        assertEquals("InService", endpoints.get("us-east-1::demo-ep").orElseThrow().endpointStatus);
        verifyNoInteractions(configs);
        verify(publisher, never()).queueEndpoint(any(), any(), anyLong());
    }

    @Test
    void trainingWorkerSavesItsOutcomeInTheJobsOwnAccount() {
        WorkerFixture fixture = workerFixture();
        assertTrue(fixture.service().updateTrainingJob(trainingJob("Completed")));
        assertEquals("Completed",
                fixture.jobs().getForAccount(OTHER_ACCOUNT, "us-east-1::demo-job").orElseThrow().trainingJobStatus);
    }

    /**
     * #5664: shutdown stops every endpoint's container, so after a restart an endpoint that was running or still
     * starting goes back to Creating and starts again, written in its own account; a failed one stays as it is, and
     * one a crash left deleting is deleted.
     */
    @Test
    void restoringStartsEveryRunningOrStartingEndpointAgainInItsOwnAccount() {
        InMemoryStorage<String, EndpointResource> raw = spy(new InMemoryStorage<String, EndpointResource>());
        AccountAwareStorageBackend<EndpointResource> endpoints =
                new AccountAwareStorageBackend<>(raw, null, DEFAULT_ACCOUNT);
        SageMakerEndpointManager manager = mock(SageMakerEndpointManager.class);
        SageMakerService service = restoringService(endpoints, manager);
        EndpointResource running = endpoint("InService", "running");
        running.containerId = "stopped-on-shutdown";
        running.invokeHost = "172.17.0.9";
        running.invokePort = 32768;
        running.generation = 3;
        // A record saved before endpoints carried their account: the account it is stored under owns it.
        running.accountId = null;
        EndpointResource starting = endpoint("Creating", "starting");
        starting.accountId = DEFAULT_ACCOUNT;
        EndpointResource failed = endpoint("Failed", "failed");
        failed.failureReason = "Container did not pass /ping health check";
        endpoints.putForAccount(OTHER_ACCOUNT, "us-east-1::running", running);
        endpoints.putForAccount(DEFAULT_ACCOUNT, "us-east-1::starting", starting);
        endpoints.putForAccount(OTHER_ACCOUNT, "us-east-1::failed", failed);
        endpoints.putForAccount(OTHER_ACCOUNT, "us-east-1::deleting", endpoint("Deleting", "deleting"));
        clearInvocations(raw);

        service.restorePersistedRuntime();

        EndpointResource restored = endpoints.getForAccount(OTHER_ACCOUNT, "us-east-1::running").orElseThrow();
        assertEquals("Creating", restored.endpointStatus);
        assertNull(restored.containerId);
        assertNull(restored.invokeHost);
        assertEquals(0, restored.invokePort);
        assertEquals(4, restored.generation);
        verify(raw).put(OTHER_ACCOUNT + "/us-east-1::running", restored);
        assertEquals("Creating",
                endpoints.getForAccount(DEFAULT_ACCOUNT, "us-east-1::starting").orElseThrow().endpointStatus);
        verify(raw).put(eq(DEFAULT_ACCOUNT + "/us-east-1::starting"), any());
        EndpointResource stillFailed = endpoints.getForAccount(OTHER_ACCOUNT, "us-east-1::failed").orElseThrow();
        assertEquals("Failed", stillFailed.endpointStatus);
        assertEquals("Container did not pass /ping health check", stillFailed.failureReason);
        assertTrue(endpoints.getForAccount(OTHER_ACCOUNT, "us-east-1::deleting").isEmpty());

        ArgumentCaptor<EndpointResource> started = ArgumentCaptor.forClass(EndpointResource.class);
        verify(manager, times(2)).startEndpointAsync(started.capture(), eq(service));
        assertEquals(Map.of("running", OTHER_ACCOUNT, "starting", DEFAULT_ACCOUNT), started.getAllValues().stream()
                .collect(Collectors.toMap(endpoint -> endpoint.endpointName, endpoint -> endpoint.accountId)));
        verify(manager).stopEndpoint(argThat(endpoint -> "deleting".equals(endpoint.endpointName)));
    }

    /** One endpoint that cannot be restored leaves the others to restore, and its failure is thrown at the end. */
    @Test
    void anEndpointThatCannotBeRestoredLeavesTheOthersToRestore() {
        AccountAwareStorageBackend<EndpointResource> endpoints =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, DEFAULT_ACCOUNT);
        SageMakerEndpointManager manager = mock(SageMakerEndpointManager.class);
        SageMakerService service = restoringService(endpoints, manager);
        endpoints.putForAccount(OTHER_ACCOUNT, "us-east-1::first", endpoint("InService", "first"));
        endpoints.putForAccount(OTHER_ACCOUNT, "us-east-1::second", endpoint("InService", "second"));
        IllegalStateException cause = new IllegalStateException("worker pool shut down");
        doThrow(cause).when(manager)
                .startEndpointAsync(argThat(endpoint -> "first".equals(endpoint.endpointName)), any());

        IllegalStateException thrown = assertThrows(IllegalStateException.class, service::restorePersistedRuntime);

        assertEquals("Could not restore SageMaker endpoint first of account " + OTHER_ACCOUNT, thrown.getMessage());
        assertSame(cause, thrown.getCause());
        verify(manager).startEndpointAsync(argThat(endpoint -> "second".equals(endpoint.endpointName)), eq(service));
    }

    /**
     * A start worker runs with a copy of the endpoint, so an UpdateEndpoint while a restored endpoint is starting
     * supersedes the restore's start: its result is discarded, not published over the update.
     */
    @Test
    void anUpdateSupersedesTheStartOfARestoredEndpoint() throws Exception {
        AccountAwareStorageBackend<EndpointResource> endpoints =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, DEFAULT_ACCOUNT);
        InMemoryStorage<String, EndpointConfigResource> configs = new InMemoryStorage<>();
        configs.put("us-east-1::demo-cfg", endpointConfig("demo-cfg", "demo"));
        SageMakerEndpointManager manager = mock(SageMakerEndpointManager.class);
        SageMakerService service = new SageMakerService(new InMemoryStorage<String, ModelResource>(), configs,
                endpoints, new InMemoryStorage<String, TrainingJobResource>(),
                new RegionResolver("us-east-1", DEFAULT_ACCOUNT), mapper, manager, mock(SageMakerTrainingRunner.class),
                mock(SageMakerEventPublisher.class));
        EndpointResource stored = endpoint("InService");
        stored.accountId = DEFAULT_ACCOUNT;
        endpoints.putForAccount(DEFAULT_ACCOUNT, "us-east-1::demo-ep", stored);
        service.restorePersistedRuntime();
        ArgumentCaptor<EndpointResource> restoreRun = ArgumentCaptor.forClass(EndpointResource.class);
        verify(manager).startEndpointAsync(restoreRun.capture(), eq(service));

        service.updateEndpoint(mapper.readTree("""
                {"EndpointName":"demo-ep","EndpointConfigName":"demo-cfg"}"""), "us-east-1");
        restoreRun.getValue().endpointStatus = "InService";
        restoreRun.getValue().invokeHost = "172.17.0.9";

        assertFalse(service.finalizeEndpointStart(restoreRun.getValue()));
        EndpointResource current = endpoints.getForAccount(DEFAULT_ACCOUNT, "us-east-1::demo-ep").orElseThrow();
        assertEquals("Updating", current.endpointStatus);
        assertNull(current.invokeHost);
    }

    /** Deleting a configuration, or making another of its name, leaves the endpoints made with it as they are. */
    @Test
    void anEndpointKeepsTheAsyncConfigurationItWasMadeWith() throws Exception {
        SageMakerService service = service();
        service.createModel(mapper.readTree("""
                {"ModelName": "m", "PrimaryContainer": {"Image": "busybox:stable"}}"""), "us-east-1");
        String config = """
                {"EndpointConfigName": "c", "ProductionVariants": [{"VariantName": "v", "ModelName": "m"}]%s}""";
        String async = """
                , "AsyncInferenceConfig": {"OutputConfig": {"S3OutputPath": "s3://results/out"}}""";
        service.createEndpointConfig(mapper.readTree(config.formatted(async)), "us-east-1");
        JsonNode endpoint = mapper.readTree("""
                {"EndpointName": "e", "EndpointConfigName": "c"}""");
        service.createEndpoint(endpoint, "us-east-1");

        service.deleteEndpointConfig(mapper.readTree("{\"EndpointConfigName\": \"c\"}"), "us-east-1");
        service.createEndpointConfig(mapper.readTree(config.formatted("")), "us-east-1");

        assertEquals("s3://results/out", service.asyncInferenceConfig(service.endpoint("us-east-1", "e").orElseThrow())
                .orElseThrow().path("OutputConfig").path("S3OutputPath").stringValue());
        service.updateEndpoint(endpoint, "us-east-1");
        assertTrue(service.asyncInferenceConfig(service.endpoint("us-east-1", "e").orElseThrow()).isEmpty());
    }

    /** A start publishes its own fields onto the stored endpoint, keeping what was written to it meanwhile. */
    @Test
    void aStartsResultKeepsTagsAddedWhileItRan() {
        WorkerFixture fixture = workerFixture();
        fixture.endpoints().getForAccount(OTHER_ACCOUNT, "us-east-1::demo-ep").orElseThrow().tags.put("team", "ml");
        EndpointResource run = endpoint("InService");
        run.invokeHost = "172.17.0.9";
        run.invokePort = 32768;
        run.hostedVariant = "AllTraffic";

        assertTrue(fixture.service().finalizeEndpointStart(run));

        EndpointResource current = fixture.endpoints().getForAccount(OTHER_ACCOUNT, "us-east-1::demo-ep").orElseThrow();
        assertEquals("InService", current.endpointStatus);
        assertEquals("172.17.0.9", current.invokeHost);
        assertEquals(32768, current.invokePort);
        assertEquals("AllTraffic", current.hostedVariant);
        assertEquals(Map.of("team", "ml"), current.tags);
    }

    /**
     * A record from before stores were account-scoped is moved into the default account, not copied there: a second
     * restart restores it once, and a deleting one is gone for good.
     */
    @Test
    void aRecordFromBeforeAccountScopedStoresIsMovedNotCopied() {
        InMemoryStorage<String, EndpointResource> raw = new InMemoryStorage<>();
        AccountAwareStorageBackend<EndpointResource> endpoints =
                new AccountAwareStorageBackend<>(raw, null, DEFAULT_ACCOUNT);
        SageMakerEndpointManager manager = mock(SageMakerEndpointManager.class);
        SageMakerService service = restoringService(endpoints, manager);
        EndpointResource legacy = endpoint("InService", "legacy");
        legacy.accountId = null;
        raw.put("us-east-1::legacy", legacy);
        EndpointResource gone = endpoint("Deleting", "gone");
        gone.accountId = null;
        raw.put("us-east-1::gone", gone);

        service.restorePersistedRuntime();
        service.restorePersistedRuntime();

        assertEquals(Set.of(DEFAULT_ACCOUNT + "/us-east-1::legacy"), raw.keys());
        verify(manager, times(2)).startEndpointAsync(argThat(endpoint -> "legacy".equals(endpoint.endpointName)),
                eq(service));
        assertEquals(3, endpoints.getForAccount(DEFAULT_ACCOUNT, "us-east-1::legacy").orElseThrow().generation);
    }

    private SageMakerService restoringService(AccountAwareStorageBackend<EndpointResource> endpoints,
                                              SageMakerEndpointManager manager) {
        return new SageMakerService(new InMemoryStorage<String, ModelResource>(),
                new InMemoryStorage<String, EndpointConfigResource>(), endpoints,
                new InMemoryStorage<String, TrainingJobResource>(), new RegionResolver("us-east-1", DEFAULT_ACCOUNT),
                mapper, manager, mock(SageMakerTrainingRunner.class),
                mock(SageMakerEventPublisher.class));
    }

    private static EndpointResource endpoint(String status, String name) {
        EndpointResource endpoint = endpoint(status);
        endpoint.endpointName = name;
        return endpoint;
    }

    private record WorkerFixture(SageMakerService service,
                                 AccountAwareStorageBackend<EndpointResource> endpoints,
                                 AccountAwareStorageBackend<TrainingJobResource> jobs) {
    }

    /**
     * #8373: the endpoint and training workers call back on their own threads, outside any request,
     * where an account-aware store reads the default account. Stores with no request context stand
     * in for that thread. Account 111 owns the resources; the default account holds a same-named
     * endpoint config and model with a different image, and nothing named {@code solo-cfg}.
     */
    private WorkerFixture workerFixture() {
        AccountAwareStorageBackend<ModelResource> models =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, DEFAULT_ACCOUNT);
        AccountAwareStorageBackend<EndpointConfigResource> configs =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, DEFAULT_ACCOUNT);
        AccountAwareStorageBackend<EndpointResource> endpoints =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, DEFAULT_ACCOUNT);
        AccountAwareStorageBackend<TrainingJobResource> jobs =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, DEFAULT_ACCOUNT);
        SageMakerService service = new SageMakerService(models, configs, endpoints, jobs,
                new RegionResolver("us-east-1", DEFAULT_ACCOUNT), mapper,
                mock(SageMakerEndpointManager.class), mock(SageMakerTrainingRunner.class),
                mock(SageMakerEventPublisher.class));

        models.putForAccount(DEFAULT_ACCOUNT, "us-east-1::demo", model("demo", "image-of-default-account"));
        configs.putForAccount(DEFAULT_ACCOUNT, "us-east-1::demo-cfg", endpointConfig("demo-cfg", "demo"));
        models.putForAccount(OTHER_ACCOUNT, "us-east-1::demo", model("demo", "image-of-account-111"));
        configs.putForAccount(OTHER_ACCOUNT, "us-east-1::demo-cfg", endpointConfig("demo-cfg", "demo"));
        models.putForAccount(OTHER_ACCOUNT, "us-east-1::solo", model("solo", "image-of-account-111"));
        configs.putForAccount(OTHER_ACCOUNT, "us-east-1::solo-cfg", endpointConfig("solo-cfg", "solo"));
        endpoints.putForAccount(OTHER_ACCOUNT, "us-east-1::demo-ep", endpoint("Creating"));
        jobs.putForAccount(OTHER_ACCOUNT, "us-east-1::demo-job", trainingJob("InProgress"));
        return new WorkerFixture(service, endpoints, jobs);
    }

    private static ModelResource model(String name, String image) {
        ModelResource model = new ModelResource();
        model.modelName = name;
        model.region = "us-east-1";
        model.primaryContainer.put("Image", image);
        return model;
    }

    private static EndpointConfigResource endpointConfig(String name, String modelName) {
        EndpointConfigResource config = new EndpointConfigResource();
        config.endpointConfigName = name;
        config.region = "us-east-1";
        config.productionVariants.add(new HashMap<>(Map.of("VariantName", "v", "ModelName", modelName)));
        return config;
    }

    /** A fresh object each call, so a check of the stored record proves a write rather than a shared reference. */
    private static EndpointResource endpoint(String status) {
        EndpointResource endpoint = new EndpointResource();
        endpoint.endpointName = "demo-ep";
        endpoint.endpointConfigName = "demo-cfg";
        endpoint.endpointStatus = status;
        endpoint.region = "us-east-1";
        endpoint.accountId = OTHER_ACCOUNT;
        endpoint.generation = 1;
        return endpoint;
    }

    @Test
    void describeAndListTrainingJobIncludeHyperParametersRoleLastModifiedAndTransitions() throws Exception {
        InMemoryStorage<String, TrainingJobResource> jobs = new InMemoryStorage<>();
        SageMakerService service = service(jobs);
        service.createTrainingJob(mapper.readTree("""
                {"TrainingJobName":"job-meta",
                 "RoleArn":"arn:aws:iam::000000000000:role/sm-train",
                 "HyperParameters":{"epochs":"3","lr":"0.01"},
                 "AlgorithmSpecification":{"TrainingImage":"busybox:stable"},
                 "OutputDataConfig":{"S3OutputPath":"s3://bucket/out"}}
                """), "us-east-1");

        JsonNode initial = service.describeTrainingJob(mapper.readTree("{\"TrainingJobName\":\"job-meta\"}"), "us-east-1");
        assertEquals("arn:aws:iam::000000000000:role/sm-train", initial.path("RoleArn").asString());
        assertEquals("3", initial.path("HyperParameters").path("epochs").asString());
        assertEquals("0.01", initial.path("HyperParameters").path("lr").asString());
        assertTrue(initial.path("LastModifiedTime").asDouble() >= initial.path("CreationTime").asDouble());
        assertEquals(1, initial.path("SecondaryStatusTransitions").size());
        assertEquals("Starting", initial.path("SecondaryStatusTransitions").get(0).path("Status").asString());
        assertTrue(initial.path("SecondaryStatusTransitions").get(0).has("StartTime"));
        assertFalse(initial.path("SecondaryStatusTransitions").get(0).has("EndTime"));

        TrainingJobResource stored = jobs.scan(k -> true).get(0);
        long t1 = stored.creationTime + 2_000L;
        long t2 = stored.creationTime + 5_000L;
        stored.recordSecondaryStatus("Training", t1, null);
        stored.trainingJobStatus = "Completed";
        stored.trainingEndTime = t2;
        stored.recordSecondaryStatus("Completed", t2, null);
        service.updateTrainingJob(stored);

        JsonNode finished = service.describeTrainingJob(mapper.readTree("{\"TrainingJobName\":\"job-meta\"}"), "us-east-1");
        assertEquals(3, finished.path("SecondaryStatusTransitions").size());
        assertEquals("Starting", finished.path("SecondaryStatusTransitions").get(0).path("Status").asString());
        assertTrue(finished.path("SecondaryStatusTransitions").get(0).has("EndTime"));
        assertEquals("Training", finished.path("SecondaryStatusTransitions").get(1).path("Status").asString());
        assertTrue(finished.path("SecondaryStatusTransitions").get(1).has("EndTime"));
        assertEquals("Completed", finished.path("SecondaryStatusTransitions").get(2).path("Status").asString());
        assertTrue(finished.path("SecondaryStatusTransitions").get(2).has("EndTime"));
        assertTrue(finished.path("LastModifiedTime").asDouble() >= finished.path("TrainingEndTime").asDouble());

        JsonNode listOut = service.listTrainingJobs(mapper.readTree("{}"), "us-east-1");
        JsonNode summary = listOut.path("TrainingJobSummaries").get(0);
        assertTrue(summary.has("TrainingEndTime"));
        assertTrue(summary.has("LastModifiedTime"));
        assertEquals(finished.path("TrainingEndTime").asDouble(), summary.path("TrainingEndTime").asDouble());
        assertEquals(finished.path("LastModifiedTime").asDouble(), summary.path("LastModifiedTime").asDouble());
    }

    @Test
    void stopTrainingJobUpdatesTransitionsAndSummaryTimestamps() throws Exception {
        SageMakerService service = service();
        service.createTrainingJob(mapper.readTree("""
                {"TrainingJobName":"job-stop",
                 "RoleArn":"arn:aws:iam::000000000000:role/sm-stop",
                 "AlgorithmSpecification":{"TrainingImage":"busybox:stable"},
                 "OutputDataConfig":{"S3OutputPath":"s3://bucket/out"}}
                """), "us-east-1");

        service.stopTrainingJob(mapper.readTree("{\"TrainingJobName\":\"job-stop\"}"), "us-east-1");

        JsonNode stopping = service.describeTrainingJob(mapper.readTree("{\"TrainingJobName\":\"job-stop\"}"), "us-east-1");
        assertEquals("Stopping", stopping.path("TrainingJobStatus").asString());
        assertEquals("Stopping", stopping.path("SecondaryStatus").asString());
        assertEquals(2, stopping.path("SecondaryStatusTransitions").size());
        assertEquals("Stopping", stopping.path("SecondaryStatusTransitions").get(1).path("Status").asString());
        assertTrue(stopping.path("SecondaryStatusTransitions").get(0).has("EndTime"));
        assertFalse(stopping.path("SecondaryStatusTransitions").get(1).has("EndTime"));
        assertTrue(stopping.has("LastModifiedTime"));
        assertFalse(stopping.has("TrainingEndTime"));

        JsonNode summary = service.listTrainingJobs(mapper.readTree("{}"), "us-east-1")
                .path("TrainingJobSummaries").get(0);
        assertEquals("Stopping", summary.path("TrainingJobStatus").asString());
        assertTrue(summary.has("LastModifiedTime"));
        assertFalse(summary.has("TrainingEndTime"));
    }

    @Test
    void legacyTrainingJobFallsBackToTrainingEndTimeForLastModified() throws Exception {
        InMemoryStorage<String, TrainingJobResource> jobs = new InMemoryStorage<>();
        SageMakerService service = service(jobs);
        TrainingJobResource legacy = trainingJob("Completed");
        legacy.accountId = "000000000000";
        legacy.trainingJobArn = "arn:aws:sagemaker:us-east-1:000000000000:training-job/demo-job";
        legacy.trainingStartTime = 2000L;
        legacy.trainingEndTime = 9000L;
        jobs.put("us-east-1::demo-job", legacy);

        JsonNode described = service.describeTrainingJob(mapper.readTree("{\"TrainingJobName\":\"demo-job\"}"), "us-east-1");
        JsonNode summary = service.listTrainingJobs(mapper.readTree("{}"), "us-east-1")
                .path("TrainingJobSummaries").get(0);
        assertEquals(9.0, described.path("LastModifiedTime").asDouble());
        assertEquals(9.0, summary.path("LastModifiedTime").asDouble());
    }

    private static TrainingJobResource trainingJob(String status) {
        TrainingJobResource job = new TrainingJobResource();
        job.trainingJobName = "demo-job";
        job.trainingJobArn = "arn:aws:sagemaker:us-east-1:" + OTHER_ACCOUNT + ":training-job/demo-job";
        job.trainingJobStatus = status;
        job.creationTime = 1000L;
        job.region = "us-east-1";
        job.accountId = OTHER_ACCOUNT;
        return job;
    }

    @Test
    void restartFailsInterruptedTrainingAndPreservesTheResultOnLaterRestarts() {
        InMemoryStorage<String, TrainingJobResource> jobs = spy(new InMemoryStorage<>());
        SageMakerTrainingRunner runner = mock(SageMakerTrainingRunner.class);
        TrainingJobResource run = trainingJob("InProgress");
        run.secondaryStatus = "Training";
        run.containerId = "old-container";
        jobs.put("us-east-1::demo-job", run);
        clearInvocations(jobs);
        SageMakerService service = new SageMakerService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), jobs, new RegionResolver("us-east-1", DEFAULT_ACCOUNT), mapper,
                mock(SageMakerEndpointManager.class), runner,
                mock(SageMakerEventPublisher.class));
        service.restorePersistedRuntime();

        JsonNode request = mapper.createObjectNode().put("TrainingJobName", "demo-job");
        JsonNode result = service.describeTrainingJob(request, "us-east-1");
        assertEquals("Failed", result.path("TrainingJobStatus").asString());
        assertEquals("Failed", result.path("SecondaryStatus").asString());
        assertTrue(result.path("FailureReason").asString().contains("restart"));
        assertTrue(result.path("TrainingEndTime").asDouble() > 0);
        assertEquals("old-container", run.containerId);

        service.restorePersistedRuntime();
        assertEquals(result, service.describeTrainingJob(request, "us-east-1"));
        verify(jobs).put("us-east-1::demo-job", run);
        InterruptedContainer old = new InterruptedContainer(DEFAULT_ACCOUNT, "us-east-1::demo-job", "old-container");
        verify(runner, times(2)).cleanupAfterRestart(List.of(old), service);

        service.confirmTrainingCleanup(old);
        assertNull(run.containerId);
        service.restorePersistedRuntime();
        verify(runner, times(2)).cleanupAfterRestart(any(), eq(service));
        assertEquals(result, service.describeTrainingJob(request, "us-east-1"));

        TrainingJobResource replacement = trainingJob("InProgress");
        replacement.containerId = "new-container";
        jobs.put(old.key(), replacement);
        service.confirmTrainingCleanup(old);
        assertEquals("new-container", replacement.containerId);
    }

    @Test
    void restartRecoversTrainingInItsOwnAccountAndLeavesCompletedJobsAlone() {
        WorkerFixture fixture = workerFixture();
        String key = "us-east-1::demo-job";
        TrainingJobResource completed = trainingJob("Completed");
        completed.accountId = DEFAULT_ACCOUNT;
        completed.trainingEndTime = 1234L;
        fixture.jobs().putForAccount(DEFAULT_ACCOUNT, key, completed);

        fixture.service().restorePersistedRuntime();

        assertEquals("Failed", fixture.jobs().getForAccount(OTHER_ACCOUNT, key).orElseThrow().trainingJobStatus);
        TrainingJobResource saved = fixture.jobs().getForAccount(DEFAULT_ACCOUNT, key).orElseThrow();
        assertEquals("Completed", saved.trainingJobStatus);
        assertEquals(1234L, saved.trainingEndTime);
    }

    @Test
    void stoppingATrainingJobLeavesItsEndToTheRunner() throws Exception {
        InMemoryStorage<String, TrainingJobResource> jobs = new InMemoryStorage<>();
        SageMakerTrainingRunner runner = mock(SageMakerTrainingRunner.class);
        TrainingJobResource job = trainingJob("InProgress");
        jobs.put("us-east-1::demo-job", job);
        SageMakerService service = service(jobs, runner);

        service.stopTrainingJob(mapper.readTree("{\"TrainingJobName\":\"demo-job\"}"), "us-east-1");
        service.stopTrainingJob(mapper.readTree("{\"TrainingJobName\":\"demo-job\"}"), "us-east-1");

        assertEquals("Stopping", job.trainingJobStatus);
        assertEquals("Stopping", job.secondaryStatus);
        assertEquals(0, job.trainingEndTime);
        verify(runner).stop(job);
    }

    @Test
    void restartFinishesARequestedStop() {
        InMemoryStorage<String, TrainingJobResource> jobs = new InMemoryStorage<>();
        TrainingJobResource job = trainingJob("Stopping");
        jobs.put("us-east-1::demo-job", job);

        service(jobs).restorePersistedRuntime();

        assertEquals("Stopped", job.trainingJobStatus);
        assertEquals("Stopped", job.secondaryStatus);
        assertNull(job.failureReason);
        assertTrue(job.trainingEndTime > 0);
    }

    @Test
    void endpointScanFailureDoesNotStrandTrainingJobs() {
        InMemoryStorage<String, EndpointResource> endpoints = spy(new InMemoryStorage<>());
        doThrow(new IllegalStateException("scan failed")).when(endpoints).scan(any());
        InMemoryStorage<String, TrainingJobResource> jobs = new InMemoryStorage<>();
        TrainingJobResource job = trainingJob("InProgress");
        jobs.put("us-east-1::demo-job", job);
        SageMakerService service = new SageMakerService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                endpoints, jobs, new RegionResolver("us-east-1", DEFAULT_ACCOUNT), mapper,
                mock(SageMakerEndpointManager.class), mock(SageMakerTrainingRunner.class),
                mock(SageMakerEventPublisher.class));

        assertThrows(IllegalStateException.class, service::restorePersistedRuntime);
        assertEquals("Failed", job.trainingJobStatus);
    }

    @Test
    void aFailedTrainingWriteDoesNotPreventTheNextWrite() {
        InMemoryStorage<String, TrainingJobResource> jobs = spy(new InMemoryStorage<>());
        jobs.put("first", trainingJob("InProgress"));
        jobs.put("second", trainingJob("InProgress"));
        clearInvocations(jobs);
        doThrow(new IllegalStateException("write failed")).doCallRealMethod().when(jobs).put(any(), any());

        service(jobs).restorePersistedRuntime();

        verify(jobs, times(2)).put(any(), any());
    }

    private String describeStatus(SageMakerService service, String name) throws Exception {
        return describeTrainingJob(service, name).path("TrainingJobStatus").asString();
    }

    private JsonNode describeTrainingJob(SageMakerService service, String name) throws Exception {
        return service.describeTrainingJob(mapper.readTree("{\"TrainingJobName\":\"" + name + "\"}"), "us-east-1");
    }

    private void createTrainingJob(SageMakerService service, String name, String environment) throws Exception {
        service.createTrainingJob(mapper.readTree("""
                {"TrainingJobName":"%s",
                 "AlgorithmSpecification":{"TrainingImage":"busybox:stable"},
                 "OutputDataConfig":{"S3OutputPath":"s3://bucket/out"},
                 "Environment":%s}
                """.formatted(name, environment)), "us-east-1");
    }

    private SageMakerService service() {
        return service(new InMemoryStorage<String, TrainingJobResource>());
    }

    private SageMakerService service(StorageBackend<String, TrainingJobResource> trainingJobs) {
        return service(trainingJobs, mock(SageMakerTrainingRunner.class));
    }

    private SageMakerService service(StorageBackend<String, TrainingJobResource> trainingJobs,
                                     SageMakerTrainingRunner runner) {
        return new SageMakerService(new InMemoryStorage<String, ModelResource>(),
                new InMemoryStorage<String, EndpointConfigResource>(),
                new InMemoryStorage<String, EndpointResource>(),
                trainingJobs,
                new RegionResolver("us-east-1", "000000000000"), mapper,
                mock(SageMakerEndpointManager.class), runner,
                mock(SageMakerEventPublisher.class));
    }
}

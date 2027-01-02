package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.core.storage.InMemoryStorage;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Sends the same random requests to both engines and compares every answer, the refusals too. V1 keeps plain trees, so
 * it shows what V2 has to answer although V2 reads, changes and passes on items without their trees.
 */
class DynamoDbEnginesAnswerAlikeTest {

    private static final String REGION = "us-east-1";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final List<String> PATHS = List.of("a", "b", "g", "n", "s", "m", "l", "m.x", "m.y", "m.x.z", "l[0]",
            "l[1]", "l[7]", "l[0].x", "fresh", "deep.er");
    private static final List<String> TEXTS = List.of("a", "b", "\u00e9", "\ud83d\ude00", "\"quoted\"", "\\");

    private record Answer(int status, JsonNode body) {
    }

    private record Engine(NativeDynamoDbJsonHandler handler, DynamoDbStreamService streams) {

        static Engine of(DynamoDbItemEngine engine) {
            InMemoryStorage<String, TableDefinition> tables = new InMemoryStorage<>();
            return of(engine, tables, new DynamoDbStreamService(MAPPER, tables));
        }

        static Engine of(DynamoDbItemEngine engine, InMemoryStorage<String, TableDefinition> tables,
                         DynamoDbStreamService streams) {
            DynamoDbService service = new DynamoDbService(tables, new InMemoryStorage<>(), new InMemoryStorage<>(),
                    new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                    new RegionResolver(REGION, "000000000000"), streams, null, null, MAPPER, 0, 0, 0,
                    Clock.systemUTC(), Runnable::run, DynamoDbService.TableStateWindows.NONE, 0, engine, false,
                    DynamoDbPointInTimeRecovery.DEFAULT_MAX_HISTORY_BYTES);
            return new Engine(new NativeDynamoDbJsonHandler(service, streams, null, MAPPER), streams);
        }

        /** The answer as a client reads it, or the error. */
        Answer call(String action, String request) throws Exception {
            try {
                Response response = handler.handle(action, MAPPER.readTree(request), REGION);
                return new Answer(response.getStatus(),
                        MAPPER.readTree(MAPPER.writeValueAsBytes(response.getEntity())));
            } catch (AwsException e) {
                return new Answer(e.getHttpStatus(),
                        MAPPER.createObjectNode().put(e.getErrorCode(), e.getMessage()));
            }
        }

        JsonNode answered(String action, String request) throws Exception {
            Answer answer = call(action, request);
            assertEquals(200, answer.status(), () -> action + ": " + answer.body());
            return answer.body();
        }

        /** What a consumer of the stream reads of each change. */
        List<JsonNode> changes(String streamArn) {
            String iterator = streams.getShardIterator(streamArn, DynamoDbStreamService.SHARD_ID, "TRIM_HORIZON", null);
            return streams.getRecords(iterator, 1_000).records().stream().map(record -> {
                ObjectNode change = MAPPER.createObjectNode().put("event", record.getEventName());
                change.set("keys", record.getKeys());
                change.set("new", record.getNewImage());
                change.set("old", record.getOldImage());
                return MAPPER.readTree(MAPPER.writeValueAsBytes(change));
            }).toList();
        }
    }

    private final Engine v1 = Engine.of(DynamoDbNativeEngine.V1);
    private Engine v2;
    private final Map<String, int[]> answered = new TreeMap<>();

    @Test
    void everyAnswerIsTheSame() throws Exception {
        v2 = Engine.of(DynamoDbNativeEngine.V2);
        everyAnswerIsTheSame(() -> v2);
    }

    /** The process ends and starts again from time to time. It has only the files then. */
    @Test
    void everyAnswerIsTheSameWithTheItemsOnDisk(@TempDir Path directory) throws Exception {
        InMemoryStorage<String, TableDefinition> tables = new InMemoryStorage<>();
        DynamoDbStreamService streams = new DynamoDbStreamService(MAPPER, tables);
        v2 = Engine.of(new DynamoDbItemsOnDisk(directory), tables, streams);
        everyAnswerIsTheSame(() -> Engine.of(new DynamoDbItemsOnDisk(directory), tables, streams));
    }

    private void everyAnswerIsTheSame(Supplier<Engine> restarted) throws Exception {
        String table = """
                {"TableName":"Things","BillingMode":"PAY_PER_REQUEST",
                 "AttributeDefinitions":[{"AttributeName":"pk","AttributeType":"S"},
                  {"AttributeName":"sk","AttributeType":"N"},{"AttributeName":"g","AttributeType":"S"},
                  {"AttributeName":"n","AttributeType":"N"}],
                 "KeySchema":[{"AttributeName":"pk","KeyType":"HASH"},{"AttributeName":"sk","KeyType":"RANGE"}],
                 "GlobalSecondaryIndexes":[
                  {"IndexName":"All","KeySchema":[{"AttributeName":"g","KeyType":"HASH"},
                   {"AttributeName":"n","KeyType":"RANGE"}],"Projection":{"ProjectionType":"ALL"}},
                  {"IndexName":"Some","KeySchema":[{"AttributeName":"g","KeyType":"HASH"}],
                   "Projection":{"ProjectionType":"INCLUDE","NonKeyAttributes":["a","m"]}}],
                 "StreamSpecification":{"StreamEnabled":true,"StreamViewType":"NEW_AND_OLD_IMAGES"}}""";
        List<String> streamArns = new ArrayList<>();
        for (Engine engine : List.of(v1, v2)) {
            streamArns.add(engine.answered("CreateTable", table).path("TableDescription").path("LatestStreamArn")
                    .asString());
        }
        Random random = new Random(20261231);
        for (int request = 0; request < 12_000; request++) {
            String about = "request " + request;
            switch (random.nextInt(12)) {
                case 0, 1, 2 -> same("PutItem", put(random), about);
                case 3, 4, 5, 6 -> same("UpdateItem", update(random, true), about);
                case 7 -> same("UpdateItem", legacyUpdate(random), about);
                case 8 -> same("TransactWriteItems", transaction(random), about);
                case 9 -> same("DeleteItem", "{\"TableName\":\"Things\",\"ReturnValues\":\"ALL_OLD\",\"Key\":" + key(random)
                        + "}", about);
                case 10 -> {
                    ObjectNode get = request(random);
                    get.set("Key", MAPPER.readTree(key(random)));
                    same("GetItem", project(get, random).toString(), about);
                }
                default -> same("Query", query(random), about);
            }
            if (request % 400 == 0) {
                sameTables(about);
            }
            if (request % 700 == 0) {
                v2 = restarted.get();
            }
        }
        List<JsonNode> changes = v1.changes(streamArns.get(0));
        assertEquals(1_000, changes.size());
        assertEquals(changes, v2.changes(streamArns.get(1)));
        answered.forEach((action, count) -> assertTrue(count[1] >= 30,
                action + ": only " + count[1] + " of " + count[0] + " requests were valid"));
    }

    private void sameTables(String about) throws Exception {
        same("Scan", "{\"TableName\":\"Things\",\"ReturnConsumedCapacity\":\"TOTAL\"}", about);
        same("Scan", "{\"TableName\":\"Things\",\"IndexName\":\"Some\"}", about);
        String restored = "Restored" + about.replaceAll("\\D", "");
        List<JsonNode> answers = new ArrayList<>();
        for (Engine engine : List.of(v1, v2)) {
            String backup = engine.answered("CreateBackup", "{\"TableName\":\"Things\",\"BackupName\":\"now\"}")
                    .path("BackupDetails").path("BackupArn").asString();
            // The restored table has one other index, so its items need the positions of other keys.
            engine.answered("RestoreTableFromBackup", """
                    {"TargetTableName":"%s","BackupArn":"%s","GlobalSecondaryIndexOverride":[{"IndexName":"Some",
                     "KeySchema":[{"AttributeName":"g","KeyType":"HASH"}],"Projection":{"ProjectionType":"INCLUDE",
                     "NonKeyAttributes":["a","m"]}}]}""".formatted(restored, backup));
            answers.add(engine.answered("Scan", "{\"TableName\":\"" + restored + "\",\"IndexName\":\"Some\"}"));
            answers.add(engine.answered("Scan", "{\"TableName\":\"" + restored + "\"}"));
            engine.answered("DeleteTable", "{\"TableName\":\"" + restored + "\"}");
        }
        assertEquals(answers.get(0), answers.get(2), "restored index, " + about);
        assertEquals(answers.get(1), answers.get(3), "restored table, " + about);
        assertTrue(answers.get(3).path("Count").intValue() > 0 || about.equals("request 0"), answers.get(3)::toString);
    }

    private void same(String action, String request, String about) throws Exception {
        Answer expected = v1.call(action, request);
        assertEquals(expected, v2.call(action, request), () -> about + ": " + action + " " + request);
        int[] count = answered.computeIfAbsent(action, ignored -> new int[2]);
        count[0]++;
        count[1] += expected.status() == 200 ? 1 : 0;
    }

    private static String key(Random random) {
        return "{\"pk\":{\"S\":\"p" + random.nextInt(3) + "\"},\"sk\":{\"N\":\"" + random.nextInt(8) + "\"}}";
    }

    private static String put(Random random) {
        ObjectNode item = (ObjectNode) MAPPER.readTree(key(random));
        for (String name : List.of("a", "b", "g", "n", "s", "m", "l")) {
            if (random.nextInt(4) != 0) {
                item.set(name, switch (name) {
                    case "g" -> text(random);
                    case "n" -> number(random);
                    case "s" -> set(random);
                    case "m" -> map(random, 0);
                    case "l" -> list(random, 0);
                    default -> value(random, 0);
                });
            }
        }
        ObjectNode request = request(random);
        request.set("Item", item);
        request.put("ReturnValues", random.nextBoolean() ? "ALL_OLD" : "NONE");
        if (random.nextInt(4) == 0) {
            request.put("ConditionExpression", random.nextBoolean() ? "attribute_not_exists(a)" : "size(l) > size(m)");
        }
        return request.toString();
    }

    /** One to four changes of paths that are often there, and sometimes clash or have the wrong type. */
    private static String update(Random random, boolean alone) {
        ObjectNode request = request(random);
        request.set("Key", MAPPER.readTree(key(random)));
        ObjectNode values = MAPPER.createObjectNode();
        Map<String, List<String>> sections = new TreeMap<>();
        Set<String> paths = new LinkedHashSet<>();
        for (int i = 1 + random.nextInt(4); i > 0; i--) {
            paths.add(PATHS.get(random.nextInt(PATHS.size())));
        }
        for (String path : paths) {
            String value = ":v" + values.size();
            switch (random.nextInt(8)) {
                case 0 -> sections.computeIfAbsent("REMOVE", ignored -> new ArrayList<>()).add(path);
                case 1 -> {
                    values.set(value, "s".equals(path) ? set(random) : number(random));
                    sections.computeIfAbsent("ADD", ignored -> new ArrayList<>()).add(path + " " + value);
                }
                case 2 -> {
                    values.set(value, set(random));
                    sections.computeIfAbsent("DELETE", ignored -> new ArrayList<>()).add("s " + value);
                }
                case 3 -> sections.computeIfAbsent("SET", ignored -> new ArrayList<>()).add(path + " = m");
                case 4 -> {
                    values.set(value, list(random, 0));
                    sections.computeIfAbsent("SET", ignored -> new ArrayList<>())
                            .add("l = list_append(l, " + value + ")");
                }
                case 5 -> {
                    values.set(value, number(random));
                    sections.computeIfAbsent("SET", ignored -> new ArrayList<>())
                            .add(path + " = if_not_exists(n, " + value + ") + " + value);
                }
                default -> {
                    values.set(value, "g".equals(path) ? text(random) : "n".equals(path) ? number(random)
                            : value(random, 0));
                    sections.computeIfAbsent("SET", ignored -> new ArrayList<>()).add(path + " = " + value);
                }
            }
        }
        List<String> expression = new ArrayList<>();
        sections.forEach((section, changes) -> expression.add(section + " " + String.join(", ", changes)));
        request.put("UpdateExpression", String.join(" ", expression));
        if (!values.isEmpty()) {
            request.set("ExpressionAttributeValues", values);
        }
        if (alone) {
            request.put("ReturnValues", List.of("NONE", "ALL_OLD", "ALL_NEW", "UPDATED_OLD", "UPDATED_NEW")
                    .get(random.nextInt(5)));
        }
        return request.toString();
    }

    /** The older form of an update, which changes whole attributes. */
    private static String legacyUpdate(Random random) {
        ObjectNode request = request(random).put("ReturnValues", random.nextBoolean() ? "ALL_NEW" : "UPDATED_OLD");
        request.set("Key", MAPPER.readTree(key(random)));
        ObjectNode updates = request.putObject("AttributeUpdates");
        for (int i = 1 + random.nextInt(3); i > 0; i--) {
            String name = List.of("a", "g", "n", "s", "l", "fresh").get(random.nextInt(6));
            String action = List.of("PUT", "ADD", "DELETE").get(random.nextInt(3));
            ObjectNode update = updates.putObject(name).put("Action", action);
            if (!"DELETE".equals(action) || "s".equals(name)) {
                update.set("Value", switch (name) {
                    case "g" -> text(random);
                    case "s" -> set(random);
                    case "l" -> list(random, 0);
                    default -> number(random);
                });
            }
        }
        return request.toString();
    }

    private static String transaction(Random random) {
        ObjectNode request = MAPPER.createObjectNode().put("ReturnConsumedCapacity", "INDEXES");
        ObjectNode put = (ObjectNode) MAPPER.readTree(put(random));
        ObjectNode update = (ObjectNode) MAPPER.readTree(update(random, false));
        put.remove(List.of("ReturnValues", "ReturnConsumedCapacity"));
        update.remove("ReturnConsumedCapacity");
        request.putArray("TransactItems").addAll(List.of(MAPPER.createObjectNode().set("Put", put),
                MAPPER.createObjectNode().set("Update", update)));
        return request.toString();
    }

    private static String query(Random random) {
        ObjectNode request = request(random).put("ScanIndexForward", random.nextBoolean());
        ObjectNode values = request.putObject("ExpressionAttributeValues");
        if (random.nextBoolean()) {
            request.put("KeyConditionExpression", "pk = :k");
            values.putObject(":k").put("S", "p" + random.nextInt(3));
        } else {
            request.put("IndexName", random.nextBoolean() ? "All" : "Some").put("KeyConditionExpression", "g = :k");
            values.set(":k", text(random));
        }
        if (random.nextBoolean()) {
            request.put("FilterExpression", "attribute_exists(m.x) OR a = :a OR size(m) > :two");
            values.set(":a", value(random, 0));
            values.putObject(":two").put("N", "2");
        }
        return (request.has("IndexName") ? request : project(request, random)).toString();
    }

    private static ObjectNode project(ObjectNode request, Random random) {
        if (random.nextBoolean()) {
            return request;
        }
        Set<String> tops = new LinkedHashSet<>();
        for (int i = 1 + random.nextInt(6); i > 0; i--) {
            tops.add(List.of("pk", "a", "b", "g", "n", "s", "m.x", "l[0]", "nope").get(random.nextInt(9)));
        }
        return request.put("ProjectionExpression", String.join(", ", tops));
    }

    private static ObjectNode request(Random random) {
        return MAPPER.createObjectNode().put("TableName", "Things")
                .put("ReturnConsumedCapacity", random.nextBoolean() ? "INDEXES" : "NONE");
    }

    private static JsonNode value(Random random, int depth) {
        return switch (random.nextInt(depth < 3 ? 8 : 5)) {
            case 0, 1 -> text(random);
            case 2 -> number(random);
            case 3 -> set(random);
            case 4 -> random.nextBoolean() ? MAPPER.createObjectNode().put("BOOL", random.nextBoolean())
                    : MAPPER.createObjectNode().put("NULL", true);
            case 5 -> list(random, depth + 1);
            default -> map(random, depth + 1);
        };
    }

    private static ObjectNode text(Random random) {
        return MAPPER.createObjectNode().put("S", TEXTS.get(random.nextInt(TEXTS.size())));
    }

    private static ObjectNode number(Random random) {
        return MAPPER.createObjectNode().put("N", List.of("1", "2.50", "-0", "1e3", "007", "12").get(random.nextInt(6)));
    }

    private static ObjectNode set(Random random) {
        ObjectNode set = MAPPER.createObjectNode();
        if (random.nextInt(3) == 0) {
            set.putArray("NS").add("2.0").add(String.valueOf(3 + random.nextInt(3)));
        } else {
            set.putArray("SS").add("t").add(TEXTS.get(random.nextInt(TEXTS.size())));
        }
        return set;
    }

    private static ObjectNode map(Random random, int depth) {
        ObjectNode map = MAPPER.createObjectNode();
        ObjectNode members = map.putObject("M");
        for (String name : List.of("y", "x", "z")) {
            if (random.nextInt(3) != 0) {
                members.set(name, value(random, depth + 1));
            }
        }
        return map;
    }

    private static ObjectNode list(Random random, int depth) {
        ObjectNode list = MAPPER.createObjectNode();
        List<JsonNode> elements = new ArrayList<>();
        for (int i = random.nextInt(4); i > 0; i--) {
            elements.add(value(random, depth + 1));
        }
        list.putArray("L").addAll(elements);
        return list;
    }
}

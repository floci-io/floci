package io.floci.aws.services.athena;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.athena.AthenaCreateTableAs.Format;
import io.floci.aws.services.floci.duck.FlociDuckClient;
import io.floci.aws.services.floci.duck.FlociDuckSetup;
import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.glue.GlueTableResolver;
import io.floci.aws.services.glue.model.Column;
import io.floci.aws.services.glue.model.StorageDescriptor;
import io.floci.aws.services.glue.model.Table;
import io.floci.aws.services.s3.S3Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Runs a {@link AthenaCreateTableAs}: the query engine writes the query's rows under the table's location, and the
 * table and its partitions are then created in the Glue Data Catalog. As on Athena, the location must hold no data
 * before, and what a failed statement wrote stays there.
 */
final class AthenaCreateTableAsExecutor {

    /** The most partitions Athena writes in one statement. */
    private static final int MAX_PARTITIONS = 100;
    /** A name as DuckDB gives the repeat of another. */
    private static final Pattern NUMBERED_NAME = Pattern.compile("(.+)[_:]\\d+", Pattern.DOTALL);
    private static final String JSON_SERDE = "org.apache.hive.hcatalog.data.JsonSerDe";

    private final GlueService glueService;
    private final S3Service s3Service;
    private final FlociDuckClient duckClient;
    private final AthenaHiveDdlExecutor hiveDdlExecutor;

    AthenaCreateTableAsExecutor(GlueService glueService, S3Service s3Service, FlociDuckClient duckClient,
                                AthenaHiveDdlExecutor hiveDdlExecutor) {
        this.glueService = glueService;
        this.s3Service = s3Service;
        this.duckClient = duckClient;
        this.hiveDdlExecutor = hiveDdlExecutor;
    }

    /**
     * Where a statement runs.
     *
     * @param resultLocation   the object the query's result is reported at, beside which a table without a location
     *                         of its own is placed
     * @param locationEnforced whether the work group decides where results go, which refuses a location
     * @param duckDbSql        whether the query is DuckDB SQL, as in a DuckDB work group, which runs as written
     * @param requireWrite     fails when the caller may not write the object of a bucket and key it is given;
     *                         null when the caller needs no permission
     */
    record Target(String queryId, String contextDatabase, String resultLocation, boolean locationEnforced,
                  boolean duckDbSql, BiConsumer<String, String> requireWrite) {
    }

    /**
     * Whether the statement leaves an existing table as it is ({@code IF NOT EXISTS}), which Athena decides without
     * looking at the query.
     */
    boolean keepsExisting(AthenaCreateTableAs create, String contextDatabase) {
        return create.ifNotExists() && exists(database(create, contextDatabase), create.table());
    }

    private static String database(AthenaCreateTableAs create, String contextDatabase) {
        return create.database() != null ? create.database() : contextDatabase;
    }

    void execute(AthenaCreateTableAs create, Target target, FlociDuckSetup setup, String accountId) {
        String database = database(create, target.contextDatabase());
        if (create.properties().location() != null && target.locationEnforced()) {
            throw AthenaCreateTableAs.invalid("The Create Table As Select query failed because it was submitted with "
                    + "an 'external_location' property to an Athena Workgroup that enforces a centralized output "
                    + "location for all queries. Please remove the 'external_location' property and resubmit "
                    + "the query.");
        }
        if (exists(database, create.table())) {
            throw alreadyExists(database, create.table());
        }

        AthenaColumnNames.Named named = target.duckDbSql()
                ? new AthenaColumnNames.Named(create.query(), null) : AthenaColumnNames.marked(create.query());
        String query = target.duckDbSql() ? named.sql() : TrinoSqlCompatibility.translate(named.sql());
        List<Column> columns = columns(query, named.placeholder(), setup, accountId);
        int dataColumns = dataColumns(columns, create.properties().partitionedBy());
        requireWritable(create.properties().format(), columns.subList(0, dataColumns));

        String location = location(create, target);
        requireEmpty(location, database, create.table());
        if (create.data()) {
            write(create.properties(), select(query, columns), columns, location, target, setup, accountId);
        }
        Table table = table(create, columns, dataColumns, location);
        try {
            glueService.createTable(database, table);
        } catch (AwsException e) {
            // Another statement can create the table while this one writes.
            throw "AlreadyExistsException".equals(e.getErrorCode()) ? alreadyExists(database, create.table()) : e;
        }
        if (create.data() && dataColumns < columns.size()) {
            // The engine wrote each partition to a key=value folder, which is what a repair registers.
            try {
                hiveDdlExecutor.execute(new AthenaHiveDdl.RepairTable(
                        new AthenaHiveDdl.TableRef(database, create.table())), database);
            } catch (RuntimeException e) {
                glueService.deleteCreatedTable(database, table);
                throw e;
            }
        }
    }

    private boolean exists(String database, String table) {
        try {
            glueService.getDatabase(database);
        } catch (AwsException e) {
            if (!"EntityNotFoundException".equals(e.getErrorCode())) {
                throw e;
            }
            throw AthenaCreateTableAs.invalid("SCHEMA_NOT_FOUND: Schema '" + database + "' does not exist");
        }
        try {
            glueService.getTable(database, table);
            return true;
        } catch (AwsException e) {
            if (!"EntityNotFoundException".equals(e.getErrorCode())) {
                throw e;
            }
            return false;
        }
    }

    private static AwsException alreadyExists(String database, String table) {
        return AthenaCreateTableAs.invalid("TABLE_ALREADY_EXISTS: Destination table 'awsdatacatalog." + database + "."
                + table + "' already exists");
    }

    /** The query's columns, named and typed as the table declares them; each needs a name, as on Athena. */
    private List<Column> columns(String query, String placeholder, FlociDuckSetup setup, String accountId) {
        List<Column> columns = new ArrayList<>();
        for (Map<String, Object> described : duckClient.queryWithViews("DESCRIBE " + query, setup, accountId)) {
            String name = String.valueOf(described.get("column_name"));
            if (AthenaColumnNames.isUnnamed(name, placeholder)) {
                throw AthenaCreateTableAs.invalid("MISSING_COLUMN_NAME: Column name not specified at position "
                        + (columns.size() + 1));
            }
            Column column = new Column();
            column.setName(name.toLowerCase(Locale.ROOT));
            column.setType(AthenaHiveTypes.of(String.valueOf(described.get("column_type"))));
            columns.add(column);
        }
        requireDistinct(columns, query, setup, accountId);
        return columns;
    }

    /**
     * Fails when two columns share a name, whatever its case, as on Athena. DuckDB describes a repeated {@code a} as
     * {@code a_1}, which can also be a column's own name, so a query with such a pair is put to a set operation by
     * name, which DuckDB refuses for repeated names.
     */
    private void requireDistinct(List<Column> columns, String query, FlociDuckSetup setup, String accountId) {
        Set<String> names = new HashSet<>();
        boolean numbered = false;
        for (Column column : columns) {
            if (!names.add(column.getName())) {
                throw duplicate("'" + column.getName() + "' ");
            }
        }
        for (String name : names) {
            Matcher repeat = NUMBERED_NAME.matcher(name);
            numbered |= repeat.matches() && names.contains(repeat.group(1));
        }
        if (!numbered) {
            return;
        }
        try {
            duckClient.queryWithViews("DESCRIBE (" + query + "\n) UNION ALL BY NAME (SELECT 1 AS floci_other)", setup,
                    accountId);
        } catch (RuntimeException e) {
            if (e.getMessage() == null || !e.getMessage().contains("duplicate names")) {
                throw e;
            }
            throw duplicate("");
        }
    }

    private static AwsException duplicate(String name) {
        return AthenaCreateTableAs.invalid("DUPLICATE_COLUMN_NAME: Column name " + name + "specified more than once");
    }

    /** How many of the columns are data, the rest being the partition keys, which come last and in order. */
    private static int dataColumns(List<Column> columns, List<String> partitionedBy) {
        List<String> names = columns.stream().map(Column::getName).toList();
        List<String> missing = partitionedBy.stream().filter(key -> !names.contains(key)).toList();
        if (!missing.isEmpty()) {
            throw AthenaCreateTableAs.invalid("INVALID_TABLE_PROPERTY: Partition columns " + missing
                    + " not present in schema");
        }
        int data = columns.size() - partitionedBy.size();
        if (data == 0) {
            throw AthenaCreateTableAs.invalid("INVALID_TABLE_PROPERTY: Table contains only partition columns");
        }
        if (data < 0 || !names.subList(data, names.size()).equals(partitionedBy)) {
            throw AthenaCreateTableAs.invalid("HIVE_COLUMN_ORDER_MISMATCH: Partition keys must be the last columns in "
                    + "the table and in the same order as the table properties: " + partitionedBy);
        }
        return data;
    }

    /** DuckDB's text and JSON forms of these values are not the ones the table's SerDe reads. */
    private static void requireWritable(Format format, List<Column> columns) {
        if (format == Format.PARQUET) {
            return;
        }
        for (Column column : columns) {
            String type = column.getType();
            if (type.contains("binary") || format == Format.TEXTFILE && type.endsWith(">")) {
                throw AthenaCreateTableAs.invalid("CREATE TABLE AS with format " + format + " does not support column "
                        + column.getName() + " of type " + type + " yet; use PARQUET");
            }
        }
    }

    /** The table's location, ending in a slash: its own, or a folder of the query's beside its result. */
    static String location(AthenaCreateTableAs create, Target target) {
        String location = create.properties().location();
        if (location == null) {
            String result = target.resultLocation();
            location = result.substring(0, result.lastIndexOf('/') + 1) + "tables/" + target.queryId();
        }
        return location.endsWith("/") ? location : location + "/";
    }

    /** Fails when the location holds an object, a folder marker aside. */
    private void requireEmpty(String location, String database, String table) {
        TableLocation at = TableLocation.of(location);
        if (s3Service.listObjects(at.bucket(), at.prefix(), null, Integer.MAX_VALUE).stream()
                .anyMatch(object -> !object.getKey().endsWith("/"))) {
            throw AthenaCreateTableAs.invalid("HIVE_PATH_ALREADY_EXISTS: Target directory for table '" + database + "."
                    + table + "' already exists: " + location + ". You may need to manually clean the data at "
                    + "location '" + location + "' before retrying. Athena will not delete data in your account.");
        }
    }

    private void write(AthenaCreateTableAs.Properties properties, String rows, List<Column> columns, String location,
                       Target target, FlociDuckSetup setup, String accountId) {
        String queryId = target.queryId();
        String file = queryId + "." + extension(properties);
        TableLocation at = TableLocation.of(location);
        String written = rows;
        List<String> files = List.of(file);
        if (!properties.partitionedBy().isEmpty()) {
            List<String> folders = partitionFolders(rows, properties.partitionedBy(), setup, accountId);
            files = folders.stream().map(folder -> folder + "/" + queryId + "_0." + extension(properties)).toList();
            if (target.requireWrite() != null) {
                written = onlyIn(folders, rows, properties.partitionedBy());
            }
        }
        if (target.requireWrite() != null) {
            files.forEach(name -> target.requireWrite().accept(at.bucket(), at.prefix() + name));
        }
        String copy = copy(written, properties, columns, location, queryId, file);
        long count = Long.parseLong(String.valueOf(duckClient.queryWithViews(copy, setup, accountId,
                FlociDuckClient.COPY_STATEMENT).getFirst().get("Count")));
        if (count == 0 && properties.partitionedBy().isEmpty()) {
            // Without its file the table reads as empty; an empty JSON file has no columns to read.
            s3Service.deleteObject(at.bucket(), at.prefix() + file);
        }
    }

    /** The {@code key=value/...} folders the engine writes the rows to, no more than Athena writes in a statement. */
    private List<String> partitionFolders(String rows, List<String> partitionedBy, FlociDuckSetup setup,
                                          String accountId) {
        List<String> folders = duckClient.queryWithViews("SELECT DISTINCT " + folder(partitionedBy)
                        + " AS folder FROM (" + rows + ") LIMIT " + (MAX_PARTITIONS + 1), setup, accountId).stream()
                .map(row -> String.valueOf(row.get("folder"))).toList();
        if (folders.size() > MAX_PARTITIONS) {
            throw AthenaCreateTableAs.invalid("HIVE_TOO_MANY_OPEN_PARTITIONS: Exceeded limit of " + MAX_PARTITIONS
                    + " open writers for partitions/buckets");
        }
        return folders;
    }

    /** The folder of a row's partition, as the engine names it. */
    private static String folder(List<String> partitionedBy) {
        return partitionedBy.stream()
                .map(key -> FlociDuckClient.literal(key + "=") + " || coalesce(url_encode(CAST("
                        + GlueViewDdlBuilder.quote(key) + " AS VARCHAR)), '__HIVE_DEFAULT_PARTITION__')")
                .collect(Collectors.joining(" || '/' || "));
    }

    /**
     * {@code rows}, failing at one outside {@code folders}, those the caller may write: a query need not give the same
     * partitions each time it runs ({@code rand()}).
     */
    private static String onlyIn(List<String> folders, String rows, List<String> partitionedBy) {
        String allowed = folders.isEmpty() ? "NULL"
                : folders.stream().map(FlociDuckClient::literal).collect(Collectors.joining(", "));
        return "SELECT * FROM (" + rows + ") WHERE CASE WHEN " + folder(partitionedBy) + " IN (" + allowed
                + ") THEN true ELSE error('The query gave a partition whose write permission was not checked') END";
    }

    /** The query's rows, each column under the table's name and as the type the table reads it with. */
    private static String select(String query, List<Column> columns) {
        StringBuilder select = new StringBuilder("SELECT ");
        for (int i = 0; i < columns.size(); i++) {
            select.append(i == 0 ? "" : ", ").append("CAST(#").append(i + 1).append(" AS ")
                    .append(GlueTableResolver.columnType(columns.get(i).getType())).append(") AS ")
                    .append(GlueViewDdlBuilder.quote(columns.get(i).getName()));
        }
        // A line break ends a comment on the query's last line.
        return select.append(" FROM (").append(query).append("\n)").toString();
    }

    private static String copy(String rows, AthenaCreateTableAs.Properties properties, List<Column> columns,
                               String location, String queryId, String file) {
        List<String> options = new ArrayList<>();
        // A JSON line is written as text, since DuckDB does not partition its own JSON format.
        options.add(properties.format() == Format.PARQUET ? "FORMAT parquet"
                : "FORMAT csv, HEADER false, NULLSTR '\\N', QUOTE '', ESCAPE '', DELIMITER "
                        + FlociDuckClient.literal(properties.fieldDelimiter()));
        options.add("COMPRESSION " + (properties.compression().equals("NONE") ? "uncompressed"
                : properties.compression().toLowerCase(Locale.ROOT)));
        if (properties.compressionLevel() != null) {
            options.add("COMPRESSION_LEVEL " + properties.compressionLevel());
        }
        String path = location + file;
        if (!properties.partitionedBy().isEmpty()) {
            path = location.substring(0, location.length() - 1);
            options.add("PARTITION_BY (" + quoted(properties.partitionedBy()) + ")");
            options.add("FILENAME_PATTERN " + FlociDuckClient.literal(queryId + "_{i}"));
            options.add("FILE_EXTENSION " + FlociDuckClient.literal(extension(properties)));
            // The location holds folder markers at most, which DuckDB would take for data.
            options.add("OVERWRITE_OR_IGNORE");
        }
        String written = properties.format() == Format.JSON
                ? jsonLines(rows, properties.partitionedBy(), columns) : rows;
        return "COPY (" + written + ") TO " + FlociDuckClient.literal(path) + " (" + String.join(", ", options) + ")";
    }

    /** {@code rows} as one JSON object each, beside the partition keys, which a file does not hold. */
    private static String jsonLines(String rows, List<String> partitionedBy, List<Column> columns) {
        String fields = columns.subList(0, columns.size() - partitionedBy.size()).stream()
                .map(column -> FlociDuckClient.literal(column.getName()) + ": "
                        + GlueViewDdlBuilder.quote(column.getName()))
                .collect(Collectors.joining(", "));
        return "SELECT CAST(to_json({" + fields + "}) AS VARCHAR)" + (partitionedBy.isEmpty() ? "" : ", "
                + quoted(partitionedBy)) + " FROM (" + rows + ")";
    }

    /** The extension a reader tells a text file's compression by; Parquet records its own. */
    private static String extension(AthenaCreateTableAs.Properties properties) {
        if (properties.format() == Format.PARQUET) {
            return "parquet";
        }
        return (properties.format() == Format.JSON ? "json" : "txt") + switch (properties.compression()) {
            case "GZIP" -> ".gz";
            case "ZSTD" -> ".zst";
            default -> "";
        };
    }

    private static String quoted(List<String> names) {
        return names.stream().map(GlueViewDdlBuilder::quote).collect(Collectors.joining(", "));
    }

    private static Table table(AthenaCreateTableAs create, List<Column> columns, int dataColumns, String location) {
        AthenaHiveDdl.Format storage = AthenaHiveDdl.format(
                create.properties().format() == Format.PARQUET ? "PARQUET" : "TEXTFILE");
        StorageDescriptor.SerDeInfo serde = new StorageDescriptor.SerDeInfo();
        serde.setSerializationLibrary(create.properties().format() == Format.JSON ? JSON_SERDE : storage.serde());
        Map<String, String> serdeParameters = new HashMap<>();
        serdeParameters.put("serialization.format", "1");
        if (create.properties().format() == Format.TEXTFILE) {
            serdeParameters.put("field.delim", create.properties().fieldDelimiter());
            serdeParameters.put("serialization.format", create.properties().fieldDelimiter());
        }
        serde.setParameters(serdeParameters);
        StorageDescriptor descriptor = new StorageDescriptor();
        descriptor.setColumns(new ArrayList<>(columns.subList(0, dataColumns)));
        descriptor.setLocation(location);
        descriptor.setInputFormat(storage.inputFormat());
        descriptor.setOutputFormat(storage.outputFormat());
        descriptor.setSerdeInfo(serde);
        descriptor.setCompressed(false);
        descriptor.setNumberOfBuckets(-1);
        descriptor.setStoredAsSubDirectories(false);
        Table table = new Table();
        table.setName(create.table());
        table.setTableType("EXTERNAL_TABLE");
        table.setStorageDescriptor(descriptor);
        table.setPartitionKeys(new ArrayList<>(columns.subList(dataColumns, columns.size())));
        table.setParameters(new HashMap<>(Map.of("EXTERNAL", "TRUE")));
        return table;
    }
}

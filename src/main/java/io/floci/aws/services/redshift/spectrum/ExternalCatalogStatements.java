package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.core.common.RequestResources;
import io.floci.aws.core.common.SqlParameterParser;
import io.floci.aws.services.glue.GlueService;
import io.quarkus.runtime.annotations.RegisterForReflection;
import org.jboss.logging.Logger;

import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * What Redshift asks of an external schema's role in the AWS Glue Data Catalog to run a statement, as the Amazon
 * Redshift Database Developer Guide gives it: "If you use AWS Glue for your data catalog, you can apply fine-grained
 * access control to the AWS Glue Data Catalog with your IAM policy", followed by example queries, each with "the
 * minimum permissions required" for it. The examples are the generated request resources table's
 * ({@link RequestResources#roleStatementExamples}), which reads them from the page as vendored. Each example's
 * statements are read with Floci's own parser, and a statement of an example's form, the same kind of statement with
 * each clause the example's has, makes the requests the example's policy allows. The names the policy gives the
 * example's Glue database and table are the statement's: a table statement of an example is in the Glue database the
 * page's own {@code CREATE EXTERNAL SCHEMA} binds its schema to. An example statement Floci's parser does not read, or
 * whose database and table are not every name its policy gives, is of no statement's form, and a statement of no
 * example's form makes no request.
 *
 * <p>The statements {@link #glueNames} reads are registered for reflection, which reads their clauses in a native
 * image.
 */
@RegisterForReflection(targets = {ExternalStatement.CreateSchema.class, ExternalStatement.CreateTable.class,
        ExternalStatement.DropTable.class, ExternalStatement.AddPartitions.class})
final class ExternalCatalogStatements {

    private static final Logger LOG = Logger.getLogger(ExternalCatalogStatements.class);
    static final String SERVICE = "redshift";

    /** The Glue database and table a statement acts on, the table null for a statement on a database alone. */
    record GlueNames(String database, String table) {

        private Set<String> all() {
            Set<String> names = new LinkedHashSet<>();
            names.add(database);
            if (table != null) {
                names.add(table);
            }
            return names;
        }
    }

    private record Example(ExternalStatement statement, GlueNames names,
                           RequestResources.RoleStatementExample example) {
    }

    private final List<Example> examples;

    ExternalCatalogStatements(ExternalStatementParser parser) {
        this(parser, RequestResources.roleStatementExamples(SERVICE));
    }

    ExternalCatalogStatements(ExternalStatementParser parser, List<RequestResources.RoleStatementExample> given) {
        Map<RequestResources.RoleStatementExample, List<ExternalStatement>> parsed = new LinkedHashMap<>();
        Map<String, String> schemas = new HashMap<>();
        for (RequestResources.RoleStatementExample example : given) {
            List<ExternalStatement> statements = new ArrayList<>();
            for (String written : example.statements()) {
                for (String one : SqlParameterParser.splitStatements(written, SqlParameterParser.Options.REDSHIFT)) {
                    parsed(parser, one).ifPresent(statements::add);
                }
            }
            for (ExternalStatement statement : statements) {
                if (statement instanceof ExternalStatement.CreateSchema schema) {
                    schemas.put(schema.schemaName(), schema.glueDatabase());
                }
            }
            parsed.put(example, statements);
        }
        List<Example> found = new ArrayList<>();
        parsed.forEach((example, statements) -> {
            for (ExternalStatement statement : statements) {
                GlueNames names = glueNames(statement, schemas::get);
                if (names != null && names.all().containsAll(example.names())) {
                    found.add(new Example(statement, names, example));
                }
            }
        });
        this.examples = List.copyOf(found);
    }

    /**
     * The requests of each example {@code statement} is of the form of, its names those of {@code binding}'s Glue
     * database and of the table the statement names, in the partition, Region and account of the schema's catalog.
     */
    List<RequestResources.StatementRequest> requests(ExternalStatement statement, ExternalSchemaBinding binding,
                                                     String partition, String region) {
        GlueNames actual = glueNames(statement, schema -> binding.glueDatabase());
        if (actual == null) {
            return List.of();
        }
        List<RequestResources.StatementRequest> requests = new ArrayList<>();
        Set<Integer> read = new LinkedHashSet<>();
        for (Example example : examples) {
            if (!ofForm(statement, example.statement()) || !read.add(example.example().index())) {
                continue;
            }
            Map<String, String> names = new HashMap<>();
            names.put(example.names().database(), actual.database());
            if (example.names().table() != null && actual.table() != null) {
                names.put(example.names().table(), actual.table());
            }
            requests.addAll(RequestResources.roleStatementRequests(example.example(), names, partition, region,
                    binding.catalogAccountId()));
        }
        return List.copyOf(requests);
    }

    /**
     * The Glue database and table {@code statement} acts on, its schema's database as {@code databaseOfSchema} gives
     * it, each as Glue stores a name; null for a statement on no Glue database, or of a schema with none.
     */
    static GlueNames glueNames(ExternalStatement statement, Function<String, String> databaseOfSchema) {
        return switch (statement) {
            case ExternalStatement.CreateSchema schema ->
                    new GlueNames(GlueService.normalizeName(schema.glueDatabase()), null);
            case ExternalStatement.CreateTable table -> inSchema(databaseOfSchema, table.schemaName(),
                    table.tableName());
            case ExternalStatement.DropTable drop -> inSchema(databaseOfSchema, drop.schemaName(), drop.tableName());
            case ExternalStatement.AddPartitions partitions -> inSchema(databaseOfSchema, partitions.schemaName(),
                    partitions.tableName());
            default -> null;
        };
    }

    private static GlueNames inSchema(Function<String, String> databaseOfSchema, String schema, String table) {
        String database = schema == null ? null : databaseOfSchema.apply(schema);
        return database == null ? null : new GlueNames(GlueService.normalizeName(database),
                table == null ? null : GlueService.normalizeName(table));
    }

    /**
     * Whether {@code statement} is of the form of {@code example}: the same kind of statement, with each clause the
     * example's has, a clause being what the statement's parse marks true ({@code CREATE EXTERNAL DATABASE IF NOT
     * EXISTS}).
     */
    static boolean ofForm(ExternalStatement statement, ExternalStatement example) {
        if (statement.getClass() != example.getClass()) {
            return false;
        }
        for (RecordComponent component : example.getClass().getRecordComponents()) {
            if (component.getType() == boolean.class && clause(component, example) && !clause(component, statement)) {
                return false;
            }
        }
        return true;
    }

    private static boolean clause(RecordComponent component, ExternalStatement statement) {
        try {
            return (boolean) component.getAccessor().invoke(statement);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot read " + component.getName() + " of " + statement, e);
        }
    }

    private static Optional<ExternalStatement> parsed(ExternalStatementParser parser, String statement) {
        try {
            return parser.parse(statement);
        } catch (SpectrumSqlException e) {
            LOG.debugv("Floci does not read the guide''s example statement {0}: {1}", statement, e.getMessage());
            return Optional.empty();
        }
    }
}

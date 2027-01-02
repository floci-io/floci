package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.core.common.SqlParameterParser;
import jakarta.enterprise.context.ApplicationScoped;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@ApplicationScoped
public class ExternalStatementParser {
    private static final Pattern CREATE_SCHEMA = Pattern.compile("(?is)^\\s*CREATE\\s+EXTERNAL\\s+SCHEMA\\s+(IF\\s+NOT\\s+EXISTS\\s+)?(.+?)\\s+FROM\\s+DATA\\s+CATALOG\\s+DATABASE\\s+'((?:''|[^'])*)'(?:\\s+REGION\\s+'(?:''|[^'])*')?\\s+IAM_ROLE\\s+(.+?)(?:\\s+CATALOG_ROLE\\s+(.+?))?(\\s+CREATE\\s+EXTERNAL\\s+DATABASE\\s+IF\\s+NOT\\s+EXISTS)?(\\s+CATALOG_ID\\s+'(?:''|[^'])*')?\\s*;?\\s*$");
    private static final Pattern CREATE_KINESIS_SCHEMA = Pattern.compile("(?is)^\\s*CREATE\\s+EXTERNAL\\s+SCHEMA\\s+(IF\\s+NOT\\s+EXISTS\\s+)?(.+?)\\s+FROM\\s+KINESIS(?:\\s+REGION\\s+'((?:''|[^'])*)')?\\s+IAM_ROLE\\s+(.+?)\\s*;?\\s*$");
    private static final Pattern CREATE_EXTERNAL_TABLE = Pattern.compile("(?is)^\\s*CREATE\\s+EXTERNAL\\s+TABLE\\b.*");
    private static final Pattern CREATE_EXTERNAL = Pattern.compile("(?is)^\\s*CREATE\\s+EXTERNAL\\b.*");
    private static final Pattern SERDE_PROPERTIES = Pattern.compile("(?is)WITH\\s+SERDEPROPERTIES\\s*\\(");
    private static final String NAME = "(\"(?:\"\"|[^\"])+\"|[^.;,\\s\"()]+)";
    private static final Pattern CREATE_MSK_SCHEMA_HEAD = Pattern.compile(
            "(?is)^\\s*CREATE\\s+EXTERNAL\\s+SCHEMA\\s+(IF\\s+NOT\\s+EXISTS\\s+)?" + NAME + "\\s+FROM\\s+MSK\\b(.*?)\\s*;?\\s*$");
    private static final Pattern CREATE_FEDERATED_SCHEMA_HEAD = Pattern.compile(
            "(?is)^\\s*CREATE\\s+EXTERNAL\\s+SCHEMA\\s+(IF\\s+NOT\\s+EXISTS\\s+)?" + NAME
                    + "\\s+FROM\\s+(POSTGRES|MYSQL)\\b(.*?)\\s*;?\\s*$");
    private static final String DEFAULT_FEDERATED_SCHEMA = "public";
    private static final Pattern CREATE_FUNCTION_HEAD = Pattern.compile(
            "(?is)^\\s*CREATE\\s+(OR\\s+REPLACE\\s+)?EXTERNAL\\s+FUNCTION\\s+" + NAME + "(?:\\s*\\.\\s*" + NAME + ")?\\s*\\(");
    private static final Pattern DROP_FUNCTION = Pattern.compile(
            "(?is)^\\s*DROP\\s+FUNCTION\\s+(IF\\s+EXISTS\\s+)?" + NAME + "(?:\\s*\\.\\s*" + NAME + ")?\\s*\\((.*)\\)"
                    + "(?:\\s+(CASCADE|RESTRICT))?\\s*;?\\s*$");
    private static final Pattern CREATE_MODEL_HEAD = Pattern.compile(
            "(?is)^\\s*CREATE\\s+MODEL\\s+" + NAME + "(?:\\s*\\.\\s*" + NAME + ")?\\s+");
    private static final Pattern CREATE_MODEL_FUNCTION = Pattern.compile(
            "(?is)^FUNCTION\\s+" + NAME + "\\s*\\(");
    private static final Pattern CREATE_MODEL_FROM = Pattern.compile(
            "(?is)^FROM\\b");
    private static final Pattern DROP_MODEL = Pattern.compile(
            "(?is)^\\s*DROP\\s+MODEL\\s+(IF\\s+EXISTS\\s+)?" + NAME + "(?:\\s*\\.\\s*" + NAME + ")?\\s*;?\\s*$");
    private static final Pattern SHOW_MODEL_ALL = Pattern.compile(
            "(?is)^\\s*SHOW\\s+MODEL\\s+ALL\\s*;?\\s*$");
    private static final Pattern SHOW_MODEL_ONE = Pattern.compile(
            "(?is)^\\s*SHOW\\s+MODEL\\s+" + NAME + "(?:\\s*\\.\\s*" + NAME + ")?\\s*;?\\s*$");
    private static final Set<String> MODEL_CLAUSES = Set.of("SAGEMAKER", "IAM_ROLE", "SETTINGS");
    private static final Set<String> UNSUPPORTED_MODEL_CLAUSES = Set.of(
            "AUTO", "MODEL_TYPE", "PROBLEM_TYPE", "OBJECTIVE", "S3_BUCKET",
            "PREPROCESSORS", "HYPERPARAMETERS", "KMS_KEY_ID", "TARGET", "FROM");
    private static final Pattern CREATE_INTEGRATION_DATABASE = Pattern.compile(
            "(?is)^\\s*CREATE\\s+DATABASE\\s+" + NAME + "\\s+FROM\\s+INTEGRATION\\s+'((?:''|[^'])*)'"
                    + "(?:\\s+DATABASE\\s+('(?:''|[^'])*'|" + NAME + "))?"
                    + "(?:\\s+(?:SET|WITH|ACCEPTINVCHARS|QUERY_ALL_STATES|REFRESH_INTERVAL|TRUNCATECOLUMNS|HISTORY_MODE"
                    + "|AUTO_REMEDIATION|OWNER|CONNECTION|COLLATE|ISOLATION)\\b.*?)?\\s*;?\\s*$");
    private static final Pattern RENAME_DATABASE = Pattern.compile(
            "(?is)^\\s*ALTER\\s+DATABASE\\s+" + NAME + "\\s+RENAME\\s+TO\\s+" + NAME + "\\s*;?\\s*$");
    private static final Set<String> FUNCTION_CLAUSES = Set.of("VOLATILE", "STABLE", "IMMUTABLE", "LAMBDA",
            "IAM_ROLE", "RETRY_TIMEOUT", "MAX_BATCH_ROWS", "MAX_BATCH_SIZE");
    private static final long DEFAULT_RETRY_TIMEOUT_MILLIS = 20_000L;
    private static final long MAX_BATCH_SIZE_BYTES = 5L * 1024 * 1024;
    private static final Pattern CREATE_TABLE_HEAD = Pattern.compile("(?is)^\\s*CREATE\\s+EXTERNAL\\s+TABLE\\s+" + NAME + "\\s*\\.\\s*" + NAME + "\\s*\\(");
    private static final Pattern CREATE_VIEW = Pattern.compile("(?is)^\\s*CREATE\\s+MATERIALIZED\\s+VIEW\\s+" + NAME + "(?:\\s*\\.\\s*" + NAME + ")?\\s+(?:BACKUP\\s+(?:YES|NO)\\s+)?(?:AUTO\\s+REFRESH\\s+(YES|NO)\\s+)?AS\\s+((?:SELECT|WITH)\\b.*?)\\s*;?\\s*$");
    private static final Pattern REFRESH_VIEW = Pattern.compile("(?is)^\\s*REFRESH\\s+MATERIALIZED\\s+VIEW\\s+" + NAME + "(?:\\s*\\.\\s*" + NAME + ")?\\s*;?\\s*$");
    private static final Pattern DROP_VIEW = Pattern.compile("(?is)^\\s*DROP\\s+MATERIALIZED\\s+VIEW\\s+(IF\\s+EXISTS\\s+)?" + NAME + "(?:\\s*\\.\\s*" + NAME + ")?(?:\\s+(CASCADE|RESTRICT))?\\s*;?\\s*$");
    private static final Pattern DROP_TABLE = Pattern.compile("(?is)^\\s*DROP\\s+TABLE\\s+(IF\\s+EXISTS\\s+)?" + NAME + "\\.\\s*" + NAME + "(?:\\s+(CASCADE|RESTRICT))?\\s*;?\\s*$");
    private static final Pattern DROP_SCHEMA = Pattern.compile("(?is)^\\s*DROP\\s+SCHEMA\\s+(IF\\s+EXISTS\\s+)?" + NAME + "(?:\\s+(CASCADE|RESTRICT))?\\s*;?\\s*$");
    private static final Pattern TABLE_PROPERTIES = Pattern.compile("(?is)(?:TBLPROPERTIES|TABLE\\s+PROPERTIES)\\s*\\(");
    // partition_column=partition_value, the value quoted or not, as the guide's own "ADD PARTITION (part=0)" has it
    private static final Pattern PARTITION_VALUE =
            Pattern.compile("(?is)([^,=]+)=\\s*(?:'((?:''|[^'])*)'|([^,'\\s]+))\\s*(?:,|$)");
    private static final Pattern LOCATION_VALUE = Pattern.compile("(?is)LOCATION\\s+'((?:''|[^'])*)'");
    private static final Pattern SERDE_VALUE = Pattern.compile("(?is)SERDE\\s+'((?:''|[^'])*)'");
    private static final Pattern TERMINATED_BY_VALUE = Pattern.compile("(?is)TERMINATED BY\\s+'((?:''|[^'])*)'");
    private static final Pattern STORED_AS_VALUE = Pattern.compile("(?is)STORED AS\\s+([A-Za-z]+)");
    private static final Pattern QUOTED_LITERAL = Pattern.compile("'(?:''|[^'])*'");
    private static final Pattern QUOTED_PAIR = Pattern.compile("'((?:''|[^'])*)'\\s*=\\s*'((?:''|[^'])*)'");
    private static final Pattern PARTITION_HEAD = Pattern.compile("(?is)PARTITION\\s*\\(");
    private static final Pattern PARTITION_LOCATION = Pattern.compile("(?is)\\s*LOCATION\\s+'((?:''|[^'])*)'");
    private static final Pattern PARTITIONED_BY = Pattern.compile("(?is)PARTITIONED\\s+BY\\s*\\(");
    private static final Pattern ADD_PARTITIONS = Pattern.compile("(?is)^\\s*ALTER\\s+TABLE\\s+" + NAME + "\\.\\s*" + NAME + "\\s+ADD\\s+(IF\\s+NOT\\s+EXISTS\\s+)?(.+?)\\s*;?\\s*$");

    public Optional<ExternalStatement> parse(String sql) {
        if (sql == null) {
            return Optional.empty();
        }
        String text = stripLeadingComments(sql);
        Matcher schema = CREATE_SCHEMA.matcher(text);
        if (schema.matches()) {
            if (schema.group(7) != null) {
                // Floci reads the catalog of the account the role belongs to and has no support for naming another
                throw new SpectrumSqlException("0A000", "CATALOG_ID is not supported");
            }
            return Optional.of(new ExternalStatement.CreateSchema(identifier(schema.group(2)),
                    schema.group(3).replace("''", "'"), dataCatalogRole("IAM_ROLE", schema.group(4)),
                    schema.group(5) == null ? null : dataCatalogRole("CATALOG_ROLE", schema.group(5)),
                    schema.group(6) != null, schema.group(1) != null));
        }
        Matcher kinesis = CREATE_KINESIS_SCHEMA.matcher(text);
        if (kinesis.matches()) {
            String region = kinesis.group(3);
            return Optional.of(new ExternalStatement.CreateKinesisSchema(identifier(kinesis.group(2)),
                    region == null ? null : region.replace("''", "'"), roleArn(kinesis.group(4)),
                    kinesis.group(1) != null));
        }
        // comments are separators here; the view's query is stored and sent again on every refresh
        String viewText = withoutComments(text);
        Matcher msk = CREATE_MSK_SCHEMA_HEAD.matcher(viewText);
        if (msk.matches()) {
            return Optional.of(parseMskSchema(identifier(msk.group(2)), msk.group(1) != null, msk.group(3)));
        }
        Matcher federated = CREATE_FEDERATED_SCHEMA_HEAD.matcher(viewText);
        if (federated.matches()) {
            return Optional.of(parseFederatedSchema(identifier(federated.group(2)), federated.group(1) != null,
                    FederatedEngine.valueOf(federated.group(3).toUpperCase(Locale.ROOT)), federated.group(4)));
        }
        Matcher createFunction = CREATE_FUNCTION_HEAD.matcher(viewText);
        if (createFunction.find()) {
            return Optional.of(parseFunction(createFunction, viewText));
        }
        Matcher dropFunction = DROP_FUNCTION.matcher(viewText);
        if (dropFunction.matches()) {
            return parseDropFunction(dropFunction);
        }
        Matcher createModel = CREATE_MODEL_HEAD.matcher(viewText);
        if (createModel.find()) {
            return Optional.of(parseCreateModel(createModel, viewText));
        }
        Matcher dropModel = DROP_MODEL.matcher(viewText);
        if (dropModel.matches()) {
            return Optional.of(new ExternalStatement.DropModel(qualifier(dropModel.group(2), dropModel.group(3)),
                    objectName(dropModel.group(2), dropModel.group(3)), dropModel.group(1) != null));
        }
        if (SHOW_MODEL_ALL.matcher(viewText).matches()) {
            return Optional.of(new ExternalStatement.ShowModel(true, null, null));
        }
        Matcher showModel = SHOW_MODEL_ONE.matcher(viewText);
        if (showModel.matches()) {
            return Optional.of(new ExternalStatement.ShowModel(false,
                    qualifier(showModel.group(1), showModel.group(2)),
                    objectName(showModel.group(1), showModel.group(2))));
        }
        Matcher integrationDatabase = CREATE_INTEGRATION_DATABASE.matcher(viewText);
        if (integrationDatabase.matches()) {
            if (hasStatementSeparator(viewText.replaceFirst("[\\s;]+$", ""))) {
                throw new SpectrumSqlException("42601",
                        "CREATE DATABASE ... FROM INTEGRATION must be a single statement");
            }
            String source = integrationDatabase.group(3);
            return Optional.of(new ExternalStatement.CreateIntegrationDatabase(identifier(integrationDatabase.group(1)),
                    integrationDatabase.group(2).replace("''", "'"),
                    source == null ? null : source.startsWith("'") ? unquote(source) : identifier(source)));
        }
        Matcher renameDatabase = RENAME_DATABASE.matcher(viewText);
        if (renameDatabase.matches()) {
            return Optional.of(new ExternalStatement.RenameDatabase(identifier(renameDatabase.group(1)),
                    identifier(renameDatabase.group(2))));
        }
        Matcher createView = CREATE_VIEW.matcher(viewText);
        if (createView.matches()) {
            if (hasStatementSeparator(createView.group(4))) {
                throw new SpectrumSqlException("42601",
                        "A materialized view query must be a single statement");
            }
            return Optional.of(new ExternalStatement.CreateStreamingView(qualifier(createView.group(1), createView.group(2)),
                    objectName(createView.group(1), createView.group(2)), "YES".equalsIgnoreCase(createView.group(3)),
                    createView.group(4).replaceFirst("[\\s;]+$", "")));
        }
        Matcher refreshView = REFRESH_VIEW.matcher(viewText);
        if (refreshView.matches()) {
            return Optional.of(new ExternalStatement.RefreshView(qualifier(refreshView.group(1), refreshView.group(2)),
                    objectName(refreshView.group(1), refreshView.group(2))));
        }
        Matcher dropView = DROP_VIEW.matcher(viewText);
        if (dropView.matches()) {
            return Optional.of(new ExternalStatement.DropView(qualifier(dropView.group(2), dropView.group(3)),
                    objectName(dropView.group(2), dropView.group(3)), dropView.group(1) != null,
                    "CASCADE".equalsIgnoreCase(dropView.group(4))));
        }
        if (CREATE_EXTERNAL_TABLE.matcher(text).matches()) {
            return Optional.of(parseTable(text));
        }
        if (CREATE_EXTERNAL.matcher(text).matches()) {
            throw new SpectrumSqlException("0A000", "unsupported CREATE EXTERNAL statement");
        }
        Matcher dropTable = DROP_TABLE.matcher(text);
        if (dropTable.matches()) {
            return Optional.of(new ExternalStatement.DropTable(identifier(dropTable.group(2)), identifier(dropTable.group(3)),
                    dropTable.group(1) != null, "CASCADE".equalsIgnoreCase(dropTable.group(4))));
        }
        Matcher dropSchema = DROP_SCHEMA.matcher(text);
        if (dropSchema.matches()) {
            return Optional.of(new ExternalStatement.DropSchema(identifier(dropSchema.group(2)),
                    dropSchema.group(1) != null, "CASCADE".equalsIgnoreCase(dropSchema.group(3))));
        }
        Matcher addPartitions = ADD_PARTITIONS.matcher(text);
        if (addPartitions.matches()) {
            List<ExternalStatement.PartitionSpec> partitions = parsePartitions(addPartitions.group(4));
            return partitions.isEmpty() ? Optional.empty() : Optional.of(new ExternalStatement.AddPartitions(
                    identifier(addPartitions.group(1)), identifier(addPartitions.group(2)),
                    addPartitions.group(3) != null, partitions));
        }
        return Optional.empty();
    }

    private ExternalStatement.CreateTable parseTable(String text) {
        Matcher matcher = CREATE_TABLE_HEAD.matcher(text);
        if (!matcher.find()) {
            throw new SpectrumSqlException("0A000", "malformed CREATE EXTERNAL TABLE");
        }
        int open = matcher.end() - 1;
        int close = matchingParen(text, open);
        if (close < 0) {
            throw new SpectrumSqlException("0A000", "malformed CREATE EXTERNAL TABLE column list");
        }
        String tail = text.substring(close + 1);
        List<ExternalStatement.ColumnDefinition> columns = columns(text.substring(open + 1, close));
        List<ExternalStatement.ColumnDefinition> partitions = List.of();
        Matcher partition = PARTITIONED_BY.matcher(tail);
        if (partition.find()) {
            // Partition columns may have types such as decimal(10,2), so match nested parentheses.
            int partitionOpen = partition.end() - 1;
            int partitionClose = matchingParen(tail, partitionOpen);
            if (partitionClose < 0) {
                throw new SpectrumSqlException("0A000", "malformed CREATE EXTERNAL TABLE partition list");
            }
            partitions = columns(tail.substring(partitionOpen + 1, partitionClose));
        }
        String location = value(tail, LOCATION_VALUE);
        if (location == null || !location.startsWith("s3://")) {
            throw new SpectrumSqlException("22023", "external table location must be an s3:// URI");
        }
        String serde = value(tail, SERDE_VALUE);
        String delimiter = value(tail, TERMINATED_BY_VALUE);
        String stored = keywordValue(tail, STORED_AS_VALUE);
        if (stored == null) {
            throw new SpectrumSqlException("0A000", "external table requires a STORED AS clause");
        }
        if (!(stored.equalsIgnoreCase("PARQUET") || stored.equalsIgnoreCase("TEXTFILE"))) {
            throw new SpectrumSqlException("0A000", "unsupported external table format: " + stored);
        }
        ExternalStatement.TableFormat format = stored.equalsIgnoreCase("PARQUET")
                ? ExternalStatement.TableFormat.PARQUET
                : serde != null && serde.toLowerCase(Locale.ROOT).contains("json")
                ? ExternalStatement.TableFormat.JSON : ExternalStatement.TableFormat.TEXTFILE;
        Map<String, String> properties = properties(tail);
        return new ExternalStatement.CreateTable(identifier(matcher.group(1)), identifier(matcher.group(2)), columns, partitions,
                format, location, delimiter, serde, properties, serdeProperties(tail));
    }

    /** The SQL with each comment outside a quoted string or identifier replaced by a space. */
    static String withoutComments(String sql) {
        return SqlParameterParser.stripComments(sql, SqlParameterParser.Options.REDSHIFT);
    }

    /** True when a statement follows a {@code ;} that sits outside a quoted string or identifier. */
    static boolean hasStatementSeparator(String sql) {
        return SqlParameterParser.isMultiStatement(sql, SqlParameterParser.Options.REDSHIFT);
    }

    /** The schema of {@code first.second}, null for a bare name. */
    private static String qualifier(String first, String second) {
        return second == null ? null : identifier(first);
    }

    private static String objectName(String first, String second) {
        return identifier(second == null ? first : second);
    }

    /** The role a schema over the Data Catalog names in {@code keyword}, which may also be a federated session. */
    private static String dataCatalogRole(String keyword, String clause) {
        String role = roleArn(keyword, clause);
        if (role.equalsIgnoreCase("SESSION")) {
            throw new SpectrumSqlException("0A000", keyword + " 'SESSION' is not supported");
        }
        return role;
    }

    private static String roleArn(String clause) {
        return roleArn("IAM_ROLE", clause);
    }

    private static String roleArn(String keyword, String clause) {
        String role = clause.trim();
        if (role.equalsIgnoreCase("default")) {
            throw new SpectrumSqlException("0A000", keyword + " DEFAULT is not supported");
        }
        if (!QUOTED_LITERAL.matcher(role).matches()) {
            throw new SpectrumSqlException("42601", keyword + " must be a single quoted role ARN");
        }
        String arn = unquote(role);
        if (arn.isBlank()) {
            throw new SpectrumSqlException("42601", keyword + " must be a single quoted role ARN");
        }
        return arn;
    }

    private static ExternalStatement.CreateMskSchema parseMskSchema(String schemaName, boolean ifNotExists,
                                                                    String tail) {
        String iamRoleArn = null;
        String authentication = null;
        String clusterArn = null;
        int pos = 0;
        int length = tail.length();
        while (true) {
            pos = skipWhitespace(tail, pos);
            if (pos >= length) {
                break;
            }
            int keyEnd = readKeywordEnd(tail, pos);
            String keyword = tail.substring(pos, keyEnd).toUpperCase(Locale.ROOT);
            pos = skipWhitespace(tail, keyEnd);
            switch (keyword) {
                case "IAM_ROLE" -> {
                    if (iamRoleArn != null) {
                        throw new SpectrumSqlException("42601", "Duplicate IAM_ROLE clause");
                    }
                    TokenSlice slice = readValueToken(tail, pos, "IAM_ROLE");
                    pos = slice.end();
                    iamRoleArn = roleArn(slice.text());
                }
                case "AUTHENTICATION" -> {
                    if (authentication != null) {
                        throw new SpectrumSqlException("42601", "Duplicate AUTHENTICATION clause");
                    }
                    TokenSlice slice = readValueToken(tail, pos, "AUTHENTICATION");
                    pos = slice.end();
                    String mode = slice.text().trim();
                    if (mode.equalsIgnoreCase("iam")) {
                        authentication = "IAM";
                    } else if (mode.equalsIgnoreCase("none")) {
                        authentication = "NONE";
                    } else if (mode.equalsIgnoreCase("mtls")) {
                        throw new SpectrumSqlException("0A000", "AUTHENTICATION mtls is not supported");
                    } else {
                        throw new SpectrumSqlException("42601", "AUTHENTICATION must be iam, none, or mtls");
                    }
                }
                case "CLUSTER_ARN" -> {
                    if (clusterArn != null) {
                        throw new SpectrumSqlException("42601", "Duplicate CLUSTER_ARN clause");
                    }
                    TokenSlice slice = readValueToken(tail, pos, "CLUSTER_ARN");
                    pos = slice.end();
                    clusterArn = requireQuotedLiteral(slice.text(), "CLUSTER_ARN must be a single quoted cluster ARN");
                }
                case "URI", "AUTHENTICATION_ARN", "SECRET_ARN" ->
                        throw new SpectrumSqlException("0A000", keyword + " is not supported for MSK external schemas");
                default -> throw new SpectrumSqlException("42601",
                        "Unexpected clause in CREATE EXTERNAL SCHEMA FROM MSK: " + keyword);
            }
        }
        if (authentication == null) {
            throw new SpectrumSqlException("42601", "CREATE EXTERNAL SCHEMA FROM MSK requires AUTHENTICATION");
        }
        // "If you use AUTHENTICATION NONE to connect to a Amazon MSK source, no IAM role is required"
        if (iamRoleArn == null && "IAM".equals(authentication)) {
            throw new SpectrumSqlException("42601",
                    "CREATE EXTERNAL SCHEMA FROM MSK with AUTHENTICATION iam requires IAM_ROLE");
        }
        if (clusterArn == null) {
            throw new SpectrumSqlException("42601", "CREATE EXTERNAL SCHEMA FROM MSK requires CLUSTER_ARN");
        }
        return new ExternalStatement.CreateMskSchema(schemaName, iamRoleArn, authentication,
                clusterArn, ifNotExists);
    }

    private static ExternalStatement.CreateFederatedSchema parseFederatedSchema(String schemaName, boolean ifNotExists,
                                                                                FederatedEngine engine, String tail) {
        String source = "CREATE EXTERNAL SCHEMA FROM " + engine.name();
        String database = null;
        String federatedSchema = null;
        String uri = null;
        Integer port = null;
        String iamRoleArn = null;
        String secretArn = null;
        int pos = 0;
        int length = tail.length();
        while (true) {
            pos = skipWhitespace(tail, pos);
            if (pos >= length) {
                break;
            }
            int keyEnd = readKeywordEnd(tail, pos);
            String keyword = tail.substring(pos, keyEnd).toUpperCase(Locale.ROOT);
            pos = skipWhitespace(tail, keyEnd);
            switch (keyword) {
                case "DATABASE" -> {
                    requireFirst(database, keyword);
                    TokenSlice slice = readValueToken(tail, pos, keyword);
                    pos = slice.end();
                    database = requireQuotedLiteral(slice.text(), "DATABASE must be a single quoted database name");
                }
                case "SCHEMA" -> {
                    if (engine == FederatedEngine.MYSQL) {
                        throw new SpectrumSqlException("42601", "SCHEMA cannot be specified for a MySQL federated schema");
                    }
                    requireFirst(federatedSchema, keyword);
                    TokenSlice slice = readValueToken(tail, pos, keyword);
                    pos = slice.end();
                    federatedSchema = requireQuotedLiteral(slice.text(), "SCHEMA must be a single quoted schema name");
                }
                case "URI" -> {
                    requireFirst(uri, keyword);
                    TokenSlice slice = readValueToken(tail, pos, keyword);
                    pos = slice.end();
                    uri = requireQuotedLiteral(slice.text(), "URI must be a single quoted hostname");
                }
                case "PORT" -> {
                    requireFirst(port, keyword);
                    TokenSlice slice = readValueToken(tail, pos, keyword);
                    pos = slice.end();
                    port = portNumber(slice.text());
                }
                case "IAM_ROLE" -> {
                    requireFirst(iamRoleArn, keyword);
                    TokenSlice slice = readValueToken(tail, pos, keyword);
                    pos = slice.end();
                    iamRoleArn = roleArn(slice.text());
                }
                case "SECRET_ARN" -> {
                    requireFirst(secretArn, keyword);
                    TokenSlice slice = readValueToken(tail, pos, keyword);
                    pos = slice.end();
                    secretArn = secretArn(slice.text());
                }
                default -> throw new SpectrumSqlException("42601", "Unexpected clause in " + source + ": " + keyword);
            }
        }
        if (database == null) {
            throw new SpectrumSqlException("42601", source + " requires DATABASE");
        }
        if (uri == null) {
            throw new SpectrumSqlException("42601", source + " requires URI");
        }
        if (iamRoleArn == null) {
            throw new SpectrumSqlException("42601", source + " requires IAM_ROLE");
        }
        if (secretArn == null) {
            throw new SpectrumSqlException("42601", source + " requires SECRET_ARN");
        }
        if (engine == FederatedEngine.POSTGRES && federatedSchema == null) {
            federatedSchema = DEFAULT_FEDERATED_SCHEMA;
        }
        return new ExternalStatement.CreateFederatedSchema(schemaName, engine, database, federatedSchema, uri,
                port == null ? engine.defaultPort() : port, iamRoleArn, secretArn, ifNotExists);
    }

    private static String secretArn(String token) {
        String arn = requireQuotedLiteral(token, "SECRET_ARN must be a single quoted secret ARN");
        if (!FederatedSchemaBinding.isSecretArn(arn)) {
            throw new SpectrumSqlException("42601", "SECRET_ARN must be the ARN of a Secrets Manager secret");
        }
        return arn;
    }

    private static void requireFirst(Object current, String clause) {
        if (current != null) {
            throw new SpectrumSqlException("42601", "Duplicate " + clause + " clause");
        }
    }

    private static int portNumber(String token) {
        String text = token.trim();
        if (!text.matches("\\d{1,5}")) {
            throw new SpectrumSqlException("42601", "PORT must be a port number");
        }
        int port = Integer.parseInt(text);
        if (port < 1 || port > 65535) {
            throw new SpectrumSqlException("42601", "PORT must be between 1 and 65535");
        }
        return port;
    }

    private static ExternalStatement.CreateFunction parseFunction(Matcher head, String text) {
        int open = head.end() - 1;
        int close = matchingParen(text, open);
        if (close < 0) {
            throw new SpectrumSqlException("42601", "Unbalanced parentheses in CREATE EXTERNAL FUNCTION");
        }
        List<String> argumentTypes = new ArrayList<>();
        for (String argument : argumentList(text.substring(open + 1, close))) {
            argumentTypes.add(ExternalFunctionTypes.base(argument));
        }
        String tail = text.substring(close + 1).replaceFirst("[\\s;]+$", "");
        int pos = skipWhitespace(tail, 0);
        int keywordEnd = readKeywordEnd(tail, pos);
        if (!tail.substring(pos, keywordEnd).equalsIgnoreCase("RETURNS")) {
            throw new SpectrumSqlException("42601", "CREATE EXTERNAL FUNCTION requires RETURNS");
        }
        pos = skipWhitespace(tail, keywordEnd);
        StringBuilder returnType = new StringBuilder();
        while (pos < tail.length()) {
            int tokenEnd = readKeywordEnd(tail, pos);
            String token = tail.substring(pos, tokenEnd);
            if (FUNCTION_CLAUSES.contains(token.toUpperCase(Locale.ROOT))) {
                break;
            }
            returnType.append(returnType.isEmpty() ? "" : " ").append(token);
            pos = skipWhitespace(tail, tokenEnd);
        }
        if (returnType.isEmpty()) {
            throw new SpectrumSqlException("42601", "CREATE EXTERNAL FUNCTION requires a RETURNS data type");
        }
        String volatility = null;
        String lambda = null;
        String iamRoleArn = null;
        Long retryTimeout = null;
        Long maxBatchRows = null;
        Long maxBatchSize = null;
        while (true) {
            pos = skipWhitespace(tail, pos);
            if (pos >= tail.length()) {
                break;
            }
            int end = readKeywordEnd(tail, pos);
            String keyword = tail.substring(pos, end).toUpperCase(Locale.ROOT);
            pos = skipWhitespace(tail, end);
            switch (keyword) {
                case "VOLATILE", "STABLE" -> {
                    if (volatility != null) {
                        throw new SpectrumSqlException("42601", "Duplicate volatility clause");
                    }
                    volatility = keyword;
                }
                case "IMMUTABLE" -> throw new SpectrumSqlException("0A000",
                        "IMMUTABLE is not supported for Lambda UDFs; use STABLE or VOLATILE");
                case "LAMBDA" -> {
                    if (lambda != null) {
                        throw new SpectrumSqlException("42601", "Duplicate LAMBDA clause");
                    }
                    TokenSlice slice = readValueToken(tail, pos, "LAMBDA");
                    pos = slice.end();
                    lambda = requireQuotedLiteral(slice.text(), "LAMBDA must be a single quoted function name");
                }
                case "IAM_ROLE" -> {
                    if (iamRoleArn != null) {
                        throw new SpectrumSqlException("42601", "Duplicate IAM_ROLE clause");
                    }
                    TokenSlice slice = readValueToken(tail, pos, "IAM_ROLE");
                    pos = slice.end();
                    iamRoleArn = roleArn(slice.text());
                }
                case "RETRY_TIMEOUT" -> {
                    if (retryTimeout != null) {
                        throw new SpectrumSqlException("42601", "Duplicate RETRY_TIMEOUT clause");
                    }
                    TokenSlice slice = readValueToken(tail, pos, "RETRY_TIMEOUT");
                    pos = slice.end();
                    retryTimeout = wholeNumber(slice.text(), "RETRY_TIMEOUT");
                    if (retryTimeout < 0) {
                        throw new SpectrumSqlException("22023", "RETRY_TIMEOUT must not be negative");
                    }
                }
                case "MAX_BATCH_ROWS" -> {
                    if (maxBatchRows != null) {
                        throw new SpectrumSqlException("42601", "Duplicate MAX_BATCH_ROWS clause");
                    }
                    TokenSlice slice = readValueToken(tail, pos, "MAX_BATCH_ROWS");
                    pos = slice.end();
                    maxBatchRows = wholeNumber(slice.text(), "MAX_BATCH_ROWS");
                    if (maxBatchRows < 1 || maxBatchRows > Integer.MAX_VALUE) {
                        throw new SpectrumSqlException("22023", "MAX_BATCH_ROWS must be between 1 and 2147483647");
                    }
                }
                case "MAX_BATCH_SIZE" -> {
                    if (maxBatchSize != null) {
                        throw new SpectrumSqlException("42601", "Duplicate MAX_BATCH_SIZE clause");
                    }
                    TokenSlice slice = readValueToken(tail, pos, "MAX_BATCH_SIZE");
                    pos = skipWhitespace(tail, slice.end());
                    long unit = 1024L;
                    int unitEnd = readKeywordEnd(tail, pos);
                    String unitText = tail.substring(pos, unitEnd).toUpperCase(Locale.ROOT);
                    if (unitText.equals("KB") || unitText.equals("MB")) {
                        unit = unitText.equals("MB") ? 1024L * 1024 : 1024L;
                        pos = skipWhitespace(tail, unitEnd);
                    }
                    long size = wholeNumber(slice.text(), "MAX_BATCH_SIZE");
                    if (size < 1 || size > MAX_BATCH_SIZE_BYTES / unit || size * unit < 1024L) {
                        throw new SpectrumSqlException("22023", "MAX_BATCH_SIZE must be between 1 KB and 5 MB");
                    }
                    maxBatchSize = size * unit;
                }
                default -> throw new SpectrumSqlException("42601",
                        "Unexpected clause in CREATE EXTERNAL FUNCTION: " + keyword);
            }
        }
        if (volatility == null) {
            throw new SpectrumSqlException("42601", "CREATE EXTERNAL FUNCTION requires VOLATILE or STABLE");
        }
        if (lambda == null) {
            throw new SpectrumSqlException("42601", "CREATE EXTERNAL FUNCTION requires LAMBDA");
        }
        if (iamRoleArn == null) {
            throw new SpectrumSqlException("42601", "CREATE EXTERNAL FUNCTION requires IAM_ROLE");
        }
        return new ExternalStatement.CreateFunction(qualifier(head.group(2), head.group(3)),
                objectName(head.group(2), head.group(3)), argumentTypes,
                ExternalFunctionTypes.declared(returnType.toString()), volatility, lambda, iamRoleArn,
                retryTimeout == null ? DEFAULT_RETRY_TIMEOUT_MILLIS : retryTimeout,
                maxBatchRows == null ? Integer.MAX_VALUE : maxBatchRows.intValue(),
                maxBatchSize == null ? MAX_BATCH_SIZE_BYTES : maxBatchSize, head.group(1) != null);
    }

    /**
     * A {@code DROP FUNCTION} is only an external one when every argument is a Lambda UDF type. Any other signature
     * names a function Floci does not track, so it is left to the backend rather than refused.
     */
    private static Optional<ExternalStatement> parseDropFunction(Matcher drop) {
        List<String> argumentTypes = new ArrayList<>();
        try {
            for (String argument : argumentList(drop.group(4))) {
                argumentTypes.add(dropArgumentType(argument, true));
            }
        } catch (SpectrumSqlException notExternal) {
            return Optional.empty();
        }
        return Optional.of(new ExternalStatement.DropFunction(qualifier(drop.group(2), drop.group(3)),
                objectName(drop.group(2), drop.group(3)), argumentTypes, drop.group(1) != null,
                "CASCADE".equalsIgnoreCase(drop.group(5))));
    }

    /** DROP FUNCTION lets an argument carry a name, which plays no part in the function's identity. */
    private static String dropArgumentType(String argument, boolean allowSuper) {
        String trimmed = argument.trim();
        if (ExternalFunctionTypes.isType(trimmed, allowSuper)) {
            return ExternalFunctionTypes.base(trimmed, allowSuper);
        }
        int nameEnd = trimmed.startsWith("\"") ? columnNameEnd(trimmed) : trimmed.indexOf(' ');
        return ExternalFunctionTypes.base(nameEnd > 0 ? trimmed.substring(nameEnd) : trimmed, allowSuper);
    }

    private static int readClauseKeywordEnd(String text, int start) {
        int pos = start;
        while (pos < text.length() && !Character.isWhitespace(text.charAt(pos)) && text.charAt(pos) != '(') {
            pos++;
        }
        return pos;
    }

    private static ExternalStatement.CreateModel parseCreateModel(Matcher head, String text) {
        String body = text.substring(head.end()).replaceFirst("[\\s;]+$", "");
        if (CREATE_MODEL_FROM.matcher(body).find()) {
            throw new SpectrumSqlException("0A000",
                    "Only BYOM remote inference with SAGEMAKER is supported for CREATE MODEL");
        }
        Matcher fnHead = CREATE_MODEL_FUNCTION.matcher(body);
        if (!fnHead.find()) {
            throw new SpectrumSqlException("42601", "CREATE MODEL requires a FUNCTION clause");
        }
        String functionName = identifier(fnHead.group(1));
        int open = fnHead.end() - 1;
        int close = matchingParen(body, open);
        if (close < 0) {
            throw new SpectrumSqlException("42601", "Unbalanced parentheses in CREATE MODEL");
        }
        List<String> argumentTypes = new ArrayList<>();
        for (String argument : argumentList(body.substring(open + 1, close))) {
            argumentTypes.add(dropArgumentType(argument, true));
        }
        String tail = body.substring(close + 1).replaceFirst("[\\s;]+$", "");
        int pos = skipWhitespace(tail, 0);
        int keywordEnd = readKeywordEnd(tail, pos);
        if (!tail.substring(pos, keywordEnd).equalsIgnoreCase("RETURNS")) {
            throw new SpectrumSqlException("42601", "CREATE MODEL requires RETURNS");
        }
        pos = skipWhitespace(tail, keywordEnd);
        StringBuilder returnTypeText = new StringBuilder();
        while (pos < tail.length()) {
            if (tail.charAt(pos) == '(') {
                int closeParen = matchingParen(tail, pos);
                if (closeParen < 0) {
                    throw new SpectrumSqlException("42601", "Unbalanced parentheses in RETURNS data type");
                }
                returnTypeText.append(tail, pos, closeParen + 1);
                pos = skipWhitespace(tail, closeParen + 1);
                continue;
            }
            int tokenEnd = readClauseKeywordEnd(tail, pos);
            if (tokenEnd == pos) {
                throw new SpectrumSqlException("42601", "Unexpected token in CREATE MODEL RETURNS clause");
            }
            String token = tail.substring(pos, tokenEnd);
            String upper = token.toUpperCase(Locale.ROOT);
            if (MODEL_CLAUSES.contains(upper) || UNSUPPORTED_MODEL_CLAUSES.contains(upper)) {
                break;
            }
            returnTypeText.append(returnTypeText.isEmpty() ? "" : " ").append(token);
            pos = skipWhitespace(tail, tokenEnd);
        }
        if (returnTypeText.isEmpty()) {
            throw new SpectrumSqlException("42601", "CREATE MODEL requires a RETURNS data type");
        }
        String returnType = ExternalFunctionTypes.declared(returnTypeText.toString(), true);
        String endpointName = null;
        String endpointModelName = null;
        String iamRoleArn = null;
        boolean defaultIamRole = false;
        Long maxBatchRows = null;
        while (true) {
            pos = skipWhitespace(tail, pos);
            if (pos >= tail.length()) {
                break;
            }
            int end = readClauseKeywordEnd(tail, pos);
            String keyword = tail.substring(pos, end).toUpperCase(Locale.ROOT);
            pos = skipWhitespace(tail, end);
            switch (keyword) {
                case "AUTO", "MODEL_TYPE", "PROBLEM_TYPE", "OBJECTIVE", "S3_BUCKET",
                        "PREPROCESSORS", "HYPERPARAMETERS", "KMS_KEY_ID", "TARGET", "FROM" ->
                        throw new SpectrumSqlException("0A000",
                                "Only BYOM remote inference with SAGEMAKER is supported for CREATE MODEL");
                case "SAGEMAKER" -> {
                    if (endpointName != null) {
                        throw new SpectrumSqlException("42601", "Duplicate SAGEMAKER clause");
                    }
                    TokenSlice slice = readValueToken(tail, pos, "SAGEMAKER");
                    pos = slice.end();
                    endpointName = requireQuotedLiteral(slice.text(),
                            "SAGEMAKER must be a single quoted endpoint name");
                    pos = skipWhitespace(tail, pos);
                    if (pos < tail.length() && tail.charAt(pos) == ':') {
                        pos = skipWhitespace(tail, pos + 1);
                        TokenSlice modelSlice = readValueToken(tail, pos, "SAGEMAKER");
                        pos = modelSlice.end();
                        endpointModelName = requireQuotedLiteral(modelSlice.text(),
                                "SAGEMAKER model name must be a single quoted literal");
                    }
                }
                case "IAM_ROLE" -> {
                    if (iamRoleArn != null || defaultIamRole) {
                        throw new SpectrumSqlException("42601", "Duplicate IAM_ROLE clause");
                    }
                    TokenSlice slice = readValueToken(tail, pos, "IAM_ROLE");
                    pos = slice.end();
                    if ("DEFAULT".equalsIgnoreCase(slice.text())) {
                        defaultIamRole = true;
                    } else {
                        iamRoleArn = roleArn(slice.text());
                    }
                }
                case "SETTINGS" -> {
                    if (pos >= tail.length() || tail.charAt(pos) != '(') {
                        throw new SpectrumSqlException("42601", "SETTINGS requires a parenthesized list");
                    }
                    int settingsClose = matchingParen(tail, pos);
                    if (settingsClose < 0) {
                        throw new SpectrumSqlException("42601", "Unbalanced parentheses in SETTINGS");
                    }
                    String settingsBody = tail.substring(pos + 1, settingsClose);
                    pos = settingsClose + 1;
                    int sp = skipWhitespace(settingsBody, 0);
                    while (sp < settingsBody.length()) {
                        int se = readKeywordEnd(settingsBody, sp);
                        String settingKey = settingsBody.substring(sp, se).toUpperCase(Locale.ROOT);
                        sp = skipWhitespace(settingsBody, se);
                        if ("MAX_BATCH_ROWS".equals(settingKey)) {
                            if (maxBatchRows != null) {
                                throw new SpectrumSqlException("42601", "Duplicate MAX_BATCH_ROWS setting");
                            }
                            int valEnd = sp;
                            while (valEnd < settingsBody.length()
                                    && !Character.isWhitespace(settingsBody.charAt(valEnd))
                                    && settingsBody.charAt(valEnd) != ','
                                    && settingsBody.charAt(valEnd) != ')') {
                                valEnd++;
                            }
                            if (valEnd == sp) {
                                throw new SpectrumSqlException("42601", "MAX_BATCH_ROWS requires a value");
                            }
                            String rawValue = settingsBody.substring(sp, valEnd);
                            sp = skipWhitespace(settingsBody, valEnd);
                            maxBatchRows = wholeNumber(rawValue, "MAX_BATCH_ROWS");
                            if (maxBatchRows < 1 || maxBatchRows > Integer.MAX_VALUE) {
                                throw new SpectrumSqlException("22023",
                                        "MAX_BATCH_ROWS must be between 1 and 2147483647");
                            }
                            if (sp < settingsBody.length() && settingsBody.charAt(sp) == ',') {
                                sp = skipWhitespace(settingsBody, sp + 1);
                            }
                        } else {
                            throw new SpectrumSqlException("0A000",
                                    "Unsupported SETTINGS option in CREATE MODEL: " + settingKey);
                        }
                    }
                }
                default -> throw new SpectrumSqlException("42601",
                        "Unexpected clause in CREATE MODEL: " + keyword);
            }
        }
        if (endpointName == null) {
            throw new SpectrumSqlException("42601", "CREATE MODEL requires SAGEMAKER");
        }
        if (!defaultIamRole && iamRoleArn == null) {
            throw new SpectrumSqlException("42601", "CREATE MODEL requires IAM_ROLE");
        }
        boolean hasSuperInput = argumentTypes.stream().anyMatch("pg_catalog.super"::equals);
        if (hasSuperInput) {
            if (argumentTypes.size() != 1) {
                throw new SpectrumSqlException("42601",
                        "A model with a SUPER input parameter accepts exactly one argument");
            }
            if (!"pg_catalog.super".equals(returnType)) {
                throw new SpectrumSqlException("42601",
                        "A model with a SUPER input parameter must return SUPER");
            }
            if (maxBatchRows == null) {
                throw new SpectrumSqlException("42601",
                        "MAX_BATCH_ROWS is required in SETTINGS when input and return types are SUPER");
            }
        }
        return new ExternalStatement.CreateModel(qualifier(head.group(1), head.group(2)),
                objectName(head.group(1), head.group(2)), functionName, argumentTypes, returnType, endpointName,
                endpointModelName, iamRoleArn, defaultIamRole,
                maxBatchRows == null ? Integer.MAX_VALUE : maxBatchRows.intValue(),
                maxBatchRows != null);
    }

    private static long wholeNumber(String token, String clause) {
        try {
            return Long.parseLong(token.trim());
        } catch (NumberFormatException notANumber) {
            throw new SpectrumSqlException("42601", clause + " must be a whole number");
        }
    }

    /** The items of an argument list, none for an empty one; a comma inside a length or precision stays in its item. */
    private static List<String> argumentList(String list) {
        return list.isBlank() ? List.of() : split(list);
    }

    private record TokenSlice(String text, int end) { }

    private static int skipWhitespace(String text, int pos) {
        while (pos < text.length() && Character.isWhitespace(text.charAt(pos))) {
            pos++;
        }
        return pos;
    }

    private static int readKeywordEnd(String text, int pos) {
        int index = pos;
        while (index < text.length() && !Character.isWhitespace(text.charAt(index))) {
            index++;
        }
        return index;
    }

    private static TokenSlice readValueToken(String text, int pos, String clause) {
        if (pos >= text.length()) {
            throw new SpectrumSqlException("42601", "Missing value for " + clause);
        }
        if (text.charAt(pos) == '\'') {
            int index = pos + 1;
            while (index < text.length()) {
                if (text.charAt(index) == '\'') {
                    if (index + 1 < text.length() && text.charAt(index + 1) == '\'') {
                        index += 2;
                    } else {
                        return new TokenSlice(text.substring(pos, index + 1), index + 1);
                    }
                } else {
                    index++;
                }
            }
            throw new SpectrumSqlException("42601", "Unterminated string literal for " + clause);
        }
        int end = pos;
        while (end < text.length() && !Character.isWhitespace(text.charAt(end))) {
            end++;
        }
        return new TokenSlice(text.substring(pos, end), end);
    }

    private static String requireQuotedLiteral(String token, String message) {
        String trimmed = token.trim();
        if (!QUOTED_LITERAL.matcher(trimmed).matches()) {
            throw new SpectrumSqlException("42601", message);
        }
        String value = unquote(trimmed);
        if (value.isBlank()) {
            throw new SpectrumSqlException("42601", message);
        }
        return value;
    }

    private static String stripLeadingComments(String sql) {
        String text = sql.trim();
        while (true) {
            int end;
            if (text.startsWith("--")) {
                end = text.indexOf('\n');
                end = end < 0 ? text.length() : end;
            } else if (text.startsWith("/*")) {
                end = text.indexOf("*/", 2);
                end = end < 0 ? text.length() : end + 2;
            } else {
                return text;
            }
            text = text.substring(end).trim();
        }
    }

    private static int matchingParen(String text, int open) {
        int depth = 0;
        char quote = 0;
        for (int i = open; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quote != 0) {
                if (c == quote) {
                    if (i + 1 < text.length() && text.charAt(i + 1) == quote) {
                        i++;
                    } else {
                        quote = 0;
                    }
                }
            } else if (c == '\'' || c == '"') {
                quote = c;
            } else if (c == '(') {
                depth++;
            } else if (c == ')' && --depth == 0) {
                return i;
            }
        }
        return -1;
    }

    private static List<ExternalStatement.ColumnDefinition> columns(String text) {
        List<ExternalStatement.ColumnDefinition> result = new ArrayList<>();
        for (String item : split(text)) {
            String definition = item.trim();
            int nameEnd = columnNameEnd(definition);
            if (nameEnd < 0 || nameEnd == definition.length() || definition.substring(nameEnd).isBlank()) {
                throw new SpectrumSqlException("0A000", "malformed column definition");
            }
            result.add(new ExternalStatement.ColumnDefinition(identifier(definition.substring(0, nameEnd)),
                    GlueTypeMapper.canonicalGlueType(definition.substring(nameEnd).trim())));
        }
        return result;
    }

    private static int columnNameEnd(String definition) {
        if (!definition.startsWith("\"")) {
            for (int index = 0; index < definition.length(); index++) {
                if (Character.isWhitespace(definition.charAt(index))) {
                    return index;
                }
            }
            return -1;
        }
        for (int index = 1; index < definition.length(); index++) {
            if (definition.charAt(index) == '"') {
                if (index + 1 < definition.length() && definition.charAt(index + 1) == '"') {
                    index++;
                } else {
                    return index + 1;
                }
            }
        }
        return -1;
    }

    private static List<String> split(String text) {
        List<String> result = new ArrayList<>();
        int depth = 0;
        int start = 0;
        char quote = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quote != 0) {
                if (c == quote) {
                    if (i + 1 < text.length() && text.charAt(i + 1) == quote) {
                        i++;
                    } else {
                        quote = 0;
                    }
                }
            } else if (c == '\'' || c == '"') {
                quote = c;
            } else if (c == '(' || c == '<') {
                depth++;
            } else if (c == ')' || c == '>') {
                depth--;
            } else if (c == ',' && depth == 0) {
                result.add(text.substring(start, i));
                start = i + 1;
            }
        }
        result.add(text.substring(start));
        return result;
    }

    private static String value(String text, Pattern pattern) {
        Matcher matcher = pattern.matcher(text);
        return matcher.find() ? matcher.group(1).replace("''", "'") : null;
    }

    private static String keywordValue(String text, Pattern pattern) {
        Matcher matcher = pattern.matcher(text);
        return matcher.find() ? matcher.group(1) : null;
    }

    private static Map<String, String> serdeProperties(String text) {
        Map<String, String> result = new LinkedHashMap<>();
        Matcher matcher = SERDE_PROPERTIES.matcher(text);
        if (matcher.find()) {
            int open = matcher.end() - 1;
            int close = matchingParen(text, open);
            if (close < 0) {
                throw new SpectrumSqlException("0A000", "malformed SERDEPROPERTIES clause");
            }
            result.putAll(quotedPairs(text.substring(open + 1, close)));
        }
        return result;
    }

    private static Map<String, String> properties(String text) {
        Map<String, String> result = new LinkedHashMap<>();
        Matcher matcher = TABLE_PROPERTIES.matcher(text);
        if (matcher.find()) {
            int open = matcher.end() - 1;
            int close = matchingParen(text, open);
            if (close < 0) {
                throw new SpectrumSqlException("0A000", "malformed TABLE PROPERTIES clause");
            }
            result.putAll(quotedPairs(text.substring(open + 1, close)));
        }
        return result;
    }

    private static Map<String, String> quotedPairs(String text) {
        Map<String, String> result = new LinkedHashMap<>();
        Matcher pair = QUOTED_PAIR.matcher(text);
        while (pair.find()) {
            result.put(pair.group(1).replace("''", "'"), pair.group(2).replace("''", "'"));
        }
        return result;
    }

    private static List<ExternalStatement.PartitionSpec> parsePartitions(String text) {
        List<ExternalStatement.PartitionSpec> result = new ArrayList<>();
        Matcher head = PARTITION_HEAD.matcher(text);
        int end = 0;
        while (head.find(end)) {
            if (!text.substring(end, head.start()).isBlank()) {
                return List.of();
            }
            int open = head.end() - 1;
            int close = matchingParen(text, open);
            if (close < 0) {
                return List.of();
            }
            Matcher location = PARTITION_LOCATION.matcher(text).region(close + 1, text.length());
            if (!location.lookingAt()) {
                return List.of();
            }
            Map<String, String> values = new LinkedHashMap<>();
            String keys = text.substring(open + 1, close).trim();
            Matcher value = PARTITION_VALUE.matcher(keys);
            int position = 0;
            while (position < keys.length()) {
                if (!value.region(position, keys.length()).lookingAt()) {
                    throw new SpectrumSqlException("42601", "Malformed partition key list");
                }
                String name = identifier(value.group(1));
                if (values.keySet().stream().anyMatch(existing -> existing.equalsIgnoreCase(name))) {
                    throw new SpectrumSqlException("42601", "Duplicate partition key: " + name);
                }
                values.put(name, value.group(2) != null ? value.group(2).replace("''", "'") : value.group(3));
                position = value.end();
                if (position == keys.length() && keys.endsWith(",")) {
                    throw new SpectrumSqlException("42601", "Malformed partition key list");
                }
            }
            if (values.isEmpty()) {
                return List.of();
            }
            result.add(new ExternalStatement.PartitionSpec(values, location.group(1).replace("''", "'")));
            end = location.end();
        }
        return end == text.length() || text.substring(end).isBlank() ? result : List.of();
    }

    private static String identifier(String value) {
        String trimmed = value.trim();
        if (trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
            return trimmed.substring(1, trimmed.length() - 1).replace("\"\"", "\"");
        }
        return trimmed.toLowerCase(Locale.ROOT);
    }

    private static String unquote(String value) {
        String trimmed = value.trim();
        return trimmed.startsWith("'") && trimmed.endsWith("'")
                ? trimmed.substring(1, trimmed.length() - 1).replace("''", "'") : trimmed;
    }
}

package io.floci.aws.services.s3tables.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.LinkedHashMap;
import java.util.Map;

@RegisterForReflection
public class Namespace {
    private String name;
    private String namespaceId;
    private String tableBucketId;
    private String ownerAccountId;
    private String createdAt;
    private Map<String, S3Table> tables = new LinkedHashMap<>();

    public Namespace() {
    }

    public Namespace(String name, String createdAt) {
        this.name = name;
        this.createdAt = createdAt;
    }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getNamespaceId() { return namespaceId; }
    public void setNamespaceId(String namespaceId) { this.namespaceId = namespaceId; }
    public String getTableBucketId() { return tableBucketId; }
    public void setTableBucketId(String tableBucketId) { this.tableBucketId = tableBucketId; }
    public String getOwnerAccountId() { return ownerAccountId; }
    public void setOwnerAccountId(String ownerAccountId) { this.ownerAccountId = ownerAccountId; }
    public String getCreatedAt() { return createdAt; }
    public void setCreatedAt(String createdAt) { this.createdAt = createdAt; }
    public Map<String, S3Table> getTables() { return tables; }
    public void setTables(Map<String, S3Table> tables) { this.tables = tables == null ? new LinkedHashMap<>() : new LinkedHashMap<>(tables); }
}

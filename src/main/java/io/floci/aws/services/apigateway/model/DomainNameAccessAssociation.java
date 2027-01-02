package io.floci.aws.services.apigateway.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Map;

@RegisterForReflection
public record DomainNameAccessAssociation(String domainNameAccessAssociationArn, String domainNameArn,
                                          String accessAssociationSourceType, String accessAssociationSource,
                                          Map<String, String> tags) {}

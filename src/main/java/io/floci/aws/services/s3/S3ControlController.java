package io.floci.aws.services.s3;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsNamespaces;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.AwsRequestIds;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.XmlBodies;
import io.floci.aws.core.common.XmlTags;
import io.floci.aws.services.s3.model.S3AccessPoint;
import io.floci.core.xml.XmlBuilder;
import io.floci.core.xml.XmlParser;
import jakarta.enterprise.context.ContextNotActiveException;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import org.jboss.resteasy.reactive.server.ServerExceptionMapper;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * S3 Control API endpoints used by Terraform AWS provider v6.x and other tools.
 * All endpoints are under /v20180820 matching the S3 Control API version.
 *
 * Protocol: REST-XML
 * Namespace: http://awss3control.amazonaws.com/doc/2018-08-20/
 */
@Path("/v20180820")
@Produces(MediaType.APPLICATION_XML)
public class S3ControlController {

    private static final Logger LOG = Logger.getLogger(S3ControlController.class);

    private static final String AMZ_REQUEST_ID = "x-amz-request-id";
    private static final String AMZN_REQUEST_ID = "x-amzn-RequestId";
    private static final String AMZ_ID_2 = "x-amz-id-2";

    private final S3Service s3Service;
    private final S3AccessPointService accessPointService;
    private final Instance<RequestContext> requestContextInstance;
    private final String defaultAccountId;
    private final IamEnforcementFilter iamEnforcementFilter;

    @Inject
    public S3ControlController(S3Service s3Service,
                               S3AccessPointService accessPointService,
                               Instance<RequestContext> requestContextInstance,
                               EmulatorConfig config,
                               IamEnforcementFilter iamEnforcementFilter) {
        this.s3Service = s3Service;
        this.accessPointService = accessPointService;
        this.requestContextInstance = requestContextInstance;
        this.defaultAccountId = config.defaultAccountId();
        this.iamEnforcementFilter = iamEnforcementFilter;
    }

    /**
     * The name of the S3 Control operation the request being served is, as the generated route tables map its route
     * ({@link IamEnforcementFilter#servedRoute}).
     */
    private String served() {
        String operation = iamEnforcementFilter.servedRoute().map(route -> route.operation())
                .orElseThrow(() -> new IllegalStateException(
                        "The generated route tables map the S3 Control request being served to no operation"));
        return operation.substring(operation.indexOf(':') + 1);
    }

    /**
     * ListTagsForResource — returns all tags on the specified S3 bucket.
     * Used by Terraform AWS provider v6.x during bucket read-back.
     *
     * GET /v20180820/tags/{resourceArn+}
     * Header: x-amz-account-id
     */
    @GET
    @Path("/tags/{resourceArn: .+}")
    public Response listTagsForResource(
            @PathParam("resourceArn") String resourceArn,
            @HeaderParam("x-amz-account-id") String accountId) {

        try {
            Optional<S3AccessPoint> accessPoint = taggedAccessPoint(resourceArn);
            Map<String, String> tags;
            if (accessPoint.isPresent()) {
                tags = accessPoint.get().getTags();
            } else {
                AwsArnUtils.Arn arn = taggedBucketArn(resourceArn);
                tags = s3Service.getBucketTaggingForAccount(arn.accountId(), S3ControlArnUtils.bucketName(arn));
            }

            XmlBuilder xml = new XmlBuilder()
                    .raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                    .start("ListTagsForResourceResult", AwsNamespaces.S3_CONTROL)
                    .start("Tags");
            tags.forEach((k, v) ->
                    xml.start("Tag").elem("Key", k).elem("Value", v).end("Tag"));
            xml.end("Tags").end("ListTagsForResourceResult");
            return Response.ok(xml.build()).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    /**
     * ListAccessPoints: returns the account's S3 access points in the current Region.
     *
     * GET /v20180820/accesspoint
     * Header: x-amz-account-id
     */
    @GET
    @Path("/accesspoint")
    public Response listAccessPoints(
            @HeaderParam("x-amz-account-id") String accountId,
            @QueryParam("bucket") String bucket,
            @QueryParam("maxResults") String maxResults,
            @QueryParam("nextToken") String nextToken) {
        try {
            requireCallerMayActOnAccount(accountId);
            PaginatedResult<S3AccessPoint> page = accessPointService.list(
                    accountId, null, bucket, parseMaxResults(maxResults), nextToken);
            XmlBuilder xml = new XmlBuilder()
                    .raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                    .start("ListAccessPointsResult", AwsNamespaces.S3_CONTROL)
                    .start("AccessPointList");
            for (S3AccessPoint accessPoint : page.items()) {
                appendListAccessPoint(xml, accessPoint);
            }
            xml.end("AccessPointList");
            if (page.nextToken() != null) {
                xml.elem("NextToken", page.nextToken());
            }
            return Response.ok(xml.end("ListAccessPointsResult").build()).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    /**
     * CreateAccessPoint: creates an S3 access point associated with a bucket.
     *
     * PUT /v20180820/accesspoint/{name}
     * Header: x-amz-account-id
     */
    @PUT
    @Path("/accesspoint/{name}")
    @Consumes(MediaType.WILDCARD)
    public Response createAccessPoint(
            @PathParam("name") String name,
            @HeaderParam("x-amz-account-id") String accountId,
            String body) {
        try {
            requireCallerMayActOnAccount(accountId);
            if (!"CreateAccessPointRequest".equals(XmlParser.rootElementName(body))) {
                throw malformedXml();
            }
            String bucket = XmlParser.extractFirst(body, "Bucket", null);
            String bucketAccountId = XmlParser.extractFirst(body, "BucketAccountId", null);
            XmlParser.XmlElement vpcConfig = XmlParser.extractElementTree(body, "VpcConfiguration");
            String vpcId = null;
            if (vpcConfig != null) {
                XmlParser.XmlElement vpcIdElement = vpcConfig.child("VpcId");
                vpcId = vpcIdElement != null ? vpcIdElement.text() : null;
                if (vpcId == null || vpcId.isBlank()) {
                    throw new AwsException("InvalidRequest",
                            "VpcId must be specified when VpcConfiguration is provided.", 400);
                }
            }
            String publicAccessBlockXml = hasPublicAccessBlockElement(body)
                    ? canonicalPublicAccessBlockXml(body) : null;

            // Read as IAM reads them for the check (XmlTags#parse), so the tags stored are the tags checked.
            Map<String, String> tags = XmlTags.parse(body, "Tag", "Key", "Value");
            S3AccessPoint accessPoint = accessPointService.create(
                    name, bucket, accountId, bucketAccountId, vpcId, publicAccessBlockXml, tags);
            String xml = new XmlBuilder()
                    .raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                    .start("CreateAccessPointResult", AwsNamespaces.S3_CONTROL)
                    .elem("AccessPointArn", accessPoint.arn())
                    .elem("Alias", accessPoint.getAlias())
                    .end("CreateAccessPointResult")
                    .build();
            return Response.ok(xml).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    /**
     * GetAccessPoint: returns configuration information about the specified access point.
     *
     * GET /v20180820/accesspoint/{name}
     * Header: x-amz-account-id
     */
    @GET
    @Path("/accesspoint/{name}")
    public Response getAccessPoint(
            @PathParam("name") String name,
            @HeaderParam("x-amz-account-id") String accountId) {
        try {
            requireCallerMayActOnAccount(accountId);
            S3AccessPoint accessPoint = accessPointService.get(name, accountId, null);
            S3BlockPublicAccessSettings pab = S3BlockPublicAccessSettings.parse(
                    accessPoint.getPublicAccessBlockConfiguration());
            XmlBuilder xml = new XmlBuilder()
                    .raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                    .start("GetAccessPointResult", AwsNamespaces.S3_CONTROL)
                    .elem("Name", accessPoint.getName())
                    .elem("Bucket", accessPoint.getBucket())
                    .elem("NetworkOrigin", accessPoint.getNetworkOrigin());
            if (accessPoint.getVpcId() != null) {
                xml.start("VpcConfiguration")
                        .elem("VpcId", accessPoint.getVpcId())
                        .end("VpcConfiguration");
            }
            xml.start("PublicAccessBlockConfiguration")
                    .elem("BlockPublicAcls", Boolean.toString(pab.blockPublicAcls()))
                    .elem("IgnorePublicAcls", Boolean.toString(pab.ignorePublicAcls()))
                    .elem("BlockPublicPolicy", Boolean.toString(pab.blockPublicPolicy()))
                    .elem("RestrictPublicBuckets", Boolean.toString(pab.restrictPublicBuckets()))
                    .end("PublicAccessBlockConfiguration");
            if (accessPoint.getCreationDate() != null) {
                xml.elem("CreationDate", accessPoint.getCreationDate().toString());
            }
            xml.elem("Alias", accessPoint.getAlias())
                    .elem("AccessPointArn", accessPoint.arn());
            appendAccessPointEndpoints(xml, accessPoint.getRegion());
            xml.elem("BucketAccountId", accessPoint.getBucketAccountId())
                    .end("GetAccessPointResult");
            return Response.ok(xml.build()).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e, name);
        }
    }

    private static void appendAccessPointEndpoints(XmlBuilder xml, String region) {
        String dnsSuffix = AwsRegions.dnsSuffixFor(region);
        xml.start("Endpoints");
        appendEndpointEntry(xml, "ipv4", "s3-accesspoint." + region + "." + dnsSuffix);
        appendEndpointEntry(xml, "fips", "s3-accesspoint-fips." + region + "." + dnsSuffix);
        appendEndpointEntry(xml, "fips_dualstack", "s3-accesspoint-fips.dualstack." + region + "." + dnsSuffix);
        appendEndpointEntry(xml, "dualstack", "s3-accesspoint.dualstack." + region + "." + dnsSuffix);
        xml.end("Endpoints");
    }

    private static void appendEndpointEntry(XmlBuilder xml, String key, String value) {
        xml.start("entry")
                .elem("key", key)
                .elem("value", value)
                .end("entry");
    }

    /**
     * DeleteAccessPoint: deletes the specified access point.
     *
     * DELETE /v20180820/accesspoint/{name}
     * Header: x-amz-account-id
     */
    @DELETE
    @Path("/accesspoint/{name}")
    public Response deleteAccessPoint(
            @PathParam("name") String name,
            @HeaderParam("x-amz-account-id") String accountId) {
        try {
            requireCallerMayActOnAccount(accountId);
            accessPointService.delete(name, accountId, null);
            return Response.ok().build();
        } catch (AwsException e) {
            return xmlErrorResponse(e, name);
        }
    }

    /**
     * PutAccessPointPolicy: associates an access policy with the specified access point.
     *
     * PUT /v20180820/accesspoint/{name}/policy
     * Header: x-amz-account-id
     * Body: {@code <PutAccessPointPolicyRequest><Policy>...</Policy></PutAccessPointPolicyRequest>}
     */
    @PUT
    @Path("/accesspoint/{name}/policy")
    @Consumes(MediaType.WILDCARD)
    public Response putAccessPointPolicy(
            @PathParam("name") String name,
            @HeaderParam("x-amz-account-id") String accountId,
            String body) {
        try {
            requireCallerMayActOnAccount(accountId);
            if (!"PutAccessPointPolicyRequest".equals(XmlParser.rootElementName(body))) {
                throw malformedXml();
            }
            String policy = XmlParser.extractFirst(body, "Policy", null);
            accessPointService.putPolicy(served(), name, accountId, null, policy);
            return Response.ok().build();
        } catch (AwsException e) {
            return xmlErrorResponse(e, name);
        }
    }

    /**
     * GetAccessPointPolicy: returns the access point policy associated with the specified access point.
     *
     * GET /v20180820/accesspoint/{name}/policy
     * Header: x-amz-account-id
     */
    @GET
    @Path("/accesspoint/{name}/policy")
    public Response getAccessPointPolicy(
            @PathParam("name") String name,
            @HeaderParam("x-amz-account-id") String accountId) {
        try {
            requireCallerMayActOnAccount(accountId);
            String policy = accessPointService.getPolicy(name, accountId, null);
            String xml = new XmlBuilder()
                    .raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                    .start("GetAccessPointPolicyResult", AwsNamespaces.S3_CONTROL)
                    .elem("Policy", policy)
                    .end("GetAccessPointPolicyResult")
                    .build();
            return Response.ok(xml).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e, name);
        }
    }

    /**
     * DeleteAccessPointPolicy: deletes the access point policy for the specified access point.
     *
     * DELETE /v20180820/accesspoint/{name}/policy
     * Header: x-amz-account-id
     */
    @DELETE
    @Path("/accesspoint/{name}/policy")
    public Response deleteAccessPointPolicy(
            @PathParam("name") String name,
            @HeaderParam("x-amz-account-id") String accountId) {
        try {
            requireCallerMayActOnAccount(accountId);
            accessPointService.deletePolicy(name, accountId, null);
            return Response.ok().build();
        } catch (AwsException e) {
            return xmlErrorResponse(e, name);
        }
    }

    /**
     * GetAccessPointPolicyStatus: indicates whether the specified access point's policy is public.
     *
     * GET /v20180820/accesspoint/{name}/policyStatus
     * Header: x-amz-account-id
     */
    @GET
    @Path("/accesspoint/{name}/policyStatus")
    public Response getAccessPointPolicyStatus(
            @PathParam("name") String name,
            @HeaderParam("x-amz-account-id") String accountId) {
        try {
            requireCallerMayActOnAccount(accountId);
            boolean isPublic = accessPointService.isPolicyPublic(name, accountId, null);
            String xml = new XmlBuilder()
                    .raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                    .start("GetAccessPointPolicyStatusResult", AwsNamespaces.S3_CONTROL)
                    .start("PolicyStatus")
                    .elem("IsPublic", Boolean.toString(isPublic))
                    .end("PolicyStatus")
                    .end("GetAccessPointPolicyStatusResult")
                    .build();
            return Response.ok(xml).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e, name);
        }
    }

    private static void appendListAccessPoint(XmlBuilder xml, S3AccessPoint accessPoint) {
        xml.start("AccessPoint")
                .elem("Name", accessPoint.getName())
                .elem("NetworkOrigin", accessPoint.getNetworkOrigin());
        if (accessPoint.getVpcId() != null) {
            xml.start("VpcConfiguration")
                    .elem("VpcId", accessPoint.getVpcId())
                    .end("VpcConfiguration");
        }
        xml.elem("Bucket", accessPoint.getBucket())
                .elem("AccessPointArn", accessPoint.arn())
                .elem("Alias", accessPoint.getAlias())
                .elem("BucketAccountId", accessPoint.getBucketAccountId())
                .end("AccessPoint");
    }

    private static Integer parseMaxResults(String maxResults) {
        if (maxResults == null || maxResults.isBlank()) {
            return null;
        }
        try {
            return Integer.parseInt(maxResults);
        } catch (NumberFormatException e) {
            throw new AwsException("InvalidArgument", "The maxResults value is invalid.", 400);
        }
    }

    private static boolean hasPublicAccessBlockElement(String xml) {
        return xml != null && XmlParser.extractElementTree(xml, "PublicAccessBlockConfiguration") != null;
    }

    private static AwsException malformedXml() {
        return new AwsException("MalformedXML",
                "The XML you provided was not well-formed or did not validate against our published schema.", 400);
    }

    /**
     * PutPublicAccessBlock — sets the account-level S3 Block Public Access configuration.
     *
     * <p>Account-scoped (keyed by the {@code x-amz-account-id} header), distinct from the
     * bucket-level operation. AWS LZA's {@code Custom::PutPublicAccessBlock} custom resource
     * calls this for every governed account during the LoggingStack deploy; without it the
     * custom-resource Lambda reports FAILED and the stack rolls back.
     *
     * PUT /v20180820/configuration/publicAccessBlock
     * Header: x-amz-account-id
     * Body: {@code <PublicAccessBlockConfiguration>} with the four boolean flags
     */
    @PUT
    @Path("/configuration/publicAccessBlock")
    @Consumes(MediaType.WILDCARD)
    public Response putPublicAccessBlock(
            @HeaderParam("x-amz-account-id") String accountId,
            String body) {
        try {
            requireCallerMayActOnAccount(accountId);
            if (!"PublicAccessBlockConfiguration".equals(XmlParser.rootElementName(body))) {
                throw new AwsException("MalformedXML",
                        "The XML you provided was not well-formed or did not validate against our published schema.",
                        400);
            }
            s3Service.putAccountPublicAccessBlock(accountId, canonicalPublicAccessBlockXml(body));
            return Response.ok().build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    /**
     * GetPublicAccessBlock — returns the account-level S3 Block Public Access configuration.
     *
     * GET /v20180820/configuration/publicAccessBlock
     * Header: x-amz-account-id
     */
    @GET
    @Path("/configuration/publicAccessBlock")
    public Response getPublicAccessBlock(
            @HeaderParam("x-amz-account-id") String accountId) {
        try {
            requireCallerMayActOnAccount(accountId);
            return Response.ok(s3Service.getAccountPublicAccessBlock(accountId)).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    /**
     * DeletePublicAccessBlock — removes the account-level S3 Block Public Access configuration.
     *
     * DELETE /v20180820/configuration/publicAccessBlock
     * Header: x-amz-account-id
     */
    @DELETE
    @Path("/configuration/publicAccessBlock")
    public Response deletePublicAccessBlock(
            @HeaderParam("x-amz-account-id") String accountId) {
        try {
            requireCallerMayActOnAccount(accountId);
            s3Service.deleteAccountPublicAccessBlock(accountId);
            return Response.noContent().build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    /**
     * Rejects an {@code x-amz-account-id} that names an account the caller has no claim on.
     *
     * <p>Block Public Access is a security control, and the header alone decides which account's
     * configuration an operation reads, overwrites or deletes. Without this check any caller could
     * manage any account's configuration by setting one header. AWS s3control answers
     * {@code AccessDenied} when the header does not match the caller's own account, because there
     * a cross-account call is made with credentials assumed <em>into</em> the target account, so
     * the header and the caller always agree.
     *
     * <p>The emulator keeps one deliberate exception: the configured default (management) account
     * may act on any account. Floci's launched Lambdas run on placeholder credentials that resolve
     * to the management account rather than assuming a role in the target account, so LZA's
     * {@code Custom::PutPublicAccessBlock} resource legitimately arrives as management-caller,
     * governed-account-header. This is the same allowance {@code S3Service.mutateBucket} already
     * makes for {@code Custom::S3PutBucketReplication}. Every other cross-account combination is
     * denied.
     *
     * <p>A blank header is left to the service, which raises the modelled {@code InvalidRequest}.
     */
    private void requireCallerMayActOnAccount(String accountId) {
        if (accountId == null || accountId.isBlank()) {
            return;
        }
        String caller = callerAccountId();
        if (accountId.equals(caller) || defaultAccountId.equals(caller)) {
            return;
        }
        throw new AwsException("AccessDenied", "Access Denied", 403);
    }

    /**
     * The caller's account as resolved by {@code AccountContextFilter}, falling back to the
     * configured default outside a request scope — the same resolution
     * {@code AccountAwareStorageBackend} uses to pick a storage partition.
     */
    private String callerAccountId() {
        if (requestContextInstance != null) {
            try {
                String accountId = requestContextInstance.get().getAccountId();
                if (accountId != null && !accountId.isBlank()) {
                    return accountId;
                }
            } catch (ContextNotActiveException ignored) {
                // outside request scope — fall through to the default account
            }
        }
        return defaultAccountId;
    }

    /**
     * Normalises an incoming PublicAccessBlockConfiguration body into a canonical, namespaced
     * document so read-back is well-formed regardless of the client's request formatting or
     * namespace. Absent flags default to false, matching the AWS API.
     */
    private static String canonicalPublicAccessBlockXml(String requestXml) {
        String xml = requestXml == null ? "" : requestXml;
        if (!S3BlockPublicAccessSettings.flagsAreBooleans(xml)) {
            throw malformedXml();
        }
        S3BlockPublicAccessSettings settings = S3BlockPublicAccessSettings.parse(xml);
        return new XmlBuilder()
                .raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                .start("PublicAccessBlockConfiguration", AwsNamespaces.S3_CONTROL)
                .elem("BlockPublicAcls", Boolean.toString(settings.blockPublicAcls()))
                .elem("IgnorePublicAcls", Boolean.toString(settings.ignorePublicAcls()))
                .elem("BlockPublicPolicy", Boolean.toString(settings.blockPublicPolicy()))
                .elem("RestrictPublicBuckets", Boolean.toString(settings.restrictPublicBuckets()))
                .end("PublicAccessBlockConfiguration")
                .build();
    }

    /**
     * TagResource adds or updates tags on the specified S3 bucket.
     *
     * POST /v20180820/tags/{resourceArn+}
     * Header: x-amz-account-id
     * Body: XML containing {@code <Tags><Tag><Key>…</Key><Value>…</Value></Tag></Tags>}
     */
    @POST
    @Path("/tags/{resourceArn: .+}")
    @Consumes(MediaType.WILDCARD)
    public Response tagResource(
            @PathParam("resourceArn") String resourceArn,
            @HeaderParam("x-amz-account-id") String accountId,
            byte[] body) {

        try {
            Optional<S3AccessPoint> accessPoint = taggedAccessPoint(resourceArn);
            String xml = new String(body, StandardCharsets.UTF_8);
            // The tags read before a parse error would be added, so a cut-off body is refused here.
            if (XmlBodies.isMalformed(xml)) {
                throw malformedXml();
            }
            // Read as IAM reads them for the check (XmlTags#parse), so the tags stored are the tags checked.
            Map<String, String> tags = XmlTags.parse(xml, "Tag", "Key", "Value");
            if (accessPoint.isPresent()) {
                accessPointService.updateTags(accessPoint.get().arn(), existing -> {
                    Map<String, String> updated = new LinkedHashMap<>(existing);
                    updated.putAll(tags);
                    return updated;
                });
                return Response.noContent().build();
            }
            AwsArnUtils.Arn arn = taggedBucketArn(resourceArn);
            s3Service.mergeBucketTaggingForAccount(arn.accountId(), S3ControlArnUtils.bucketName(arn), tags);
            return Response.noContent().build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    /**
     * UntagResource — removes specific tags from the specified S3 bucket.
     *
     * DELETE /v20180820/tags/{resourceArn+}?tagKeys=Key1&tagKeys=Key2
     * Header: x-amz-account-id
     */
    @DELETE
    @Path("/tags/{resourceArn: .+}")
    public Response untagResource(
            @PathParam("resourceArn") String resourceArn,
            @HeaderParam("x-amz-account-id") String accountId,
            @QueryParam("tagKeys") List<String> tagKeys) {

        try {
            Optional<S3AccessPoint> accessPoint = taggedAccessPoint(resourceArn);
            if (accessPoint.isPresent()) {
                accessPointService.updateTags(accessPoint.get().arn(), existing -> {
                    Map<String, String> updated = new LinkedHashMap<>(existing);
                    tagKeys.forEach(updated::remove);
                    return updated;
                });
                return Response.noContent().build();
            }
            AwsArnUtils.Arn arn = taggedBucketArn(resourceArn);
            s3Service.removeBucketTagsForAccount(arn.accountId(), S3ControlArnUtils.bucketName(arn), tagKeys);
            return Response.noContent().build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    /**
     * The access point a tagging route names, its ARN decoded as a bucket's is ({@link S3ControlArnUtils#parse}):
     * TagResource "is only supported for" resources that include "Access Points for general purpose buckets". Empty
     * for an ARN of no access point; AccessDenied for one of an account the caller may not act on
     * ({@link #requireCallerMayActOnAccount}), NoSuchAccessPoint for one naming none.
     */
    private Optional<S3AccessPoint> taggedAccessPoint(String resourceArn) {
        Optional<AwsArnUtils.Arn> arn = S3ControlArnUtils.parse(resourceArn)
                .filter(parsed -> AwsArnUtils.isArnFor(parsed.toString(), "s3", "accesspoint"));
        if (arn.isEmpty()) {
            return Optional.empty();
        }
        // The access point's account is the one the request acts on, as the header's is for the routes naming it.
        requireCallerMayActOnAccount(arn.get().accountId());
        return Optional.of(accessPointService.getByArn(arn.get().toString()));
    }

    /**
     * The bucket ARN a tagging route names, decoded once and parsed the one way every reader of it
     * shares: the handler here, the IAM resource the request is checked against, and the bucket
     * policy lookup. The regional form carries the account and region of the bucket it names, and
     * the global form the caller's own account, so a request naming another account's bucket acts
     * on that account's bucket, never on the caller's same-named one.
     */
    private static AwsArnUtils.Arn taggedBucketArn(String resourceArn) {
        return S3ControlArnUtils.parse(resourceArn).filter(S3ControlArnUtils::namesBucket)
                .orElseThrow(() -> new AwsException("InvalidRequest",
                        "Unsupported resource type. Only S3 bucket ARNs are supported " +
                        "(arn:aws:s3:<region>:<account>:bucket/<name> or arn:aws:s3:::<name>).", 400)); // partition-literal: AWS's message text
    }

    /**
     * S3 Control is a REST-XML protocol, so error responses must also be XML.
     * AWS S3 Control wraps errors in an {@code <ErrorResponse xmlns=...>} envelope
     * containing the inner {@code <Error>} block and a top-level {@code <RequestId>}.
     *
     * <p>References: AWS Go SDK v2 s3control error deserializer expects this wrapper;
     * bare {@code <Error>} collapses to "UnknownError" at the SDK layer.
     * See issue #557.
     */
    // Same protocol safety net as S3Controller: unhandled failures on S3 Control routes
    // must render the REST-XML error contract, not Quarkus's plain-text error page.
    @ServerExceptionMapper
    public Response mapUnhandledThrowable(Throwable t) {
        LOG.error("Unhandled exception processing S3 Control request", t);
        return xmlErrorResponse(new AwsException("InternalError",
                "We encountered an internal error. Please try again.", 500));
    }

    @ServerExceptionMapper
    public Response mapEscapedAwsException(AwsException e) {
        return xmlErrorResponse(e);
    }

    private Response xmlErrorResponse(AwsException e) {
        return xmlErrorResponse(e, null);
    }

    private Response xmlErrorResponse(AwsException e, String accessPointName) {
        String requestId = AwsRequestIds.current();
        XmlBuilder xml = new XmlBuilder()
                .raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                .start("ErrorResponse", AwsNamespaces.S3_CONTROL)
                .start("Error")
                .elem("Code", e.getErrorCode())
                .elem("Message", e.getMessage());
        // A policy refused for a statement carries the Detail locating it, as S3 Control sent it to the callers AWS's
        // evaluation suite recorded (S3BucketPolicyValidator); it travels through AwsException.extendedData.
        Object detail = e.getExtendedData() != null ? e.getExtendedData().get("Detail") : null;
        if (detail != null) {
            xml.elem("Detail", detail.toString());
        }
        if (("NoSuchAccessPoint".equals(e.getErrorCode()) || "NoSuchAccessPointPolicy".equals(e.getErrorCode()))
                && accessPointName != null && !accessPointName.isBlank()) {
            xml.elem("AccessPointName", accessPointName);
        }
        xml.elem("RequestId", requestId)
                .end("Error")
                .elem("RequestId", requestId)
                .end("ErrorResponse");
        return Response.status(e.getHttpStatus())
                .type(MediaType.APPLICATION_XML)
                .header(AMZ_REQUEST_ID, requestId)
                .header(AMZN_REQUEST_ID, requestId)
                .header(AMZ_ID_2, requestId)
                .entity(xml.build())
                .build();
    }
}

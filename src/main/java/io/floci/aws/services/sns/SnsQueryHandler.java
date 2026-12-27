package io.floci.aws.services.sns;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsNamespaces;
import io.floci.aws.core.common.AwsQueryController;
import io.floci.aws.core.common.AwsQueryLists;
import io.floci.aws.core.common.AwsQueryResponse;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.XmlBuilder;
import io.floci.aws.services.sns.model.PlatformApplication;
import io.floci.aws.services.sns.model.PlatformEndpoint;
import io.floci.aws.services.sns.model.SmsSandboxPhoneNumber;
import io.floci.aws.services.sns.model.Subscription;
import io.floci.aws.services.sns.model.Topic;
import io.floci.aws.services.sqs.model.MessageAttributeValue;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Query-protocol handler for SNS actions.
 * Receives pre-dispatched calls from {@link AwsQueryController}.
 */
@ApplicationScoped
public class SnsQueryHandler {

    private static final Logger LOG = Logger.getLogger(SnsQueryHandler.class);
    private static final String BATCH_ENTRIES = "PublishBatchRequestEntries";

    private final SnsService snsService;

    @Inject
    public SnsQueryHandler(SnsService snsService) {
        this.snsService = snsService;
    }

    public Response handle(String action, MultivaluedMap<String, String> params, String region) {
        LOG.debugv("SNS action: {0}", action);

        return switch (action) {
            case "CreateTopic" -> handleCreateTopic(params, region);
            case "DeleteTopic" -> handleDeleteTopic(params, region);
            case "ListTopics" -> handleListTopics(params, region);
            case "GetTopicAttributes" -> handleGetTopicAttributes(params, region);
            case "SetTopicAttributes" -> handleSetTopicAttributes(params, region);
            case "AddPermission" -> handleAddPermission(params, region);
            case "RemovePermission" -> handleRemovePermission(params, region);
            case "SetSMSAttributes" -> handleSetSmsAttributes(params, region);
            case "GetSMSAttributes" -> handleGetSmsAttributes(params, region);
            case "GetSMSSandboxAccountStatus" -> handleGetSmsSandboxAccountStatus();
            case "CreateSMSSandboxPhoneNumber" -> handleCreateSmsSandboxPhoneNumber(params, region);
            case "VerifySMSSandboxPhoneNumber" -> handleVerifySmsSandboxPhoneNumber(params, region);
            case "DeleteSMSSandboxPhoneNumber" -> handleDeleteSmsSandboxPhoneNumber(params, region);
            case "ListSMSSandboxPhoneNumbers" -> handleListSmsSandboxPhoneNumbers(params, region);
            case "CheckIfPhoneNumberIsOptedOut" -> handleCheckIfPhoneNumberIsOptedOut(params);
            case "ListOriginationNumbers" -> handleListOriginationNumbers(params);
            case "ListPhoneNumbersOptedOut" -> handleListPhoneNumbersOptedOut();
            case "OptInPhoneNumber" -> handleOptInPhoneNumber(params);
            case "Subscribe" -> handleSubscribe(params, region);
            case "Unsubscribe" -> handleUnsubscribe(params, region);
            case "ListSubscriptions" -> handleListSubscriptions(params, region);
            case "ListSubscriptionsByTopic" -> handleListSubscriptionsByTopic(params, region);
            case "Publish" -> handlePublish(params, region);
            case "PublishBatch" -> handlePublishBatch(params, region);
            case "GetSubscriptionAttributes" -> handleGetSubscriptionAttributes(params, region);
            case "SetSubscriptionAttributes" -> handleSetSubscriptionAttributes(params, region);
            case "ConfirmSubscription" -> handleConfirmSubscription(params, region);
            case "TagResource" -> handleTagResource(params, region);
            case "UntagResource" -> handleUntagResource(params, region);
            case "ListTagsForResource" -> handleListTagsForResource(params, region);
            case "CreatePlatformApplication" -> handleCreatePlatformApplication(params, region);
            case "DeletePlatformApplication" -> handleDeletePlatformApplication(params, region);
            case "GetPlatformApplicationAttributes" -> handleGetPlatformApplicationAttributes(params, region);
            case "SetPlatformApplicationAttributes" -> handleSetPlatformApplicationAttributes(params, region);
            case "ListPlatformApplications" -> handleListPlatformApplications(region);
            case "CreatePlatformEndpoint" -> handleCreatePlatformEndpoint(params, region);
            case "DeleteEndpoint" -> handleDeleteEndpoint(params, region);
            case "GetEndpointAttributes" -> handleGetEndpointAttributes(params, region);
            case "SetEndpointAttributes" -> handleSetEndpointAttributes(params, region);
            case "ListEndpointsByPlatformApplication" -> handleListEndpointsByPlatformApplication(params, region);
            default -> AwsQueryResponse.error("UnsupportedOperation",
                    "Operation " + action + " is not supported by SNS.", AwsNamespaces.SNS, 400);
        };
    }

    private Response handleCreateTopic(MultivaluedMap<String, String> params, String region) {
        String name = getParam(params, "Name");
        Map<String, String> attributes = extractSnsAttributes(params, "Attributes");
        Map<String, String> tags = extractSnsTags(params);
        Topic topic = snsService.createTopic(name, attributes, tags, region);

        String result = new XmlBuilder().elem("TopicArn", topic.getTopicArn()).build();
        return Response.ok(AwsQueryResponse.envelope("CreateTopic", AwsNamespaces.SNS, result)).build();
    }

    private Response handleDeleteTopic(MultivaluedMap<String, String> params, String region) {
        String topicArn = getParam(params, "TopicArn");
        try {
            snsService.deleteTopic(topicArn, region);
            return Response.ok(AwsQueryResponse.envelopeNoResult("DeleteTopic", AwsNamespaces.SNS)).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    private Response handleListTopics(MultivaluedMap<String, String> params, String region) {
        try {
            PaginatedResult<Topic> page = snsService.listTopics(getParam(params, "NextToken"), region);

            XmlBuilder xml = new XmlBuilder().start("Topics");
            for (Topic t : page.items()) {
                xml.start("member").elem("TopicArn", t.getTopicArn()).end("member");
            }
            xml.end("Topics");
            if (page.nextToken() != null) {
                xml.elem("NextToken", page.nextToken());
            }
            return Response.ok(AwsQueryResponse.envelope("ListTopics", AwsNamespaces.SNS, xml.build())).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    private Response handleGetTopicAttributes(MultivaluedMap<String, String> params, String region) {
        String topicArn = getParam(params, "TopicArn");
        try {
            Map<String, String> attrs = snsService.getTopicAttributes(topicArn, region);

            XmlBuilder xml = new XmlBuilder().start("Attributes");
            for (Map.Entry<String, String> entry : attrs.entrySet()) {
                xml.start("entry")
                   .elem("key", entry.getKey())
                   .elem("value", entry.getValue())
                   .end("entry");
            }
            xml.end("Attributes");
            return Response.ok(AwsQueryResponse.envelope("GetTopicAttributes", AwsNamespaces.SNS, xml.build())).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    private Response handleSetTopicAttributes(MultivaluedMap<String, String> params, String region) {
        String topicArn = getParam(params, "TopicArn");
        String attributeName = getParam(params, "AttributeName");
        String attributeValue = getParam(params, "AttributeValue");
        try {
            snsService.setTopicAttributes(topicArn, attributeName, attributeValue, region);
            return Response.ok(AwsQueryResponse.envelopeNoResult("SetTopicAttributes", AwsNamespaces.SNS)).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    private Response handleAddPermission(MultivaluedMap<String, String> params, String region) {
        try {
            snsService.addPermission(getParam(params, "TopicArn"), getParam(params, "Label"),
                    memberList(params, "AWSAccountId"), memberList(params, "ActionName"), region);
            return Response.ok(AwsQueryResponse.envelopeNoResult("AddPermission", AwsNamespaces.SNS)).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    private Response handleRemovePermission(MultivaluedMap<String, String> params, String region) {
        try {
            snsService.removePermission(getParam(params, "TopicArn"), getParam(params, "Label"), region);
            return Response.ok(AwsQueryResponse.envelopeNoResult("RemovePermission", AwsNamespaces.SNS)).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    private Response handleSetSmsAttributes(MultivaluedMap<String, String> params, String region) {
        Map<String, String> attributes = extractSnsAttributes(params, "attributes");
        if (attributes.isEmpty()) {
            return xmlErrorResponse("InvalidParameter", "SMS attributes are required.", 400);
        }
        snsService.setSmsAttributes(attributes, region);
        return Response.ok(AwsQueryResponse.envelopeEmptyResult("SetSMSAttributes", AwsNamespaces.SNS)).build();
    }

    private Response handleGetSmsAttributes(MultivaluedMap<String, String> params, String region) {
        List<String> names = new ArrayList<>();
        for (int i = 1; ; i++) {
            String name = getParam(params, "attributes.member." + i);
            if (name == null) {
                break;
            }
            names.add(name);
        }
        Map<String, String> attributes = snsService.getSmsAttributes(names, region);
        XmlBuilder xml = new XmlBuilder().start("attributes");
        for (Map.Entry<String, String> entry : attributes.entrySet()) {
            xml.start("entry").elem("key", entry.getKey()).elem("value", entry.getValue()).end("entry");
        }
        xml.end("attributes");
        return Response.ok(AwsQueryResponse.envelope("GetSMSAttributes", AwsNamespaces.SNS, xml.build())).build();
    }

    private Response handleGetSmsSandboxAccountStatus() {
        String result = new XmlBuilder()
                .elem("IsInSandbox", String.valueOf(snsService.isInSmsSandbox()))
                .build();
        return Response.ok(AwsQueryResponse.envelope("GetSMSSandboxAccountStatus", AwsNamespaces.SNS, result))
                .build();
    }

    private Response handleCreateSmsSandboxPhoneNumber(MultivaluedMap<String, String> params, String region) {
        try {
            snsService.createSmsSandboxPhoneNumber(getParam(params, "PhoneNumber"),
                    getParam(params, "LanguageCode"), region);
            return Response.ok(AwsQueryResponse.envelopeEmptyResult("CreateSMSSandboxPhoneNumber",
                    AwsNamespaces.SNS)).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    private Response handleVerifySmsSandboxPhoneNumber(MultivaluedMap<String, String> params, String region) {
        try {
            snsService.verifySmsSandboxPhoneNumber(getParam(params, "PhoneNumber"),
                    getParam(params, "OneTimePassword"), region);
            return Response.ok(AwsQueryResponse.envelopeEmptyResult("VerifySMSSandboxPhoneNumber",
                    AwsNamespaces.SNS)).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    private Response handleDeleteSmsSandboxPhoneNumber(MultivaluedMap<String, String> params, String region) {
        try {
            snsService.deleteSmsSandboxPhoneNumber(getParam(params, "PhoneNumber"), region);
            return Response.ok(AwsQueryResponse.envelopeEmptyResult("DeleteSMSSandboxPhoneNumber",
                    AwsNamespaces.SNS)).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    private Response handleListSmsSandboxPhoneNumbers(MultivaluedMap<String, String> params, String region) {
        try {
            PaginatedResult<SmsSandboxPhoneNumber> page = snsService.listSmsSandboxPhoneNumbers(
                    Pagination.parseMaxResults(getParam(params, "MaxResults"), "InvalidParameter"),
                    getParam(params, "NextToken"), region);
            XmlBuilder xml = new XmlBuilder().start("PhoneNumbers");
            for (SmsSandboxPhoneNumber number : page.items()) {
                xml.start("member")
                   .elem("PhoneNumber", number.getPhoneNumber())
                   .elem("Status", number.getStatus())
                   .end("member");
            }
            xml.end("PhoneNumbers");
            if (page.nextToken() != null) {
                xml.elem("NextToken", page.nextToken());
            }
            return Response.ok(AwsQueryResponse.envelope("ListSMSSandboxPhoneNumbers", AwsNamespaces.SNS,
                    xml.build())).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    private Response handleCheckIfPhoneNumberIsOptedOut(MultivaluedMap<String, String> params) {
        try {
            String result = new XmlBuilder()
                    .elem("isOptedOut", String.valueOf(snsService.isPhoneNumberOptedOut(
                            getParam(params, "phoneNumber"))))
                    .build();
            return Response.ok(AwsQueryResponse.envelope("CheckIfPhoneNumberIsOptedOut", AwsNamespaces.SNS,
                    result)).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    private Response handleListOriginationNumbers(MultivaluedMap<String, String> params) {
        try {
            PaginatedResult<String> page = snsService.listOriginationNumbers(
                    Pagination.parseMaxResults(getParam(params, "MaxResults"), "InvalidParameter"),
                    getParam(params, "NextToken"));
            XmlBuilder xml = new XmlBuilder().start("PhoneNumbers");
            page.items().forEach(number -> xml.start("member").elem("PhoneNumber", number).end("member"));
            xml.end("PhoneNumbers");
            return Response.ok(AwsQueryResponse.envelope("ListOriginationNumbers", AwsNamespaces.SNS, xml.build()))
                    .build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    private Response handleListPhoneNumbersOptedOut() {
        XmlBuilder xml = new XmlBuilder().start("phoneNumbers");
        for (String phoneNumber : snsService.listPhoneNumbersOptedOut()) {
            xml.elem("member", phoneNumber);
        }
        xml.end("phoneNumbers");
        return Response.ok(AwsQueryResponse.envelope("ListPhoneNumbersOptedOut", AwsNamespaces.SNS,
                xml.build())).build();
    }

    private Response handleOptInPhoneNumber(MultivaluedMap<String, String> params) {
        try {
            snsService.optInPhoneNumber(getParam(params, "phoneNumber"));
            return Response.ok(AwsQueryResponse.envelopeEmptyResult("OptInPhoneNumber", AwsNamespaces.SNS))
                    .build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    private Response handleSubscribe(MultivaluedMap<String, String> params, String region) {
        String topicArn = getParam(params, "TopicArn");
        String protocol = getParam(params, "Protocol");
        String endpoint = getParam(params, "Endpoint");
        Map<String, String> attributes = extractSnsAttributes(params, "Attributes");
        try {
            Subscription sub = snsService.subscribe(topicArn, protocol, endpoint, region, attributes);

            String result = new XmlBuilder().elem("SubscriptionArn", sub.getSubscriptionArn()).build();
            return Response.ok(AwsQueryResponse.envelope("Subscribe", AwsNamespaces.SNS, result)).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    private Response handleUnsubscribe(MultivaluedMap<String, String> params, String region) {
        String subscriptionArn = getParam(params, "SubscriptionArn");
        try {
            snsService.unsubscribe(subscriptionArn, region);
            return Response.ok(AwsQueryResponse.envelopeNoResult("Unsubscribe", AwsNamespaces.SNS)).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    private Response handleListSubscriptions(MultivaluedMap<String, String> params, String region) {
        try {
            return buildSubscriptionListResponse("ListSubscriptions",
                    snsService.listSubscriptions(getParam(params, "NextToken"), region));
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    private Response handleListSubscriptionsByTopic(MultivaluedMap<String, String> params, String region) {
        String topicArn = getParam(params, "TopicArn");
        try {
            return buildSubscriptionListResponse("ListSubscriptionsByTopic",
                    snsService.listSubscriptionsByTopic(topicArn, getParam(params, "NextToken"), region));
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    private Response buildSubscriptionListResponse(String action, PaginatedResult<Subscription> page) {
        XmlBuilder xml = new XmlBuilder().start("Subscriptions");
        for (Subscription s : page.items()) {
            xml.start("member")
               .elem("TopicArn", s.getTopicArn())
               .elem("Protocol", s.getProtocol())
               .elem("SubscriptionArn", s.getSubscriptionArn())
               .elem("Owner", s.getOwner() != null ? s.getOwner() : "")
               .elem("Endpoint", s.getEndpoint() != null ? s.getEndpoint() : "")
               .end("member");
        }
        xml.end("Subscriptions");
        if (page.nextToken() != null) {
            xml.elem("NextToken", page.nextToken());
        }
        return Response.ok(AwsQueryResponse.envelope(action, AwsNamespaces.SNS, xml.build())).build();
    }

    private Response handlePublish(MultivaluedMap<String, String> params, String region) {
        String topicArn = getParam(params, "TopicArn");
        String targetArn = getParam(params, "TargetArn");
        String phoneNumber = getParam(params, "PhoneNumber");
        String message = getParam(params, "Message");
        String subject = getParam(params, "Subject");
        String messageStructure = getParam(params, "MessageStructure");
        String messageGroupId = getParam(params, "MessageGroupId");
        String messageDeduplicationId = getParam(params, "MessageDeduplicationId");

        Map<String, MessageAttributeValue> attributes;
        try {
            attributes = parseMessageAttributes(params, "MessageAttributes.entry.");
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }

        try {
            String messageId = snsService.publish(topicArn, targetArn, phoneNumber, message, subject,
                    messageStructure, attributes, messageGroupId, messageDeduplicationId, region);

            String result = new XmlBuilder().elem("MessageId", messageId).build();
            return Response.ok(AwsQueryResponse.envelope("Publish", AwsNamespaces.SNS, result)).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    private Response handleCreatePlatformApplication(MultivaluedMap<String, String> params, String region) {
        String name = getParam(params, "Name");
        String platform = getParam(params, "Platform");
        Map<String, String> attributes = extractSnsAttributes(params, "Attributes");
        try {
            PlatformApplication app = snsService.createPlatformApplication(name, platform, attributes, region);
            String result = new XmlBuilder().elem("PlatformApplicationArn", app.getArn()).build();
            return Response.ok(AwsQueryResponse.envelope("CreatePlatformApplication", AwsNamespaces.SNS, result)).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    private Response handleDeletePlatformApplication(MultivaluedMap<String, String> params, String region) {
        String arn = getParam(params, "PlatformApplicationArn");
        snsService.deletePlatformApplication(arn, region);
        return Response.ok(AwsQueryResponse.envelopeNoResult("DeletePlatformApplication", AwsNamespaces.SNS)).build();
    }

    private Response handleGetPlatformApplicationAttributes(MultivaluedMap<String, String> params, String region) {
        String arn = getParam(params, "PlatformApplicationArn");
        try {
            Map<String, String> attrs = snsService.getPlatformApplicationAttributes(arn, region);
            XmlBuilder xml = new XmlBuilder().start("Attributes");
            for (Map.Entry<String, String> entry : attrs.entrySet()) {
                xml.start("entry").elem("key", entry.getKey()).elem("value", entry.getValue()).end("entry");
            }
            xml.end("Attributes");
            return Response.ok(AwsQueryResponse.envelope("GetPlatformApplicationAttributes", AwsNamespaces.SNS, xml.build())).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    private Response handleSetPlatformApplicationAttributes(MultivaluedMap<String, String> params, String region) {
        String arn = getParam(params, "PlatformApplicationArn");
        Map<String, String> attrs = extractSnsAttributes(params, "Attributes");
        try {
            snsService.setPlatformApplicationAttributes(arn, attrs, region);
            return Response.ok(AwsQueryResponse.envelopeNoResult("SetPlatformApplicationAttributes", AwsNamespaces.SNS)).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    private Response handleListPlatformApplications(String region) {
        List<PlatformApplication> apps = snsService.listPlatformApplications(region);
        XmlBuilder xml = new XmlBuilder().start("PlatformApplications");
        for (PlatformApplication app : apps) {
            xml.start("member").elem("PlatformApplicationArn", app.getArn()).start("Attributes");
            for (Map.Entry<String, String> entry : app.getAttributes().entrySet()) {
                xml.start("entry").elem("key", entry.getKey()).elem("value", entry.getValue()).end("entry");
            }
            xml.end("Attributes").end("member");
        }
        xml.end("PlatformApplications");
        return Response.ok(AwsQueryResponse.envelope("ListPlatformApplications", AwsNamespaces.SNS, xml.build())).build();
    }

    private Response handleCreatePlatformEndpoint(MultivaluedMap<String, String> params, String region) {
        String appArn = getParam(params, "PlatformApplicationArn");
        String token = getParam(params, "Token");
        String customUserData = getParam(params, "CustomUserData");
        Map<String, String> attrs = extractSnsAttributes(params, "Attributes");
        try {
            PlatformEndpoint endpoint = snsService.createPlatformEndpoint(appArn, token, customUserData, attrs, region);
            String result = new XmlBuilder().elem("EndpointArn", endpoint.getArn()).build();
            return Response.ok(AwsQueryResponse.envelope("CreatePlatformEndpoint", AwsNamespaces.SNS, result)).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    private Response handleDeleteEndpoint(MultivaluedMap<String, String> params, String region) {
        String arn = getParam(params, "EndpointArn");
        snsService.deleteEndpoint(arn, region);
        return Response.ok(AwsQueryResponse.envelopeNoResult("DeleteEndpoint", AwsNamespaces.SNS)).build();
    }

    private Response handleGetEndpointAttributes(MultivaluedMap<String, String> params, String region) {
        String arn = getParam(params, "EndpointArn");
        try {
            Map<String, String> attrs = snsService.getEndpointAttributes(arn, region);
            XmlBuilder xml = new XmlBuilder().start("Attributes");
            for (Map.Entry<String, String> entry : attrs.entrySet()) {
                xml.start("entry").elem("key", entry.getKey()).elem("value", entry.getValue()).end("entry");
            }
            xml.end("Attributes");
            return Response.ok(AwsQueryResponse.envelope("GetEndpointAttributes", AwsNamespaces.SNS, xml.build())).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    private Response handleSetEndpointAttributes(MultivaluedMap<String, String> params, String region) {
        String arn = getParam(params, "EndpointArn");
        Map<String, String> attrs = extractSnsAttributes(params, "Attributes");
        try {
            snsService.setEndpointAttributes(arn, attrs, region);
            return Response.ok(AwsQueryResponse.envelopeNoResult("SetEndpointAttributes", AwsNamespaces.SNS)).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    private Response handleListEndpointsByPlatformApplication(MultivaluedMap<String, String> params, String region) {
        String appArn = getParam(params, "PlatformApplicationArn");
        try {
            List<PlatformEndpoint> endpoints = snsService.listEndpointsByPlatformApplication(appArn, region);
            XmlBuilder xml = new XmlBuilder().start("Endpoints");
            for (PlatformEndpoint ep : endpoints) {
                xml.start("member").elem("EndpointArn", ep.getArn()).start("Attributes");
                for (Map.Entry<String, String> entry : ep.getAttributes().entrySet()) {
                    xml.start("entry").elem("key", entry.getKey()).elem("value", entry.getValue()).end("entry");
                }
                xml.end("Attributes").end("member");
            }
            xml.end("Endpoints");
            return Response.ok(AwsQueryResponse.envelope("ListEndpointsByPlatformApplication", AwsNamespaces.SNS, xml.build())).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    private Response handlePublishBatch(MultivaluedMap<String, String> params, String region) {
        String topicArn = getParam(params, "TopicArn");
        try {
            List<Map<String, Object>> entries = new ArrayList<>();
            for (AwsQueryLists.IndexedMember member
                    : AwsQueryLists.byPosition(AwsQueryLists.members(params, BATCH_ENTRIES, null))) {
                Map<String, Object> entry = new HashMap<>();
                entries.add(entry);
                if (member == null) {
                    continue;
                }
                String entryPrefix = member.prefix();
                entry.put("Id", getParam(params, entryPrefix + ".Id"));
                entry.put("Message", getParam(params, entryPrefix + ".Message"));
                entry.put("Subject", getParam(params, entryPrefix + ".Subject"));
                entry.put("MessageStructure", getParam(params, entryPrefix + ".MessageStructure"));
                entry.put("MessageGroupId", getParam(params, entryPrefix + ".MessageGroupId"));
                entry.put("MessageDeduplicationId", getParam(params, entryPrefix + ".MessageDeduplicationId"));
                Map<String, MessageAttributeValue> attributes =
                        parseMessageAttributes(params, entryPrefix + ".MessageAttributes.entry.");
                if (!attributes.isEmpty()) {
                    entry.put("MessageAttributes", attributes);
                }
            }
            if (entries.isEmpty() && !params.containsKey(BATCH_ENTRIES)) {
                entries = null;
            }
            SnsService.BatchPublishResult result = snsService.publishBatch(topicArn, entries, region);

            XmlBuilder xml = new XmlBuilder().start("Successful");
            for (String[] s : result.successful()) {
                xml.start("member").elem("Id", s[0]).elem("MessageId", s[1]).end("member");
            }
            xml.end("Successful").start("Failed");
            for (String[] f : result.failed()) {
                xml.start("member").elem("Id", f[0]).elem("Code", f[1])
                   .elem("Message", f[2]).elem("SenderFault", f[3]).end("member");
            }
            xml.end("Failed");
            return Response.ok(AwsQueryResponse.envelope("PublishBatch", AwsNamespaces.SNS, xml.build())).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    private Response handleGetSubscriptionAttributes(MultivaluedMap<String, String> params, String region) {
        String subscriptionArn = getParam(params, "SubscriptionArn");
        try {
            Map<String, String> attrs = snsService.getSubscriptionAttributes(subscriptionArn, region);
            XmlBuilder xml = new XmlBuilder().start("Attributes");
            for (Map.Entry<String, String> entry : attrs.entrySet()) {
                xml.start("entry").elem("key", entry.getKey()).elem("value", entry.getValue()).end("entry");
            }
            xml.end("Attributes");
            return Response.ok(AwsQueryResponse.envelope("GetSubscriptionAttributes", AwsNamespaces.SNS, xml.build())).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    private Response handleSetSubscriptionAttributes(MultivaluedMap<String, String> params, String region) {
        String subscriptionArn = getParam(params, "SubscriptionArn");
        String attributeName = getParam(params, "AttributeName");
        String attributeValue = getParam(params, "AttributeValue");
        try {
            snsService.setSubscriptionAttribute(subscriptionArn, attributeName, attributeValue, region);
            return Response.ok(AwsQueryResponse.envelopeNoResult("SetSubscriptionAttributes", AwsNamespaces.SNS)).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    private Response handleConfirmSubscription(MultivaluedMap<String, String> params, String region) {
        String topicArn = getParam(params, "TopicArn");
        String token = getParam(params, "Token");
        try {
            String subscriptionArn = snsService.confirmSubscription(topicArn, token, region);
            String result = new XmlBuilder().elem("SubscriptionArn", subscriptionArn).build();
            return Response.ok(AwsQueryResponse.envelope("ConfirmSubscription", AwsNamespaces.SNS, result)).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    private Response handleTagResource(MultivaluedMap<String, String> params, String region) {
        String resourceArn = getParam(params, "ResourceArn");
        Map<String, String> tags = extractSnsTags(params);
        try {
            snsService.tagResource(resourceArn, tags, region);
            return Response.ok(AwsQueryResponse.envelopeEmptyResult("TagResource", AwsNamespaces.SNS)).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    private Response handleUntagResource(MultivaluedMap<String, String> params, String region) {
        String resourceArn = getParam(params, "ResourceArn");
        List<String> tagKeys = new ArrayList<>();
        for (int i = 1; ; i++) {
            String key = getParam(params, "TagKeys.member." + i);
            if (key == null) break;
            tagKeys.add(key);
        }
        try {
            snsService.untagResource(resourceArn, tagKeys, region);
            return Response.ok(AwsQueryResponse.envelopeEmptyResult("UntagResource", AwsNamespaces.SNS)).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    private Response handleListTagsForResource(MultivaluedMap<String, String> params, String region) {
        String resourceArn = getParam(params, "ResourceArn");
        try {
            Map<String, String> tags = snsService.listTagsForResource(resourceArn, region);

            XmlBuilder xml = new XmlBuilder().start("Tags");
            for (Map.Entry<String, String> entry : tags.entrySet()) {
                xml.start("member")
                   .elem("Key", entry.getKey())
                   .elem("Value", entry.getValue())
                   .end("member");
            }
            xml.end("Tags");
            return Response.ok(AwsQueryResponse.envelope("ListTagsForResource", AwsNamespaces.SNS, xml.build())).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    // --- Helpers ---

    private Map<String, String> extractSnsAttributes(MultivaluedMap<String, String> params, String prefix) {
        Map<String, String> attrs = new HashMap<>();
        for (int i = 1; ; i++) {
            String key = getParam(params, prefix + ".entry." + i + ".key");
            String value = getParam(params, prefix + ".entry." + i + ".value");
            if (key == null) break;
            attrs.put(key, value);
        }
        return attrs;
    }

    private Map<String, String> extractSnsTags(MultivaluedMap<String, String> params) {
        Map<String, String> tags = new HashMap<>();
        for (int i = 1; ; i++) {
            String key = getParam(params, "Tags.member." + i + ".Key");
            String value = getParam(params, "Tags.member." + i + ".Value");
            if (key == null) break;
            tags.put(key, value);
        }
        return tags;
    }

    private String getParam(MultivaluedMap<String, String> params, String name) {
        return params.getFirst(name);
    }

    /** A list parameter's {@code <name>.member.N} values, in order, up to the first gap. */
    private List<String> memberList(MultivaluedMap<String, String> params, String name) {
        List<String> values = new ArrayList<>();
        for (int i = 1; ; i++) {
            String value = getParam(params, name + ".member." + i);
            if (value == null) {
                return values;
            }
            values.add(value);
        }
    }

    private Map<String, MessageAttributeValue> parseMessageAttributes(
            MultivaluedMap<String, String> params, String prefix) {
        Map<String, MessageAttributeValue> attributes = new HashMap<>();
        for (int i = 1; ; i++) {
            String name = params.getFirst(prefix + i + ".Name");
            if (name == null) break;
            attributes.put(name, SnsMessageAttributes.of(
                    params.getFirst(prefix + i + ".Value.DataType"),
                    params.getFirst(prefix + i + ".Value.StringValue"),
                    params.getFirst(prefix + i + ".Value.BinaryValue")));
        }
        return attributes;
    }

    Response xmlErrorResponse(String code, String message, int status) {
        return AwsQueryResponse.error(code, message, AwsNamespaces.SNS, status);
    }

    /** The error {@code e} raises, with the members its shape declares beyond the message. */
    Response xmlErrorResponse(AwsException e) {
        Map<String, String> members = new TreeMap<>();
        if (e.getExtendedData() != null) {
            e.getExtendedData().forEach((name, value) -> members.put(name, String.valueOf(value)));
        }
        return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.SNS, e.getHttpStatus(),
                members);
    }
}

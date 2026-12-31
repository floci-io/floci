package io.floci.aws.services.marketplace;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

@ApplicationScoped
public class MarketplaceDiscoveryService implements Resettable {
    private static final Set<String> REGIONS = Set.of("us-east-1", "us-west-2", "eu-west-1"); // partition-literal: AWS Marketplace is commercial-only and AWS pins its APIs to these regions
    private static final Set<String> FACET_TYPES = Set.of("AVERAGE_CUSTOMER_RATING", "CATEGORY", "PUBLISHER", "FULFILLMENT_OPTION_TYPE", "PRICING_MODEL", "PRICING_UNIT", "DEPLOYED_ON_AWS", "NUMBER_OF_PRODUCTS");
    private static final Set<String> SEARCH_FILTER_TYPES = Set.of("MIN_AVERAGE_CUSTOMER_RATING", "MAX_AVERAGE_CUSTOMER_RATING", "CATEGORY", "PUBLISHER", "FULFILLMENT_OPTION_TYPE", "PRICING_MODEL", "PRICING_UNIT", "DEPLOYED_ON_AWS", "NUMBER_OF_PRODUCTS");
    private static final String DEFAULT_LOCALE = "en-US";
    private static final Set<String> ENGLISH_LOCALES = Set.of("en", "en-us");
    private static final Set<String> TRANSLATED_LOCALES = Set.of("fr", "es", "ko", "ja");
    private final ObjectMapper mapper;
    private final AccountAwareStorageBackend<JsonNode> entities;

    @Inject
    public MarketplaceDiscoveryService(ObjectMapper mapper, StorageFactory factory) {
        this(mapper, factory.create("marketplace", "marketplace-entities.json",
                new TypeReference<Map<String, JsonNode>>() {}));
    }

    MarketplaceDiscoveryService(ObjectMapper mapper, AccountAwareStorageBackend<JsonNode> entities) {
        this.mapper = mapper;
        this.entities = entities;
    }

    public ObjectNode getProduct(JsonNode request, String region) {
        validateRegion(region); String id = id(request, "productId"); JsonNode entity = find(region, id, "Product");
        return product(entity);
    }

    public ObjectNode batchGetProduct(JsonNode request, String region) {
        MarketplaceDiscoveryRequestShapes.check("BatchGetProduct", request);
        return batch(request, region, "productId", "Product", "products", entry -> getProduct(entry, region));
    }

    public ObjectNode batchGetOffer(JsonNode request, String region) {
        MarketplaceDiscoveryRequestShapes.check("BatchGetOffer", request);
        return batch(request, region, "offerId", "Offer", "offers", entry -> getOffer(entry, region));
    }

    /**
     * Runs {@code get} on each entry of the request. An ID the catalog holds no {@code kind} for is listed under
     * {@code errors} as not found, and one whose entity names another the catalog does not hold as an internal error.
     */
    private ObjectNode batch(JsonNode request, String region, String idField, String kind, String resultField,
                             Function<JsonNode, ObjectNode> get) {
        JsonNode entries = request.path("requests");
        Set<String> ids = new LinkedHashSet<>();
        for (JsonNode entry : entries) {
            requireLocale(entry);
            if (!ids.add(id(entry, idField))) {
                throw validation(idField + " values must be unique within a request.");
            }
        }
        ObjectNode out = mapper.createObjectNode();
        ArrayNode found = out.putArray(resultField);
        ArrayNode errors = out.putArray("errors");
        for (JsonNode entry : entries) {
            try {
                found.add(get.apply(entry).put("locale", DEFAULT_LOCALE));
            } catch (AwsException e) {
                if (!"ResourceNotFoundException".equals(e.getErrorCode())) {
                    throw e;
                }
                String id = id(entry, idField);
                errors.addObject().put("identifier", id)
                        .put("code", holds(region, id, kind) ? "INTERNAL_SERVICE_ERROR" : "RESOURCE_NOT_FOUND")
                        .put("message", e.getMessage());
            }
        }
        return out;
    }

    private boolean holds(String region, String id, String kind) {
        try {
            find(region, id, kind);
            return true;
        } catch (AwsException e) {
            return false;
        }
    }

    /**
     * Lists what the catalog holds of the requested attribute types: the trust center a product names. Nothing here
     * stores the other types, and a type that does not apply to a listing has no results.
     */
    public ObjectNode listListingAttributes(JsonNode request, String region) {
        validateRegion(region);
        MarketplaceDiscoveryRequestShapes.check("ListListingAttributes", request);
        requireLocale(request);
        boolean sources = request.path("attributeTypes").valueStream()
                .anyMatch(type -> "TRUST_CENTER_SOURCE".equals(JsonNodes.asText(type)));
        JsonNode trustCenter = details(find(region, id(request, "listingId"), "Product")).path("TrustCenter");
        List<JsonNode> attributes = new ArrayList<>();
        if (sources && trustCenter.hasNonNull("Url")) {
            String provider = JsonNodes.asText(trustCenter.path("Provider"), "Other");
            ObjectNode attribute = mapper.createObjectNode();
            attribute.putObject("trustCenterSource").put("contentType", "LINK")
                    .put("value", JsonNodes.asText(trustCenter.path("Url")))
                    .put("displayName", provider).put("provider", provider.toUpperCase(Locale.ROOT));
            attributes.add(attribute);
        }
        return page("listingAttributes", attributes, request, 25, 100).put("locale", DEFAULT_LOCALE);
    }

    public ObjectNode getPrincipalOffer(JsonNode request, String region) {
        validateRegion(region);
        MarketplaceDiscoveryRequestShapes.check("GetPrincipalOffer", request);
        requireLocale(request);
        String id = id(request, "principalOfferId");
        JsonNode entity = find(region, id, "PrincipalOffer");
        ObjectNode details = details(entity);
        ObjectNode out = mapper.createObjectNode();
        out.put("locale", DEFAULT_LOCALE);
        out.put("principalOfferId", id);
        out.put("catalog", "AWSMarketplace");
        out.put("principalOfferName", title(entity));
        out.put("agreementProposalId", string(details, "AgreementProposalId", id));
        out.set("sellerOfRecord", seller(details));
        out.set("badges", mapper.createArrayNode());
        return out;
    }

    public ObjectNode getPrincipalOfferTerms(JsonNode request, String region) {
        validateRegion(region);
        MarketplaceDiscoveryRequestShapes.check("GetPrincipalOfferTerms", request);
        requireLocale(request);
        JsonNode terms = details(find(region, id(request, "principalOfferId"), "PrincipalOffer")).get("Terms");
        return page("terms", nodes(terms), request, 10, 25).put("locale", DEFAULT_LOCALE);
    }

    public ObjectNode getListing(JsonNode request, String region) {
        validateRegion(region); String id = id(request, "listingId"); JsonNode entity = find(region, id, "Product");
        ObjectNode details = details(entity); ObjectNode out = mapper.createObjectNode();
        out.put("listingId", id); out.put("listingName", title(entity)); out.put("catalog", "AWSMarketplace");
        out.put("shortDescription", string(details, "ShortDescription", "Local AWS Marketplace listing"));
        out.put("longDescription", string(details, "LongDescription", JsonNodes.asText(out.path("shortDescription"))));
        out.put("logoThumbnailUrl", string(details, "LogoUrl", "https://example.invalid/marketplace/" + id + ".png"));
        out.set("publisher", seller(details)); out.set("associatedEntities", array(productAssociation(entity)));
        out.set("badges", mapper.createArrayNode()); out.set("categories", categories(details)); out.set("fulfillmentOptionSummaries", fulfillmentSummaries(details));
        out.set("highlights", stringArray(details.get("Highlights"))); out.set("pricingModels", pricingModels(details)); out.set("pricingUnits", pricingUnits(details));
        out.set("promotionalMedia", mapper.createArrayNode()); out.set("resources", mapper.createArrayNode()); out.set("sellerEngagements", mapper.createArrayNode()); out.set("useCases", mapper.createArrayNode());
        out.set("reviewSummary", mapper.createObjectNode().set("reviewSourceSummaries", mapper.createArrayNode())); return out;
    }

    public ObjectNode getOffer(JsonNode request, String region) {
        validateRegion(region); String id=id(request,"offerId"); JsonNode e=find(region,id,"Offer"); ObjectNode d=details(e); ObjectNode out=mapper.createObjectNode();
        out.put("offerId",id); out.put("catalog","AWSMarketplace"); out.put("offerName",title(e)); out.put("agreementProposalId",string(d,"AgreementProposalId",id));
        out.set("sellerOfRecord",seller(d)); out.set("associatedEntities", offerAssociations(d, region)); out.set("pricingModel", pricingModel(d)); out.set("badges",mapper.createArrayNode()); return out;
    }

    public ObjectNode getOfferSet(JsonNode request, String region) {
        validateRegion(region);
        String id = id(request, "offerSetId");
        JsonNode entity = find(region, id, "OfferSet");
        ObjectNode details = details(entity);
        ObjectNode out = mapper.createObjectNode();
        out.put("offerSetId", id);
        out.put("catalog", "AWSMarketplace");
        out.put("offerSetName", title(entity));
        out.set("sellerOfRecord", seller(details));
        out.set("badges", mapper.createArrayNode());
        out.set("associatedEntities", offerSetAssociations(details, region));
        return out;
    }

    public ObjectNode getOfferTerms(JsonNode request,String region){
        validateRegion(region);
        JsonNode offer = find(region, id(request,"offerId"), "Offer");
        ObjectNode details = details(offer);
        JsonNode terms = details.has("OfferTerms") ? details.get("OfferTerms") : details.get("Terms");
        return page("offerTerms", nodes(terms), request, 10, 25);
    }
    public ObjectNode listFulfillmentOptions(JsonNode request,String region){
        validateRegion(region); JsonNode e=find(region,id(request,"productId"),"Product"); ObjectNode d=details(e);
        List<JsonNode> options = new ArrayList<>();
        if ("SAAS".equals(JsonNodes.asText(d.path("FulfillmentType"), "SAAS"))) {
            ObjectNode saas = mapper.createObjectNode();
            ObjectNode value = saas.putObject("saasFulfillmentOption");
            value.put("fulfillmentOptionId", "fo-" + JsonNodes.asText(e.path("EntityId")));
            value.put("fulfillmentOptionType", "SAAS");
            value.put("fulfillmentOptionDisplayName", "SaaS");
            if (d.hasNonNull("FulfillmentUrl")) {
                value.put("fulfillmentUrl", JsonNodes.asText(d.path("FulfillmentUrl")));
            }
            if (d.hasNonNull("UsageInstructions")) {
                value.put("usageInstructions", JsonNodes.asText(d.path("UsageInstructions")));
            }
            options.add(saas);
        }
        return page("fulfillmentOptions", options, request, 25, 50);
    }

    public ObjectNode listPurchaseOptions(JsonNode request,String region){
        validateRegion(region);
        JsonNode filters = request.get("filters");
        if (filters != null && (!filters.isArray() || filters.isEmpty() || filters.size() > 10)) {
            throw validation("filters must contain between 1 and 10 values.");
        }
        if (!hasFilter(filters, "PRODUCT_ID") && !hasFilter(filters, "VISIBILITY_SCOPE")) {
            throw validation("At least one PRODUCT_ID or VISIBILITY_SCOPE filter is required.");
        }
        List<JsonNode> out=new ArrayList<>(); for(JsonNode e:entities.scan(key -> true)){String type=JsonNodes.asText(e.path("EntityType"));if(type.contains("Offer")&&!type.contains("OfferSet")&&matchesPurchase(e,filters,region)){
            out.add(purchaseSummary(e,region));
        }else if(type.contains("OfferSet")&&matchesPurchase(e,filters,region)){
            out.add(purchaseSummary(e,region));
        }}
        return page("purchaseOptions",out,request,25,100);
    }

    public ObjectNode searchListings(JsonNode request,String region){
        validateRegion(region);
        validateSearchRequest(request);
        List<JsonNode> list = matchingListings(request, region);
        List<JsonNode> publicListings = new ArrayList<>();
        for (JsonNode listing : list) {
            ObjectNode publicListing = (ObjectNode) listing.deepCopy();
            publicListing.remove(List.of("_deployedOnAws", "_numberOfProducts"));
            publicListings.add(publicListing);
        }
        ObjectNode response = page("listingSummaries", publicListings, request, 25, 100);
        response.put("totalResults", list.size());
        return response;
    }

    public ObjectNode searchFacets(JsonNode request,String region){
        validateRegion(region); validateSearchRequest(request); List<JsonNode> found=matchingListings(request, region);
        Set<String> requested=new LinkedHashSet<>();JsonNode types=request.get("facetTypes");
        if(types!=null){if(!types.isArray()||types.size()>30){
            throw validation("facetTypes must contain at most 30 values.");
        }for(JsonNode n:types){String type=JsonNodes.asText(n);if(!FACET_TYPES.contains(type)){
            throw validation("Unsupported facet type: "+type);
        }requested.add(type);}}
        if(requested.isEmpty()){
            requested.addAll(FACET_TYPES);
        }
        List<FacetValue> allFacets = new ArrayList<>();
        for (String type : requested) {
            for (JsonNode value : facets(type, found)) {
                allFacets.add(new FacetValue(type, value));
            }
        }
        int offset = token(JsonNodes.asText(request.path("nextToken"), null));
        if (offset > allFacets.size()) {
            throw validation("nextToken is invalid.");
        }
        int end = Math.min(allFacets.size(), offset + 100);
        ObjectNode map = mapper.createObjectNode();
        for (int i = offset; i < end; i++) {
            FacetValue facet = allFacets.get(i);
            ArrayNode values = map.withArray(facet.type());
            values.add(facet.value().deepCopy());
        }
        ObjectNode out = mapper.createObjectNode();
        out.put("totalResults", found.size());
        out.set("listingFacets", map);
        if (end < allFacets.size()) {
            out.put("nextToken", Integer.toString(end));
        }
        return out;
    }

    private List<JsonNode> matchingListings(JsonNode request, String region) {
        String text=JsonNodes.asText(request.path("searchText"), "").toLowerCase(Locale.ROOT);List<JsonNode> list=new ArrayList<>();
        for(JsonNode e:entities.scan(key -> true)){if(!isProduct(e)){
            continue;
        }ObjectNode summary=listingSummary(e);
        ObjectNode entityDetails = details(e);
        if(!text.isBlank()&&!summary.toString().toLowerCase(Locale.ROOT).contains(text)){
            continue;
        }if(!matchesSearch(summary, entityDetails, request.get("filters"))){
            continue;
        }
        summary.put("_deployedOnAws", JsonNodes.asText(entityDetails.path("DeployedOnAws"), "DEPLOYED"));
        summary.put("_numberOfProducts", JsonNodes.asInt(entityDetails.path("NumberOfProducts"), 1));
        list.add(summary);}
        String sortBy = JsonNodes.asText(request.path("sortBy"), "RELEVANCE");
        Comparator<JsonNode> comparator = "AVERAGE_CUSTOMER_RATING".equals(sortBy)
                ? Comparator.comparingDouble(MarketplaceDiscoveryService::averageRating)
                : Comparator.comparing(n -> JsonNodes.asText(n.path("listingName")));
        list.sort(comparator);
        String sortOrder = JsonNodes.asText(request.path("sortOrder"), "AVERAGE_CUSTOMER_RATING".equals(sortBy) ? "DESCENDING" : "ASCENDING");
        if ("DESCENDING".equals(sortOrder)) {
            Collections.reverse(list);
        }
        return list;
    }

    private ObjectNode product(JsonNode entity) {
        ObjectNode details = details(entity);
        ObjectNode out = mapper.createObjectNode();
        out.put("productId", JsonNodes.asText(entity.path("EntityId")));
        out.put("catalog", "AWSMarketplace");
        out.put("productName", title(entity));
        out.set("manufacturer", seller(details));
        out.put("deployedOnAws", JsonNodes.asText(details.path("DeployedOnAws"), "DEPLOYED"));
        out.put("shortDescription", string(details, "ShortDescription", "Local AWS Marketplace product"));
        out.put("longDescription", string(details, "LongDescription", JsonNodes.asText(out.path("shortDescription"))));
        out.put("logoThumbnailUrl", string(details, "LogoUrl",
                "https://example.invalid/marketplace/" + JsonNodes.asText(entity.path("EntityId")) + ".png"));
        out.set("fulfillmentOptionSummaries", fulfillmentSummaries(details));
        out.set("categories", categories(details));
        out.set("highlights", stringArray(details.get("Highlights")));
        out.set("promotionalMedia", mapper.createArrayNode());
        out.set("resources", mapper.createArrayNode());
        out.set("sellerEngagements", mapper.createArrayNode());
        return out;
    }
    private ObjectNode listingSummary(JsonNode e){ObjectNode p=product(e);ObjectNode d=details(e);ObjectNode out=mapper.createObjectNode();out.put("listingId",JsonNodes.asText(p.path("productId")));out.put("listingName",JsonNodes.asText(p.path("productName")));out.set("publisher",p.path("manufacturer").deepCopy());out.set("fulfillmentOptionSummaries",p.path("fulfillmentOptionSummaries").deepCopy());out.put("catalog","AWSMarketplace");out.put("shortDescription",JsonNodes.asText(p.path("shortDescription")));out.put("logoThumbnailUrl",JsonNodes.asText(p.path("logoThumbnailUrl")));out.set("categories",p.path("categories").deepCopy());out.set("badges",mapper.createArrayNode());ObjectNode review=mapper.createObjectNode();ArrayNode sources=review.putArray("reviewSourceSummaries");if(d.hasNonNull("AverageCustomerRating")){sources.addObject().put("sourceName","AWS Marketplace").put("sourceId","AWS_MARKETPLACE").put("averageRating",JsonNodes.asText(d.path("AverageCustomerRating"))).put("totalReviews",JsonNodes.asInt(d.path("TotalReviews"), 0));}out.set("reviewSummary",review);out.set("pricingModels",pricingModels(d));out.set("pricingUnits",pricingUnits(d));out.set("associatedEntities",array(productAssociation(e)));return out;}
    private ObjectNode purchaseSummary(JsonNode e,String region){ObjectNode d=details(e);boolean set=JsonNodes.asText(e.path("EntityType")).contains("OfferSet");ObjectNode out=mapper.createObjectNode().put("purchaseOptionId",JsonNodes.asText(e.path("EntityId"))).put("catalog","AWSMarketplace").put("purchaseOptionType",purchaseOptionType(e)).put("purchaseOptionName",title(e));out.set("sellerOfRecord",seller(d));out.set("badges",mapper.createArrayNode());ArrayNode a=set?offerSetAssociations(d,region):mapper.createArrayNode();if(!set){String productId=JsonNodes.asText(d.path("ProductId"), null);if(productId!=null){ObjectNode rel=mapper.createObjectNode();rel.set("product",productInfo(find(region,productId,"Product")));rel.set("offer",offerInfo(e));a.add(rel);}}out.set("associatedEntities",a);return out;}
    private ArrayNode offerAssociations(JsonNode d,String region){ArrayNode a=mapper.createArrayNode();String pid=JsonNodes.asText(d.path("ProductId"), null);if(pid!=null){ObjectNode r=mapper.createObjectNode();r.set("product",productInfo(find(region,pid,"Product")));a.add(r);}return a;}
    private ArrayNode offerSetAssociations(JsonNode d,String region){ArrayNode out=mapper.createArrayNode();JsonNode pairs=d.get("Offers");if(pairs!=null&&pairs.isArray()){
        for(JsonNode pair:pairs){String pid=JsonNodes.asText(pair.path("ProductId"), null),oid=JsonNodes.asText(pair.path("OfferId"), null);if(pid!=null&&oid!=null){ObjectNode r=mapper.createObjectNode();r.set("product",productInfo(find(region,pid,"Product")));r.set("offer",offerInfo(find(region,oid,"Offer")));out.add(r);}}
    }return out;}
    private ObjectNode productAssociation(JsonNode entity) {
        ObjectNode association = mapper.createObjectNode();
        association.set("product", productInfo(entity));
        return association;
    }

    private ObjectNode productInfo(JsonNode e){ObjectNode d=details(e);ObjectNode o=mapper.createObjectNode().put("productId",JsonNodes.asText(e.path("EntityId"))).put("productName",title(e));o.set("manufacturer",seller(d));return o;}
    private ObjectNode offerInfo(JsonNode e){ObjectNode d=details(e);ObjectNode o=mapper.createObjectNode().put("offerId",JsonNodes.asText(e.path("EntityId"))).put("offerName",title(e));o.set("sellerOfRecord",seller(d));return o;}
    private ObjectNode seller(JsonNode d){String name=string(d,"SellerName",string(d,"Manufacturer","Local seller"));return mapper.createObjectNode().put("sellerProfileId",string(d,"SellerProfileId","seller-local")).put("displayName",name);}
    private ArrayNode fulfillmentSummaries(JsonNode d){ArrayNode a=mapper.createArrayNode();JsonNode existing=d.get("FulfillmentOptionSummaries");if(existing!=null&&existing.isArray()){
        return (ArrayNode)existing.deepCopy();
    }a.addObject().put("fulfillmentOptionType",JsonNodes.asText(d.path("FulfillmentType"), "SAAS")).put("displayName",JsonNodes.asText(d.path("FulfillmentType"), "SaaS"));return a;}
    private ArrayNode categories(JsonNode d){ArrayNode a=mapper.createArrayNode();JsonNode n=d.get("Categories");if(n!=null&&n.isArray()){
        for(JsonNode v:n){if(v.isObject()){
    a.add(v.deepCopy());
}else {
    a.addObject().put("categoryId",JsonNodes.asText(v)).put("displayName",JsonNodes.asText(v));
}}
    }return a;}
    private ArrayNode pricingModels(JsonNode d){JsonNode n=d.get("PricingModels");if(n!=null&&n.isArray()){
        return (ArrayNode)n.deepCopy();
    }ArrayNode a=mapper.createArrayNode();a.addObject().put("pricingModelType",JsonNodes.asText(d.path("PricingModel"), "FREE")).put("displayName",JsonNodes.asText(d.path("PricingModel"), "Free"));return a;}
    private ArrayNode pricingUnits(JsonNode d){JsonNode n=d.get("PricingUnits");return n!=null&&n.isArray()?(ArrayNode)n.deepCopy():mapper.createArrayNode();}
    private ObjectNode pricingModel(JsonNode d){JsonNode n=d.get("PricingModel");if(n!=null&&n.isObject()){
        return (ObjectNode)n.deepCopy();
    }String value=n!=null&&n.isString()?JsonNodes.asText(n):"FREE";return mapper.createObjectNode().put("pricingModelType",value).put("displayName",value);}
    private ArrayNode facets(String type,List<JsonNode> listings){Map<String,Integer> counts=new LinkedHashMap<>();for(JsonNode l:listings){if("PUBLISHER".equals(type)){
        counts.merge(JsonNodes.asText(l.path("publisher").path("displayName"), "Local seller"),1,Integer::sum);
    }else if("CATEGORY".equals(type)){
        l.path("categories").forEach(v->counts.merge(JsonNodes.asText(v.path("categoryId")),1,Integer::sum));
    }else if("FULFILLMENT_OPTION_TYPE".equals(type)){
        l.path("fulfillmentOptionSummaries").forEach(v->counts.merge(JsonNodes.asText(v.path("fulfillmentOptionType")),1,Integer::sum));
    }else if("PRICING_MODEL".equals(type)){
        l.path("pricingModels").forEach(v->counts.merge(JsonNodes.asText(v.path("pricingModelType")),1,Integer::sum));
    }else if("PRICING_UNIT".equals(type)){
        l.path("pricingUnits").forEach(v->counts.merge(JsonNodes.asText(v.path("pricingUnitType")),1,Integer::sum));
    }else if("DEPLOYED_ON_AWS".equals(type)){
        counts.merge(JsonNodes.asText(l.path("_deployedOnAws"), "DEPLOYED"),1,Integer::sum);
    }else if("NUMBER_OF_PRODUCTS".equals(type)){
        counts.merge(JsonNodes.asText(l.path("_numberOfProducts"), "1"),1,Integer::sum);
    }}ArrayNode a=mapper.createArrayNode();counts.forEach((v,c)->a.addObject().put("value",v).put("displayName",v).put("count",c));return a;}
    private void validateSearchRequest(JsonNode request) {
        String searchText = JsonNodes.asText(request.path("searchText"), null);
        if (searchText != null && (searchText.isBlank() || searchText.length() > 512)) {
            throw validation("searchText must contain between 1 and 512 characters.");
        }
        String sortBy = JsonNodes.asText(request.path("sortBy"), null); if (sortBy != null && !Set.of("RELEVANCE", "AVERAGE_CUSTOMER_RATING").contains(sortBy)) {
            throw validation("Unsupported sortBy value.");
        }
        String sortOrder = JsonNodes.asText(request.path("sortOrder"), null); if (sortOrder != null && !Set.of("ASCENDING", "DESCENDING").contains(sortOrder)) {
            throw validation("Unsupported sortOrder value.");
        }
        JsonNode filters=request.get("filters"); if(filters!=null){if(!filters.isArray()||filters.isEmpty()||filters.size()>30){
            throw validation("filters must contain between 1 and 30 values.");
        }for(JsonNode f:filters){String type=JsonNodes.asText(f.path("filterType"));if(!SEARCH_FILTER_TYPES.contains(type)){
            throw validation("Unsupported search filter: "+type);
        }
            JsonNode values = f.get("filterValues");
            if (values == null || !values.isArray() || values.isEmpty() || values.size() > 30) {
                throw validation("filterValues must contain between 1 and 30 values.");
            }
            for (JsonNode value : values) {
                if (!value.isString() || JsonNodes.asText(value).length() < 1 || JsonNodes.asText(value).length() > 128
                        || !JsonNodes.asText(value).matches("[\\w\\-.]+")) {
                    throw validation("filterValues entries must match [\\w\\-.]+ and be 1 to 128 characters.");
                }
            }
        }}
    }

    private boolean matchesSearch(JsonNode s, JsonNode details, JsonNode filters){if(filters==null||!filters.isArray()){
        return true;
    }for(JsonNode f:filters){String t=JsonNodes.asText(f.path("filterType"));JsonNode vals=f.path("filterValues");boolean ok=false;if("MIN_AVERAGE_CUSTOMER_RATING".equals(t)||"MAX_AVERAGE_CUSTOMER_RATING".equals(t)){if(vals.size()!=1){
        throw validation("Rating filters accept exactly one value.");
    }double wanted=rating(vals.get(0));double actual=averageRating(s);ok="MIN_AVERAGE_CUSTOMER_RATING".equals(t)?actual>=wanted:actual<=wanted;}else{for(JsonNode v:vals){String w=JsonNodes.asText(v);if("CATEGORY".equals(t)){
        for (JsonNode c : s.path("categories")) {
                ok |= w.equals(JsonNodes.asText(c.path("categoryId")));
            }
    }else if("PUBLISHER".equals(t)){
        ok|=w.equals(JsonNodes.asText(s.path("publisher").path("displayName")));
    }else if("PRICING_MODEL".equals(t)){
        for (JsonNode p : s.path("pricingModels")) {
                ok |= w.equals(JsonNodes.asText(p.path("pricingModelType")));
            }
    }else if("PRICING_UNIT".equals(t)){
        for (JsonNode p : s.path("pricingUnits")) {
                ok |= w.equals(JsonNodes.asText(p.path("pricingUnitType")));
            }
    }else if("FULFILLMENT_OPTION_TYPE".equals(t)){
        for (JsonNode p : s.path("fulfillmentOptionSummaries")) {
                ok |= w.equals(JsonNodes.asText(p.path("fulfillmentOptionType")));
            }
    }else if("DEPLOYED_ON_AWS".equals(t)){
        ok |= w.equals(JsonNodes.asText(details.path("DeployedOnAws"), "DEPLOYED"));
    }else if("NUMBER_OF_PRODUCTS".equals(t)){
        ok |= w.equals(JsonNodes.asText(details.path("NumberOfProducts"), "1"));
    }}}if(!ok){
        return false;
    }}return true;}
    private static double rating(JsonNode value){try{double rating=Double.parseDouble(JsonNodes.asText(value));if(rating<0.0d||rating>5.0d){
        throw new NumberFormatException();
    }return rating;}catch(NumberFormatException e){throw validation("Customer rating filters must be between 0.0 and 5.0.");}}
    private static double averageRating(JsonNode listing){JsonNode sources=listing.path("reviewSummary").path("reviewSourceSummaries");if(!sources.isArray()||sources.isEmpty()){
        return 0.0d;
    }try{return Double.parseDouble(JsonNodes.asText(sources.get(0).path("averageRating"), "0"));}catch(NumberFormatException e){return 0.0d;}}
    private boolean matchesPurchase(JsonNode entity, JsonNode filters, String region) {
        if (filters == null || !filters.isArray()) {
            return true;
        }
        ObjectNode details = details(entity);
        for (JsonNode filter : filters) {
            String type = JsonNodes.asText(filter.path("filterType"));
            JsonNode values = filter.path("filterValues");
            if (values == null || !values.isArray() || values.isEmpty() || values.size() > 10) {
                throw validation("Purchase option filterValues must contain between 1 and 10 values.");
            }
            for (JsonNode value : values) {
                if (!value.isString() || JsonNodes.asText(value).length() < 1 || JsonNodes.asText(value).length() > 255
                        || !JsonNodes.asText(value).matches("[\\w\\-]+")) {
                    throw validation(
                            "Purchase option filterValues entries must match [\\w\\-]+ and be 1 to 255 characters.");
                }
            }
            String actual = switch (type) {
                case "PRODUCT_ID" -> JsonNodes.asText(details.path("ProductId"));
                case "SELLER_OF_RECORD_PROFILE_ID" -> JsonNodes.asText(seller(details).path("sellerProfileId"));
                case "PURCHASE_OPTION_TYPE" -> purchaseOptionType(entity);
                case "VISIBILITY_SCOPE" -> JsonNodes.asText(details.path("VisibilityScope"), "PUBLIC");
                case "AVAILABILITY_STATUS" -> JsonNodes.asText(details.path("AvailabilityStatus"), "AVAILABLE");
                default -> throw validation("Unsupported purchase option filter: " + type);
            };
            boolean matches = false;
            for (JsonNode value : values) {
                matches |= JsonNodes.asText(value).equals(actual);
            }
            if (!matches) {
                return false;
            }
        }
        return true;
    }
    private static boolean hasFilter(JsonNode filters,String name){if(filters!=null&&filters.isArray()){
        for (JsonNode f : filters) {
            if (name.equals(JsonNodes.asText(f.path("filterType")))) {
                return true;
            }
        }
    }return false;}
    private JsonNode find(String region,String id,String kind){for(JsonNode e:entities.scan(key -> true)){String t=JsonNodes.asText(e.path("EntityType"));boolean match=switch(kind){case "Product"->isProduct(e);case "OfferSet"->t.contains("OfferSet");case "PrincipalOffer"->isPrincipalOffer(e);case "Offer"->t.contains("Offer")&&!t.contains("OfferSet")&&!isPrincipalOffer(e);default->false;};if(match&&id.equals(JsonNodes.asText(e.path("EntityId")))){
        return e;
    }}throw notFound(kind,id);}
    private static boolean isPrincipalOffer(JsonNode entity) {
        return JsonNodes.asText(entity.path("EntityType")).startsWith("PrincipalOffer");
    }

    private static String purchaseOptionType(JsonNode entity) {
        if (isPrincipalOffer(entity)) {
            return "PRINCIPAL_OFFER";
        }
        return JsonNodes.asText(entity.path("EntityType")).contains("OfferSet") ? "OFFERSET" : "OFFER";
    }

    private static boolean isProduct(JsonNode e){String t=JsonNodes.asText(e.path("EntityType"));return t.contains("Product")&&!t.contains("Offer");}
    private ObjectNode details(JsonNode e){JsonNode d=e.get("DetailsDocument");return d!=null&&d.isObject()?(ObjectNode)d.deepCopy():mapper.createObjectNode();}
    private static String title(JsonNode e){JsonNode d=e.path("DetailsDocument");for (String k : List.of("ProductTitle", "Name", "Title", "OfferName", "OfferSetName")) {
        if (d.hasNonNull(k) && !JsonNodes.asText(d.path(k)).isBlank()) {
            return JsonNodes.asText(d.path(k));
        }
    }return JsonNodes.asText(e.path("EntityIdentifier"), JsonNodes.asText(e.path("EntityId")));}
    private static String string(JsonNode n,String field,String fallback){return n.hasNonNull(field)&&!JsonNodes.asText(n.path(field)).isBlank()?JsonNodes.asText(n.path(field)):fallback;}
    private ArrayNode stringArray(JsonNode n){if(n!=null&&n.isArray()){
        return (ArrayNode)n.deepCopy();
    }return mapper.createArrayNode();}
    private ArrayNode array(JsonNode n){ArrayNode a=mapper.createArrayNode();a.add(n);return a;}
    private static List<JsonNode> nodes(JsonNode n){List<JsonNode> out=new ArrayList<>();if(n!=null&&n.isArray()){
        n.forEach(out::add);
    }return out;}
    private ObjectNode page(String field, List<JsonNode> values, JsonNode request, int defaultSize, int maxAllowed) {
        Integer requested = request.path("maxResults").isInt()
                ? JsonNodes.asInt(request.path("maxResults"), 0) : null;
        int max = Pagination.validatePageSize(requested, defaultSize, maxAllowed, "ValidationException",
                "maxResults must be between 1 and " + maxAllowed + ".");
        int offset = token(JsonNodes.asText(request.path("nextToken"), null));
        if (offset > values.size()) {
            throw validation("nextToken is invalid.");
        }
        int end = Math.min(values.size(), offset + max);
        ObjectNode out = mapper.createObjectNode();
        ArrayNode items = out.putArray(field);
        values.subList(offset, end).forEach(value -> items.add(value.deepCopy()));
        if (end < values.size()) {
            out.put("nextToken", Integer.toString(end));
        }
        return out;
    }
    private static int token(String v){if(v==null||v.isBlank()){
        return 0;
    }try{int n=Integer.parseInt(v);if(n<0){
        throw new NumberFormatException();
    }return n;}catch(NumberFormatException e){throw validation("nextToken is invalid.");}}
    private static String id(JsonNode r,String f){String v=JsonNodes.asText(r.path(f), null);if(v==null||v.isBlank()||v.length()>255||!v.matches("[\\w-]+")){
        throw validation(f+" is required and must match [\\w-]+.");
    }return v;}
    /**
     * Checks a request's locale: at most two tags, the first one supported unless the second falls back to English.
     * The catalog holds no translations, so the content returned is always in the default locale.
     */
    private static void requireLocale(JsonNode request) {
        if (!request.hasNonNull("locale")) {
            return;
        }
        String locale = JsonNodes.asText(request.path("locale"));
        String[] tags = locale.toLowerCase(Locale.ROOT).split("\\s*,\\s*", -1);
        boolean fallsBack = tags.length == 2 && ENGLISH_LOCALES.contains(tags[1]);
        if (locale.length() > 256 || tags.length > 2 || tags.length == 2 && !fallsBack
                || tags[0].isBlank() || !fallsBack
                && !ENGLISH_LOCALES.contains(tags[0]) && !TRANSLATED_LOCALES.contains(tags[0])) {
            throw validation("Unsupported locale: " + locale);
        }
    }

    private static void validateRegion(String region){if(!REGIONS.contains(region)){
        throw validation("Marketplace Discovery is available only in us-east-1, us-west-2, and eu-west-1."); // partition-literal: AWS's message text
    }}
    private static AwsException validation(String m){return new AwsException("ValidationException",m,400);}
    private static AwsException notFound(String k,String id){return new AwsException("ResourceNotFoundException",k+" "+id+" was not found.",404);}

    private record FacetValue(String type, JsonNode value) {}

    @Override
    public void clear() {
        entities.clear();
    }
}

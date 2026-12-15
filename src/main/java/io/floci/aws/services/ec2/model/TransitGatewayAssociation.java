package io.floci.aws.services.ec2.model;

/**
 * An attachment associated with a transit gateway route table: the {@code TransitGatewayAssociation} and
 * {@code TransitGatewayRouteTableAssociation} shapes. Not stored: it is read off the attachment, a VPC attachment's
 * own association, or one side's of a peering attachment.
 */
public class TransitGatewayAssociation {

    private final String transitGatewayRouteTableId;
    private final String transitGatewayAttachmentId;
    private final String resourceId;
    private final String resourceType;
    private final String state;

    public TransitGatewayAssociation(String transitGatewayRouteTableId, String transitGatewayAttachmentId,
                                     String resourceId, String resourceType, String state) {
        this.transitGatewayRouteTableId = transitGatewayRouteTableId;
        this.transitGatewayAttachmentId = transitGatewayAttachmentId;
        this.resourceId = resourceId;
        this.resourceType = resourceType;
        this.state = state;
    }

    public String getTransitGatewayRouteTableId() { return transitGatewayRouteTableId; }

    public String getTransitGatewayAttachmentId() { return transitGatewayAttachmentId; }

    /** The VPC of a VPC attachment; the other side's transit gateway of a peering attachment. */
    public String getResourceId() { return resourceId; }

    /** {@code vpc} or {@code peering}. */
    public String getResourceType() { return resourceType; }

    public String getState() { return state; }
}

package io.floci.aws.services.ec2.model;

import java.util.List;

/**
 * One page of {@code DescribeInstances}, with the cursor for the next page or {@code null} when
 * there is none.
 */
public record ReservationListResult(
    List<Reservation> reservations,
    String nextToken
) {}

package io.floci.aws.services.mwaa.proxy;

import tools.jackson.databind.JsonNode;

/** What an environment's Airflow REST API answered; {@code body} is {@code null} when it sent none. */
public record AirflowRestResponse(int statusCode, JsonNode body) {
}

package io.floci.aws.testing;

import io.restassured.RestAssured;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.awscore.client.builder.AwsAsyncClientBuilder;
import software.amazon.awssdk.awscore.client.builder.AwsClientBuilder;
import software.amazon.awssdk.awscore.client.builder.AwsSyncClientBuilder;
import software.amazon.awssdk.http.Protocol;
import software.amazon.awssdk.http.SdkHttpClient;
import software.amazon.awssdk.http.nio.netty.NettyNioAsyncHttpClient;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;

import java.net.URI;

/** AWS SDK clients pointed at the Floci instance a {@code @QuarkusTest} runs. */
public final class AwsTestClients {

    private AwsTestClients() {
    }

    public static <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C> C create(
            B builder, String account, Region region) {
        return create(builder, account, region, UrlConnectionHttpClient.builder());
    }

    /** An async client, for event-stream operations; HTTP/1.1, as Floci serves event streams over it. */
    public static <B extends AwsClientBuilder<B, C> & AwsAsyncClientBuilder<B, C>, C> C createAsync(
            B builder, String account, Region region) {
        return builder.endpointOverride(URI.create("http://localhost:" + RestAssured.port)).region(region)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(account, "test")))
                .httpClientBuilder(NettyNioAsyncHttpClient.builder().protocol(Protocol.HTTP1_1))
                .build();
    }

    /** Selects a transport explicitly for operations requiring methods such as PATCH. */
    public static <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C> C create(
            B builder, String account, Region region, SdkHttpClient.Builder<?> httpClientBuilder) {
        return create(builder, account, region, httpClientBuilder, URI.create("http://localhost:" + RestAssured.port));
    }

    /** Explicit endpoint for class fixtures created before RestAssured's per-test port is installed. */
    public static <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C> C create(
            B builder, String account, Region region, URI endpoint) {
        return create(builder, account, region, UrlConnectionHttpClient.builder(), endpoint);
    }

    public static <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C> C create(
            B builder, String accessKey, String secretKey, Region region) {
        return create(builder, accessKey, secretKey, region, URI.create("http://localhost:" + RestAssured.port));
    }

    public static <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C> C create(
            B builder, String accessKey, String secretKey, Region region, URI endpoint) {
        return create(builder, accessKey, secretKey, region, UrlConnectionHttpClient.builder(), endpoint);
    }

    /** SDK credentials, including session tokens, with an explicit endpoint. */
    public static <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C> C create(
            B builder, AwsCredentials credentials, Region region, URI endpoint) {
        return create(builder, credentials, region, UrlConnectionHttpClient.builder(), endpoint);
    }

    private static <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C> C create(
            B builder, String account, Region region, SdkHttpClient.Builder<?> httpClientBuilder, URI endpoint) {
        return create(builder, account, "test", region, httpClientBuilder, endpoint);
    }

    /** Explicit credentials and transport for status codes whose bodies URLConnection cannot read. */
    public static <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C> C create(
            B builder, String accessKey, String secretKey, Region region,
            SdkHttpClient.Builder<?> httpClientBuilder, URI endpoint) {
        return create(builder, AwsBasicCredentials.create(accessKey, secretKey), region, httpClientBuilder, endpoint);
    }

    /** SDK credentials, including session tokens, with an explicit transport and endpoint. */
    public static <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C> C create(
            B builder, AwsCredentials credentials, Region region,
            SdkHttpClient.Builder<?> httpClientBuilder, URI endpoint) {
        return builder.endpointOverride(endpoint)
                .httpClientBuilder(httpClientBuilder).region(region)
                .credentialsProvider(StaticCredentialsProvider.create(credentials))
                .build();
    }
}

package io.floci.aws.config;

import io.quarkus.vertx.http.HttpServerConfigCustomizer;
import io.vertx.core.http.FormDecoderConfig;
import io.vertx.core.http.HttpServerConfig;
import io.vertx.core.http.WebSocketServerConfig;
import io.vertx.core.net.ServerSSLOptions;
import jakarta.enterprise.context.ApplicationScoped;

import java.util.List;

/**
 * Customizes Vert.x HTTP server options for Floci's requirements.
 *
 * <ul>
 *   <li>Removes the 8 KB per-attribute limit imposed by Vert.x's default
 *       form decoder attribute size limit. Without this, any request
 *       with {@code Content-Type: application/x-www-form-urlencoded} and a single
 *       attribute value larger than ~8 KB is rejected by Netty's form decoder.
 *       This hits real AWS APIs that use the Query Protocol: CloudFormation templates,
 *       EC2 UserData (base64-encoded), large IAM policies, etc.</li>
 *   <li>Raises the WebSocket frame and message size limits to accommodate payloads
 *       up to 128 KB, matching the AWS API Gateway WebSocket payload limit. Vert.x
 *       defaults to 64 KB per frame, which causes Netty to silently reject larger
 *       frames before the application-level size check in
 *       {@code WebSocketHandler} can fire.</li>
 *   <li>Echoes the MQTT WebSocket subprotocol names, so MQTT over WebSocket clients
 *       complete their handshake on {@code /mqtt}.</li>
 * </ul>
 *
 * The overall request body size is still bounded by
 * {@code quarkus.http.limits.max-body-size} (default 2048 MB).
 */
@ApplicationScoped
public class HttpOptionsCustomizer implements HttpServerConfigCustomizer {

    /**
     * Maximum WebSocket frame size: 256 KB.
     * AWS API Gateway allows up to 128 KB payloads. We set the transport limit higher
     * so that oversized frames (e.g. 128 KB + 1 byte) still reach the application-level
     * handler in {@code WebSocketHandler}, which sends back a proper error response.
     */
    private static final int MAX_WS_FRAME_SIZE = 256 * 1024;

    /**
     * Maximum WebSocket message size (reassembled from multiple frames).
     * Set to the same value as the frame limit.
     */
    private static final int MAX_WS_MESSAGE_SIZE = 256 * 1024;

    /**
     * Subprotocol names an MQTT over WebSocket client offers in {@code Sec-WebSocket-Protocol}
     * (AWS IoT documents {@code mqtt}; the others are the names Vert.x MQTT accepts). Vert.x only
     * echoes a name from this list, and Paho and the AWS Device SDKs refuse a handshake whose
     * response does not echo one. Netty completes a handshake that asks for any other name without
     * the header, so API Gateway WebSocket clients are unaffected.
     */
    static final List<String> MQTT_WEBSOCKET_SUBPROTOCOLS = List.of("mqtt", "mqttv3.1", "mqttv3.1.1");

    @Override
    public void customizeHttpServer(HttpServerConfig config) {
        customize(config);
    }

    @Override
    public void customizeHttpsServer(HttpServerConfig config, ServerSSLOptions sslOptions) {
        customize(config);
    }

    static void customize(HttpServerConfig config) {
        FormDecoderConfig form = config.getFormDecoderConfig() == null
                ? new FormDecoderConfig() : config.getFormDecoderConfig();
        config.setFormDecoderConfig(form.setMaxAttributeSize(-1));
        WebSocketServerConfig webSocket = config.getWebSocketConfig() == null
                ? new WebSocketServerConfig() : config.getWebSocketConfig();
        config.setWebSocketConfig(webSocket
                .setMaxFrameSize(MAX_WS_FRAME_SIZE)
                .setMaxMessageSize(MAX_WS_MESSAGE_SIZE)
                .setSubProtocols(MQTT_WEBSOCKET_SUBPROTOCOLS));
    }
}

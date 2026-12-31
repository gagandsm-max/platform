package com.platform.core.domain.alert;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/** Posts one JSON webhook. Redirects are refused so a target cannot bounce onto this server. */
public class WebhookSender {

    private final WebhookTargetGuard guard;
    private final HttpClient client;

    public WebhookSender(WebhookTargetGuard guard) {
        this(guard, HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(3))
                .build());
    }

    WebhookSender(WebhookTargetGuard guard, HttpClient client) {
        this.guard = guard;
        this.client = client;
    }

    public void send(String url, String jsonBody) {
        URI target = guard.requireAllowed(url);
        HttpRequest request = HttpRequest.newBuilder(target)
                .timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody))
                .build();
        try {
            HttpResponse<Void> response = client.send(request, HttpResponse.BodyHandlers.discarding());
            int status = response.statusCode();
            if (status < 200 || status > 299) {
                throw new NotifyDeliveryException("WEBHOOK_DELIVERY_FAILED");
            }
        } catch (NotifyDeliveryException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new NotifyDeliveryException("WEBHOOK_DELIVERY_FAILED");
        }
    }
}

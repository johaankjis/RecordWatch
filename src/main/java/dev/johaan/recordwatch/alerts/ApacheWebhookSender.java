package dev.johaan.recordwatch.alerts;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.SchemePortResolver;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.DefaultHttpClientConnectionOperator;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.io.HttpClientConnectionOperator;
import org.apache.hc.client5.http.ssl.ClientTlsStrategyBuilder;
import org.apache.hc.client5.http.ssl.HostnameVerificationPolicy;
import org.apache.hc.client5.http.ssl.TlsSocketStrategy;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.io.entity.ByteArrayEntity;
import org.apache.hc.core5.io.CloseMode;
import org.apache.hc.core5.util.Timeout;
import org.springframework.stereotype.Component;

@Component
class ApacheWebhookSender implements WebhookSender {
    private static final int DEADLINE_SECONDS = 20;
    private final ObjectMapper json;
    private final ScheduledThreadPoolExecutor deadlines = new ScheduledThreadPoolExecutor(1, runnable -> {
        Thread thread = new Thread(runnable, "webhook-deadlines");
        thread.setDaemon(true);
        return thread;
    });

    ApacheWebhookSender(ObjectMapper json) {
        this.json = json;
        deadlines.setRemoveOnCancelPolicy(true);
    }

    @Override
    public int send(String webhookUrl, WebhookEvent event) throws IOException {
        URI destination;
        try {
            destination = WebhookDestination.parse(webhookUrl);
        } catch (IllegalArgumentException ex) {
            throw new WebhookDestination.Rejected(ex.getMessage());
        }
        var post = new HttpPost(destination);
        post.setEntity(new ByteArrayEntity(json.writeValueAsBytes(event), ContentType.APPLICATION_JSON));
        post.setHeader("Idempotency-Key", event.alertId().toString());

        long started = System.nanoTime();
        var deadline = deadlines.schedule(post::cancel, DEADLINE_SECONDS, TimeUnit.SECONDS);
        try {
            DnsResolver pinned = WebhookDestination.pin(destination.getHost(), InetAddress::getAllByName);
            if (System.nanoTime() - started >= TimeUnit.SECONDS.toNanos(DEADLINE_SECONDS)) {
                throw new SocketTimeoutException("Webhook resolution exceeded delivery deadline");
            }

            // A fresh client prevents any existing connection from bypassing this attempt's DNS decision.
            var connections = new DirectConnectionManagerBuilder()
                    .setDnsResolver(pinned)
                    .setTlsSocketStrategy(ClientTlsStrategyBuilder.create()
                            .setHostVerificationPolicy(HostnameVerificationPolicy.BUILTIN)
                            .buildClassic())
                    .setDefaultConnectionConfig(ConnectionConfig.custom()
                            .setConnectTimeout(Timeout.ofSeconds(5))
                            .setSocketTimeout(Timeout.ofSeconds(10))
                            .build())
                    .build();
            var client = HttpClients.custom()
                    .setConnectionManager(connections)
                    .setDefaultRequestConfig(RequestConfig.custom()
                            .setResponseTimeout(Timeout.ofSeconds(10))
                            .setProtocolUpgradeEnabled(false)
                            .build())
                    .disableRedirectHandling()
                    .disableAutomaticRetries()
                    .disableAuthCaching()
                    .disableContentCompression()
                    .disableCookieManagement()
                    .build();
            try {
                // The response body is unused. Closing the connection avoids draining an untrusted stream.
                return client.executeOpen(null, post, null).getCode();
            } finally {
                client.close(CloseMode.IMMEDIATE);
            }
        } finally {
            deadline.cancel(false);
        }
    }

    @PreDestroy
    void stop() {
        deadlines.shutdownNow();
    }

    private static final class DirectConnectionManagerBuilder extends PoolingHttpClientConnectionManagerBuilder {
        @Override
        protected HttpClientConnectionOperator createConnectionOperator(
                SchemePortResolver ports, DnsResolver dns, TlsSocketStrategy tls) {
            return new DefaultHttpClientConnectionOperator(
                    proxy -> new Socket(Proxy.NO_PROXY), ports, dns,
                    scheme -> "https".equalsIgnoreCase(scheme) ? tls : null);
        }
    }
}

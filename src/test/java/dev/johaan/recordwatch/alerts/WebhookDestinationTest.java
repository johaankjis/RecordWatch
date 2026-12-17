package dev.johaan.recordwatch.alerts;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class WebhookDestinationTest {
    @ParameterizedTest
    @ValueSource(strings = {
            "http://webhook.example/hook", "https://webhook.example:444/hook", "https://webhook.example:/hook",
            "https://user@webhook.example/hook", "https://webhook.example/hook#fragment",
            "https://localhost./hook", "https://svc.localhost/hook", "https://127.0.0.1/hook",
            "https://2130706433/hook", "https://127.1/hook", "https://[::ffff:127.0.0.1]/hook",
            "https://[fe80::1%25eth0]/hook"
    })
    void rejectsUnsafeUrlSyntaxAndLiterals(String url) {
        assertThatThrownBy(() -> WebhookDestination.parse(url)).isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "0.1.2.3", "10.20.30.40", "100.64.1.2", "127.0.0.1", "169.254.169.254",
            "172.16.0.1", "192.0.0.1", "192.0.2.1", "192.168.50.1", "198.18.1.2", "203.0.113.9",
            "224.1.2.3", "240.1.2.3", "168.63.129.16", "::1", "::ffff:10.0.0.1", "64:ff9b::a00:1",
            "fc00::1", "fe80::1", "ff02::1", "2001:db8::1", "2002:7f00:1::", "3fff::1"
    })
    void rejectsDnsAnswersEvenWhenMixedWithPublicAddresses(String forbidden) throws Exception {
        InetAddress[] answers = {InetAddress.getByName("8.8.8.8"), InetAddress.getByName(forbidden)};
        assertThatThrownBy(() -> WebhookDestination.pin("webhook.example", name -> answers))
                .isInstanceOf(WebhookDestination.Rejected.class);
    }

    @Test
    void pinsSingleAddressForTheOriginalTlsHostnameWithoutResolvingAgain() throws Exception {
        assertThat(WebhookDestination.parse("https://webhook.example:443/events").getHost())
                .isEqualTo("webhook.example");
        InetAddress first = InetAddress.getByName("2606:4700::1111");
        InetAddress second = InetAddress.getByName("8.8.8.8");
        var resolutions = new AtomicInteger();
        var pinned = WebhookDestination.pin("webhook.example", name -> {
            resolutions.incrementAndGet();
            return new InetAddress[] {first, second};
        });

        assertThat(pinned.resolve("webhook.example")).containsExactly(first);
        assertThat(pinned.resolve("WEBHOOK.example", 443)).singleElement().satisfies(address -> {
            assertThat(address.getAddress()).isEqualTo(first);
            assertThat(address.getPort()).isEqualTo(443);
        });
        assertThat(pinned.resolveCanonicalHostname("webhook.example")).isEqualTo("webhook.example");
        assertThatThrownBy(() -> pinned.resolve("other.example")).isInstanceOf(UnknownHostException.class);
        assertThat(resolutions.get()).isEqualTo(1);
    }

    @Test
    void revalidatesDnsOnEachDeliveryAttempt() throws Exception {
        var resolutions = new AtomicInteger();
        WebhookDestination.Lookup changingDns = host -> new InetAddress[] {InetAddress.getByName(
                resolutions.getAndIncrement() == 0 ? "8.8.8.8" : "127.0.0.1")};
        WebhookDestination.pin("webhook.example", changingDns);
        assertThatThrownBy(() -> WebhookDestination.pin("webhook.example", changingDns))
                .isInstanceOf(WebhookDestination.Rejected.class);
    }

    @Test
    void senderRevalidatesPersistedDestinationsBeforeOpeningAConnection() {
        var sender = new ApacheWebhookSender(new ObjectMapper());
        try {
            assertThatThrownBy(() -> sender.send("https://127.0.0.1/hook", null))
                    .isInstanceOf(WebhookDestination.Rejected.class);
        } finally {
            sender.stop();
        }
    }
}

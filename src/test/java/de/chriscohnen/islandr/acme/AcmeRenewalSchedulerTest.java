package de.chriscohnen.islandr.acme;

import de.chriscohnen.islandr.identity.FakeHttpFetcher;
import de.chriscohnen.islandr.settings.Settings;
import de.chriscohnen.islandr.settings.SettingsService;
import de.chriscohnen.islandr.webhook.WebhookDispatcher;
import de.chriscohnen.islandr.webhook.WebhookEventType;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.enterprise.inject.spi.BeanManager;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

/** What the renewal check does while a certificate waits for the TXT record an admin adds by hand (BR-052). */
@QuarkusTest
class AcmeRenewalSchedulerTest {

    private static final String BASE = "https://acme-test.example/";
    private static final String DIRECTORY = BASE + "directory";
    private static final String NEW_ORDER = BASE + "new-order";
    private static final String DOMAIN = "vpn.example.test";

    @Inject AcmeRenewalScheduler scheduler;
    @Inject FakeHttpFetcher http;
    @Inject SettingsService settingsSvc;
    @Inject BeanManager beans;

    private final List<String> published = new ArrayList<>();

    @BeforeEach
    void setUp() {
        http.reset();
        clear();
        QuarkusMock.installMockForType(new WebhookDispatcher() {
            @Override
            public void publish(String eventType, String actor, String target, Map<String, Object> data) {
                published.add(eventType);
            }
        }, WebhookDispatcher.class);
    }

    @AfterEach
    void clear() {
        settings(s -> {
            s.tlsMode = "none";
            s.tlsCertPem = null;
            s.tlsKeyPem = null;
            s.acmeDomain = null;
            s.acmeAccountKeyPem = null;
            s.acmeAccountPubKey = null;
            s.acmeAccountUrl = null;
            s.acmeLastAttemptAt = null;
            s.acmeLastRenewalAt = null;
            s.acmeLastError = null;
            s.acmeChallengeType = "http-01";
            s.acmeDnsProvider = null;
            s.acmeDnsPendingRecordName = null;
            s.acmeDnsPendingRecordValue = null;
            s.acmeDnsPendingOrderUrl = null;
            s.acmeDnsPendingAuthzUrl = null;
            s.acmeDnsPendingChallengeUrl = null;
            s.acmeDnsPendingFinalizeUrl = null;
        });
    }

    @Transactional
    void settings(Consumer<Settings> change) {
        change.accept(settingsSvc.get());
    }

    /** A copy taken in its own transaction: outside of one, the session keeps answering with the first read. */
    @Transactional
    String shownValue() {
        return settingsSvc.get().acmeDnsPendingRecordValue;
    }

    /** The CA hands out order {@code n}; every order has a token, and so a TXT value, of its own. */
    private void caOffersOrder(int n) {
        http.stubJson(DIRECTORY, 200, """
                {"newNonce":"%1$snew-nonce","newAccount":"%1$snew-acct","newOrder":"%1$snew-order"}
                """.formatted(BASE));
        http.stub(BASE + "new-nonce", 200, new byte[0], Map.of("replay-nonce", "nonce-0"));
        answer("new-acct", 201, "{\"status\":\"valid\"}", BASE + "acct/1");
        answer("new-order", 201, "{\"status\":\"pending\",\"authorizations\":[\"%1$sauthz/%2$d\"],\"finalize\":\"%1$sfinalize/%2$d\"}"
                .formatted(BASE, n), BASE + "order/" + n);
        answer("authz/" + n, 200, """
                {"status":"pending","challenges":[
                  {"type":"dns-01","token":"token-%2$d","url":"%1$schallenge/%2$d"},
                  {"type":"http-01","token":"token-%2$d","url":"%1$schallenge/%2$d"}]}
                """.formatted(BASE, n), null);
    }

    private void answer(String path, int status, String body, String location) {
        http.postBodyStub(BASE + path, status, body, location == null
                ? Map.of("replay-nonce", "nonce-n", "content-type", "application/json")
                : Map.of("replay-nonce", "nonce-n", "content-type", "application/json", "location", location));
    }

    private static long ordersPlaced() {
        return FakeHttpFetcher.calls.stream().filter(c -> NEW_ORDER.equals(c.url())).count();
    }

    /** A first check asked for the TXT record of order 1; the CA would hand out order 2 next. */
    private String waitingForTheRecord() {
        settings(s -> {
            s.tlsMode = "acme";
            s.acmeDomain = DOMAIN;
            s.acmeChallengeType = "dns-01";
            s.acmeDnsProvider = "manual";
        });
        caOffersOrder(1);
        scheduler.checkAndRenew();
        String value = shownValue();
        assertThat(value).isNotNull();
        caOffersOrder(2);
        return value;
    }

    @ParameterizedTest
    @ValueSource(strings = {"pending", "ready", "processing"})
    void anOpenOrder_keepsTheValueTheAdminWasGiven(String status) {
        String value = waitingForTheRecord();
        answer("order/1", 200, "{\"status\":\"%s\"}".formatted(status), null);

        scheduler.checkAndRenew();

        assertThat(shownValue()).isEqualTo(value);
        assertThat(ordersPlaced()).isEqualTo(1);
    }

    /** A wrong record makes the CA reject the order for good; its value can never succeed again. */
    @ParameterizedTest
    @ValueSource(strings = {"invalid", "valid"})
    void aFinishedOrder_isReplaced(String status) {
        String value = waitingForTheRecord();
        answer("order/1", 200, "{\"status\":\"%s\"}".formatted(status), null);

        settings(s -> s.acmeLastError = "the first value was rejected");

        scheduler.checkAndRenew();

        assertThat(shownValue()).isNotNull().isNotEqualTo(value);
        assertThat(ordersPlaced()).isEqualTo(2);
        settings(s -> assertThat(s.acmeLastError).as("the old error is not about the new value").isNull());
    }

    /** The CA drops an order nobody answered after some days. */
    @ParameterizedTest
    @ValueSource(ints = {403, 404, 410})
    void anOrderTheCaNoLongerHas_isReplaced(int status) {
        String value = waitingForTheRecord();
        answer("order/1", status, "{\"type\":\"urn:ietf:params:acme:error:malformed\"}", null);

        scheduler.checkAndRenew();

        assertThat(shownValue()).isNotNull().isNotEqualTo(value);
    }

    /** Not knowing is no reason to throw the value away: the admin may have entered it already. */
    @ParameterizedTest
    @ValueSource(ints = {400, 429, 500, 503})
    void anAnswerThatSaysNothingAboutTheOrder_keepsTheValue(int status) {
        String value = waitingForTheRecord();
        answer("order/1", status, "{\"type\":\"urn:ietf:params:acme:error:serverInternal\"}", null);

        scheduler.checkAndRenew();

        assertThat(shownValue()).isEqualTo(value);
        assertThat(ordersPlaced()).isEqualTo(1);
    }

    @Test
    void aCaThatCannotBeReached_keepsTheValueAndRecordsNoFailure() {
        String value = waitingForTheRecord();
        http.reset();
        http.stubJson(DIRECTORY, 503, "{}");

        scheduler.checkAndRenew();

        assertThat(shownValue()).isEqualTo(value);
        assertThat(published).doesNotContain(WebhookEventType.ACME_CERT_RENEWAL_FAILED);
    }

    /** A value left over from another method must not stop the renewal that needs nobody. */
    @Test
    void aLeftoverValue_doesNotHoldUpAnotherMethod() {
        waitingForTheRecord();
        answer("order/1", 200, "{\"status\":\"pending\"}", null);
        settings(s -> s.acmeChallengeType = "http-01");

        scheduler.checkAndRenew();

        assertThat(ordersPlaced()).isEqualTo(2);
    }

    @Test
    void aValueForAnotherDomain_isReplaced() {
        String value = waitingForTheRecord();
        answer("order/1", 200, "{\"status\":\"pending\"}", null);
        settings(s -> s.acmeDomain = "other.example.test");

        scheduler.checkAndRenew();

        assertThat(shownValue()).isNotEqualTo(value);
        assertThat(ordersPlaced()).isEqualTo(2);
    }

    @Test
    void askingForTheRecord_isNotReportedAsRenewed() {
        waitingForTheRecord();

        assertThat(published).isEmpty();
    }

    @Test
    void aCertificate_isReportedAsRenewed() {
        settings(s -> {
            s.tlsMode = "acme";
            s.acmeDomain = DOMAIN;
        });
        caOffersOrder(1);
        answer("authz/1", 200, """
                {"status":"valid","challenges":[{"type":"http-01","token":"t","url":"%schallenge/1"}]}
                """.formatted(BASE), null);
        answer("challenge/1", 200, "{\"status\":\"valid\"}", null);
        answer("finalize/1", 200, "{\"status\":\"valid\"}", null);
        answer("order/1", 200, "{\"status\":\"valid\",\"certificate\":\"%scert/1\"}".formatted(BASE), null);
        http.postBodyStub(BASE + "cert/1", 200, certificate(), Map.of("replay-nonce", "n"));

        scheduler.checkAndRenew();

        assertThat(published).containsExactly(WebhookEventType.ACME_CERT_RENEWED);
    }

    /** While the hub starts, nobody can fetch the HTTP-01 answer from it yet: an attempt there is lost,
     *  and counts towards the CA's limit. The schedule makes the first one, shortly after the start. */
    @Test
    void nothingIsAttemptedWhileTheHubStarts() {
        assertThat(beans.resolveObserverMethods(new StartupEvent()))
                .isNotEmpty()
                .noneMatch(o -> AcmeRenewalScheduler.class.equals(o.getBeanClass()));
    }

    private static String certificate() {
        try (InputStream in = AcmeRenewalSchedulerTest.class.getResourceAsStream("/tls-fixtures/ec-cert.pem")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }
}

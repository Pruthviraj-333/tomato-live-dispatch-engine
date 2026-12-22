package com.tomato.live.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tomato.live.common.AppException;
import com.tomato.live.config.AppProperties;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class WebhookSignatureVerifierTest {

    private static final String SECRET = "whsec_test_secret_value";
    private static final Instant FIXED_NOW = Instant.parse("2026-12-22T14:00:00Z");
    private static final long NOW_EPOCH = FIXED_NOW.getEpochSecond();

    private WebhookSignatureVerifier verifierWith(String secret, long toleranceSeconds) {
        AppProperties props = new AppProperties(
                new AppProperties.Jwt("0123456789abcdef0123456789abcdef", 3600, "tomato-live"),
                new AppProperties.Eval(false),
                new AppProperties.Payment(secret, toleranceSeconds),
                new AppProperties.Ai("https://api.groq.com/openai/v1", "", "llama-3.3-70b-versatile", 10),
                new AppProperties.Dispatch(true, 30, List.of(3.0, 6.0, 10.0), 500, 2000, 2000),
                new AppProperties.Location(60, 5000, 30000),
                new AppProperties.Tracking(300000, 15000),
                new AppProperties.Surge(false, 30, 2.5),
                new AppProperties.RateLimit(false, 120, 60, 30, 120, 300),
                new AppProperties.Cors(List.of("*"))
        );
        return new WebhookSignatureVerifier(props, Clock.fixed(FIXED_NOW, ZoneOffset.UTC));
    }

    @Test
    void verify_acceptsValidSignatureOverExactRawBytes() {
        byte[] rawBody = "{ \"id\" : \"evt_1\" , \"type\" : \"payment.succeeded\" }".getBytes(StandardCharsets.UTF_8);
        String header = WebhookSignatureVerifier.sign(SECRET, NOW_EPOCH - 10, rawBody);

        WebhookSignatureVerifier verifier = verifierWith(SECRET, 300);
        assertThat(verifier.verify(header, rawBody)).isEqualTo(NOW_EPOCH - 10);
    }

    @Test
    void verify_acceptsRotatedSecondV1SignatureAndUppercaseHex() {
        byte[] rawBody = "{\"id\":\"evt_2\"}".getBytes(StandardCharsets.UTF_8);
        String valid = WebhookSignatureVerifier.sign(SECRET, NOW_EPOCH, rawBody);
        String validHexUpper = valid.substring(valid.indexOf("v1=") + 3).toUpperCase();
        String header = "t=" + NOW_EPOCH + ",v1=" + "00".repeat(32) + ",v1=" + validHexUpper;

        assertThatCode(() -> verifierWith(SECRET, 300).verify(header, rawBody)).doesNotThrowAnyException();
    }

    @Test
    void verify_rejectsTamperedBodyAndWrongSecret() {
        byte[] original = "{\"id\":\"evt_3\",\"data\":{\"amount\":100}}".getBytes(StandardCharsets.UTF_8);
        byte[] tampered = "{\"id\":\"evt_3\",\"data\":{\"amount\":1}}".getBytes(StandardCharsets.UTF_8);
        String header = WebhookSignatureVerifier.sign(SECRET, NOW_EPOCH, original);

        WebhookSignatureVerifier verifier = verifierWith(SECRET, 300);
        assertThatThrownBy(() -> verifier.verify(header, tampered))
                .isInstanceOf(AppException.class)
                .satisfies(ex -> {
                    AppException appEx = (AppException) ex;
                    assertThat(appEx.getStatus()).isEqualTo(HttpStatus.UNAUTHORIZED);
                    assertThat(appEx.getCode()).isEqualTo("INVALID_WEBHOOK_SIGNATURE");
                });

        String wrongSecretHeader = WebhookSignatureVerifier.sign("wrong_secret", NOW_EPOCH, original);
        assertThatThrownBy(() -> verifier.verify(wrongSecretHeader, original))
                .isInstanceOf(AppException.class)
                .extracting("code").isEqualTo("INVALID_WEBHOOK_SIGNATURE");
    }

    @Test
    void verify_rejectsExpiredOrFutureReplayTimestamps() {
        byte[] body = "{\"id\":\"evt_4\"}".getBytes(StandardCharsets.UTF_8);
        WebhookSignatureVerifier verifier = verifierWith(SECRET, 300);

        String tooOld = WebhookSignatureVerifier.sign(SECRET, NOW_EPOCH - 301, body);
        assertThatThrownBy(() -> verifier.verify(tooOld, body))
                .isInstanceOf(AppException.class)
                .satisfies(ex -> {
                    AppException appEx = (AppException) ex;
                    assertThat(appEx.getStatus()).isEqualTo(HttpStatus.UNAUTHORIZED);
                    assertThat(appEx.getCode()).isEqualTo("WEBHOOK_TIMESTAMP_EXPIRED");
                });

        String tooFarFuture = WebhookSignatureVerifier.sign(SECRET, NOW_EPOCH + 301, body);
        assertThatThrownBy(() -> verifier.verify(tooFarFuture, body))
                .isInstanceOf(AppException.class)
                .extracting("code").isEqualTo("WEBHOOK_TIMESTAMP_EXPIRED");
    }

    @Test
    void verify_rejectsMissingAndMalformedHeaders() {
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        WebhookSignatureVerifier verifier = verifierWith(SECRET, 300);

        assertThatThrownBy(() -> verifier.verify(null, body))
                .isInstanceOf(AppException.class)
                .extracting("code").isEqualTo("INVALID_WEBHOOK_SIGNATURE");
        assertThatThrownBy(() -> verifier.verify("t=" + NOW_EPOCH, body))
                .isInstanceOf(AppException.class)
                .extracting("code").isEqualTo("INVALID_WEBHOOK_SIGNATURE");
        assertThatThrownBy(() -> verifier.verify("t=abc,v1=" + "aa".repeat(32), body))
                .isInstanceOf(AppException.class)
                .extracting("code").isEqualTo("INVALID_WEBHOOK_SIGNATURE");
        assertThatThrownBy(() -> verifier.verify("t=" + NOW_EPOCH + ",v1=deadbeef", body))
                .isInstanceOf(AppException.class)
                .extracting("code").isEqualTo("INVALID_WEBHOOK_SIGNATURE");
    }

    @Test
    void verify_failsClosedWhenSecretIsBlank() {
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        String header = WebhookSignatureVerifier.sign("any", NOW_EPOCH, body);
        assertThatThrownBy(() -> verifierWith("", 300).verify(header, body))
                .isInstanceOf(AppException.class)
                .satisfies(ex -> {
                    AppException appEx = (AppException) ex;
                    assertThat(appEx.getStatus()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
                    assertThat(appEx.getCode()).isEqualTo("WEBHOOK_SECRET_NOT_CONFIGURED");
                });
    }
}

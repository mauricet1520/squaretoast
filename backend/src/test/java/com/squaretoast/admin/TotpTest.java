package com.squaretoast.admin;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/** Slice B1b: TOTP per RFC 6238 (HMAC-SHA1, 30 s steps) on top of HOTP per RFC 4226. */
class TotpTest {

    private static final byte[] SEED = "12345678901234567890".getBytes(StandardCharsets.US_ASCII);

    @Test
    void rfc4226HotpVectorsMatch() {
        String[] expected = {"755224", "287082", "359152", "969429", "338314", "254676", "287922", "162583", "399871", "520489"};
        for (int i = 0; i < expected.length; i++) {
            assertThat(Totp.hotp(SEED, i, 6)).as("counter %d", i).isEqualTo(expected[i]);
        }
    }

    @Test
    void rfc6238VectorsMatch() {
        long[] times = {59L, 1111111109L, 1111111111L, 1234567890L, 2000000000L, 20000000000L};
        String[] expected = {"94287082", "07081804", "14050471", "89005924", "69279037", "65353130"};
        for (int i = 0; i < times.length; i++) {
            assertThat(Totp.hotp(SEED, Totp.step(times[i]), 8)).as("t=%d", times[i]).isEqualTo(expected[i]);
            assertThat(Totp.code(SEED, Totp.step(times[i]))).as("6-digit tail").isEqualTo(expected[i].substring(2));
        }
    }

    @Test
    void oneStepBackAcceptedTwoStepsRejected() {
        long now = 1234567890L;
        long step = Totp.step(now);

        assertThat(Totp.matchingStep(SEED, Totp.code(SEED, step), now)).hasValue(step);
        assertThat(Totp.matchingStep(SEED, Totp.code(SEED, step - 1), now)).hasValue(step - 1);
        assertThat(Totp.matchingStep(SEED, Totp.code(SEED, step - 2), now)).isEmpty();
        assertThat(Totp.matchingStep(SEED, Totp.code(SEED, step + 1), now)).as("no future step").isEmpty();
        assertThat(Totp.matchingStep(SEED, "12345", now)).as("wrong length").isEmpty();
        assertThat(Totp.matchingStep(SEED, "abcdef", now)).isEmpty();
    }

    @Test
    void secretsAre160BitsAndShownAsBase32() {
        byte[] s = Totp.newSecret();
        assertThat(s).hasSize(20);
        assertThat(Totp.base32(s)).matches("[A-Z2-7]{32}");
        assertThat(Totp.base32("foobar".getBytes(StandardCharsets.US_ASCII))).as("RFC 4648 vector, unpadded")
                .isEqualTo("MZXW6YTBOI");
        assertThat(Totp.uri("Pat@Example.com", s)).startsWith("otpauth://totp/SquareToast:Pat%40Example.com?secret=")
                .contains("&issuer=SquareToast").contains("&digits=6").contains("&period=30");
    }
}

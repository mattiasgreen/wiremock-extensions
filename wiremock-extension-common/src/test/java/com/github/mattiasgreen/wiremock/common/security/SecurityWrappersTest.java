package com.github.mattiasgreen.wiremock.common.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class SecurityWrappersTest {

    @Test
    @DisplayName("Secret redacts toString, exposes value, and implements value equality")
    void secretRedactsAndImplementsEquality() {
        Secret<String> tokenA = Secret.of("sk-live-super-secret-123");
        Secret<String> tokenB = new Secret<>("sk-live-super-secret-123");
        Secret<String> tokenC = Secret.of("sk-live-other-456");

        assertThat(tokenA.expose()).isEqualTo("sk-live-super-secret-123");
        assertThat(tokenA.toString()).isEqualTo("[REDACTED]");
        assertThat(tokenA.toString()).doesNotContain("sk-live");
        assertThat(tokenA).isEqualTo(tokenA);
        assertThat(tokenA).isEqualTo(tokenB);
        assertThat(tokenA).hasSameHashCodeAs(tokenB);
        assertThat(tokenA).isNotEqualTo(tokenC);
        assertThat(tokenA).isNotEqualTo(null);
        assertThat(tokenA).isNotEqualTo("sk-live-super-secret-123");
        assertThat(tokenA).isNotEqualTo(Pii.of("sk-live-super-secret-123"));
    }

    @Test
    @DisplayName("Secret rejects null values")
    void secretRejectsNull() {
        assertThatThrownBy(() -> new Secret<>(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> Secret.of(null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    @DisplayName("Pii redacts toString, exposes value, and implements value equality")
    void piiRedactsAndImplementsEquality() {
        Pii<String> emailA = Pii.of("alice@example.com");
        Pii<String> emailB = new Pii<>("alice@example.com");
        Pii<String> emailC = Pii.of("bob@example.com");

        assertThat(emailA.expose()).isEqualTo("alice@example.com");
        assertThat(emailA.toString()).isEqualTo("[REDACTED_PII]");
        assertThat(emailA.toString()).doesNotContain("alice");
        assertThat(emailA).isEqualTo(emailA);
        assertThat(emailA).isEqualTo(emailB);
        assertThat(emailA).hasSameHashCodeAs(emailB);
        assertThat(emailA).isNotEqualTo(emailC);
        assertThat(emailA).isNotEqualTo(null);
        assertThat(emailA).isNotEqualTo("alice@example.com");
        assertThat(emailA).isNotEqualTo(Secret.of("alice@example.com"));
    }

    @Test
    @DisplayName("Pii rejects null values")
    void piiRejectsNull() {
        assertThatThrownBy(() -> new Pii<>(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> Pii.of(null)).isInstanceOf(NullPointerException.class);
    }
}

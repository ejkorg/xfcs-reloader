package com.onsemi.cim.apps.exensio.xfcsreloader.config;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Task 7: production configuration fails closed on insecure settings.
 *
 * Focused tests on {@link ProductionConfigValidator}; no Spring context is loaded.
 */
class ProductionConfigValidatorTest {

    private static final String STRONG_SECRET =
            "bXktc3Ryb25nLXNoYXJlZC1zZWNyZXQtdmFsdWUtMzItYnl0ZXMtbWluaW11bQ==";

    private MockEnvironment prod() {
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles("onsemi-postgresql");
        return env;
    }

    private MockEnvironment dev() {
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles("dev");
        return env;
    }

    private ProductionConfigValidator validator(MockEnvironment env, String secret, String issuer,
                                                String origins, boolean remoteEnabled,
                                                String mgrMode, String cfgMode,
                                                boolean strictHostKey, String knownHosts) {
        return validator(env, secret, issuer, origins, remoteEnabled, mgrMode, cfgMode,
                strictHostKey, knownHosts, 60);
    }

    private ProductionConfigValidator validator(MockEnvironment env, String secret, String issuer,
                                                String origins, boolean remoteEnabled,
                                                String mgrMode, String cfgMode,
                                                boolean strictHostKey, String knownHosts,
                                                int stuckTimeoutMin) {
        return new ProductionConfigValidator(env, secret, issuer, origins, remoteEnabled,
                mgrMode, cfgMode, strictHostKey, knownHosts, stuckTimeoutMin);
    }

    @Test
    void weakJwtSecretFailsInProduction() {
        ProductionConfigValidator v = validator(prod(), "dev-secret-change-me-please-32-bytes", "exnr",
                "https://app.onsemi.com", false, "LOCAL", "LOCAL", true, "");
        assertThatThrownBy(v::validate)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("reloader.jwt.secret");
    }

    @Test
    void shortJwtSecretFailsInProduction() {
        ProductionConfigValidator v = validator(prod(), "too-short", "exnr",
                "https://app.onsemi.com", false, "LOCAL", "LOCAL", true, "");
        assertThatThrownBy(v::validate)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("256 bits");
    }

    @Test
    void httpOriginFailsInProduction() {
        ProductionConfigValidator v = validator(prod(), STRONG_SECRET, "exnr",
                "http://localhost:4200,https://app.onsemi.com", false, "LOCAL", "LOCAL", true, "");
        assertThatThrownBy(v::validate)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("HTTPS");
    }

    @Test
    void wildcardOriginFailsInProduction() {
        ProductionConfigValidator v = validator(prod(), STRONG_SECRET, "exnr",
                "https://*.onsemi.com", false, "LOCAL", "LOCAL", true, "");
        assertThatThrownBy(v::validate)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("wildcard");
    }

    @Test
    void disabledSshHostKeyFailsWhenSshInUse() {
        // mgr/cfg read mode REMOTE means SSH is used even though remote-enabled=false.
        ProductionConfigValidator v = validator(prod(), STRONG_SECRET, "exnr",
                "https://app.onsemi.com", false, "REMOTE", "REMOTE", false, "/home/x/known_hosts");
        assertThatThrownBy(v::validate)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("remote-strict-host-key");
    }

    @Test
    void unreadableKnownHostsFailsWhenSshInUse() {
        ProductionConfigValidator v = validator(prod(), STRONG_SECRET, "exnr",
                "https://app.onsemi.com", false, "REMOTE", "LOCAL", true, "/nonexistent/known_hosts");
        assertThatThrownBy(v::validate)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("known_hosts");
    }

    @Test
    void validProductionConfigPasses() {
        ProductionConfigValidator v = validator(prod(), STRONG_SECRET, "exnr",
                "https://app.onsemi.com,https://usaz15ls088:8080", false, "LOCAL", "LOCAL", true, "");
        v.validate(); // must not throw
    }

    @Test
    void developmentProfileSkipsAllChecks() {
        ProductionConfigValidator v = validator(dev(), "dev-secret-change-me-please-32-bytes", "",
                "http://localhost:4200,http://localhost:5173", false, "REMOTE", "REMOTE", false, "");
        v.validate(); // must not throw in dev
    }

    @Test
    void splitOriginsTokenizesCommaAndWhitespace() {
        List<String> origins = ProductionConfigValidator.splitOrigins(
                "https://a.example.com,\n https://b.example.com\n https://c.example.com");
        assertThat(origins).containsExactly(
                "https://a.example.com", "https://b.example.com", "https://c.example.com");
    }

    @Test
    void decodedLengthUsesBase64WhenItYieldsEnoughBytes() {
        assertThat(ProductionConfigValidator.decodedLengthBytes(STRONG_SECRET)).isGreaterThanOrEqualTo(32);
        assertThat(ProductionConfigValidator.decodedLengthBytes("short")).isEqualTo(5);
    }

    @Test
    void negativeStuckTimeoutFails() {
        ProductionConfigValidator v = validator(prod(), STRONG_SECRET, "exnr",
                "https://app.onsemi.com", false, "LOCAL", "LOCAL", true, "", -1);
        assertThatThrownBy(v::validate)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("stuck-session-timeout-min");
    }

    @Test
    void implausiblyLowStuckTimeoutFails() {
        ProductionConfigValidator v = validator(prod(), STRONG_SECRET, "exnr",
                "https://app.onsemi.com", false, "LOCAL", "LOCAL", true, "", 1);
        assertThatThrownBy(v::validate)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("implausibly low");
    }

    @Test
    void excessivelyLargeStuckTimeoutFails() {
        ProductionConfigValidator v = validator(prod(), STRONG_SECRET, "exnr",
                "https://app.onsemi.com", false, "LOCAL", "LOCAL", true, "", 5000);
        assertThatThrownBy(v::validate)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("exceeds 24h");
    }

    @Test
    void zeroStuckTimeoutIsAllowedAsExplicitDisable() {
        ProductionConfigValidator v = validator(prod(), STRONG_SECRET, "exnr",
                "https://app.onsemi.com", false, "LOCAL", "LOCAL", true, "", 0);
        v.validate(); // must not throw
    }
}

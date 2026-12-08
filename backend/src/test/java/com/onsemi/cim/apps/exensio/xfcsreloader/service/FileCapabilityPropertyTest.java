package com.onsemi.cim.apps.exensio.xfcsreloader.service;

import com.onsemi.cim.apps.exensio.xfcsreloader.config.XfcsProperties;
import net.jqwik.api.*;
import net.jqwik.api.constraints.AlphaChars;
import net.jqwik.api.constraints.LongRange;
import net.jqwik.api.constraints.StringLength;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Property tests for {@link FileCapabilityService} (Task 4).
 *
 * Covers R1.1 (server-issued opaque capability), R1.5 (revalidation), and the tamper/expiry
 * guarantees that make a signed capability safe to trust instead of a browser-supplied path.
 */
class FileCapabilityPropertyTest {

    private static final String ROOT = "/archives";
    private static final String SECRET = "unit-test-secret-value-32-bytes-minimum";
    private static final long TTL = 900;

    private static FileCapabilityService serviceAt(Instant now) {
        XfcsProperties props = new XfcsProperties();
        props.setArchivesRoot(ROOT);
        Clock clock = Clock.fixed(now, ZoneOffset.UTC);
        return new FileCapabilityService(props, SECRET, TTL, clock);
    }

    private static FileCapabilityService service() {
        return serviceAt(Instant.parse("2026-12-07T00:00:00Z"));
    }

    // ── Round trip ─────────────────────────────────────────────────────────────

    @Property(tries = 50)
    void issuedCapabilityVerifiesAndRoundTrips(
            @ForAll @AlphaChars @StringLength(min = 1, max = 10) String lot,
            @ForAll @LongRange(min = 0, max = 10_000_000L) long size,
            @ForAll @LongRange(min = 0, max = 2_000_000_000L) long mtime
    ) {
        FileCapabilityService svc = service();
        String path = ROOT + "/edbsz/szsort_wmap_sep/2026/Mar/" + lot + ".spd";

        String capability = svc.issue(path, "SUZHOU", "szsort_wmap_sep", size, mtime);
        FileCapabilityService.Capability decoded = svc.verify(capability);

        assertThat(decoded.site()).isEqualTo("SUZHOU");
        assertThat(decoded.environment()).isEqualTo("szsort_wmap_sep");
        assertThat(decoded.size()).isEqualTo(size);
        assertThat(decoded.lastModified()).isEqualTo(mtime);
        assertThat(decoded.relativePath()).isEqualTo("edbsz/szsort_wmap_sep/2026/Mar/" + lot + ".spd");
        assertThat(svc.resolveToAbsolute(decoded)).isEqualTo(path);
    }

    @Property(tries = 30)
    void nestedPathsResolveBackToAbsolute(
            @ForAll @AlphaChars @StringLength(min = 1, max = 6) String a,
            @ForAll @AlphaChars @StringLength(min = 1, max = 6) String b
    ) {
        FileCapabilityService svc = service();
        String path = ROOT + "/" + a + "/2026/" + b + "/file.spd";
        String capability = svc.issue(path, "S", "E", 1, 1);

        assertThat(svc.resolveToAbsolute(svc.verify(capability))).isEqualTo(path);
    }

    // ── Tamper detection ───────────────────────────────────────────────────────

    @Property(tries = 40)
    void anySingleCharacterTamperIsRejectedOrEquivalent(
            @ForAll @AlphaChars @StringLength(min = 1, max = 8) String lot,
            @ForAll @net.jqwik.api.constraints.IntRange(min = 0, max = 200) int position
    ) {
        FileCapabilityService svc = service();
        String capability = svc.issue(ROOT + "/2026/" + lot + ".spd", "S", "E", 1, 1);
        String original = svc.verify(capability).relativePath();

        int idx = Math.min(position, capability.length() - 1);
        char originalChar = capability.charAt(idx);
        char replacement = originalChar == 'A' ? 'B' : 'A';
        String tampered = capability.substring(0, idx) + replacement + capability.substring(idx + 1);
        if (tampered.equals(capability)) {
            return;
        }

        try {
            FileCapabilityService.Capability decoded = svc.verify(tampered);
            // A mutation in Base64 redundant padding bits can decode to the same bytes; that is
            // not a security hole, so allow it only when the capability is unchanged.
            assertThat(decoded.relativePath()).isEqualTo(original);
        } catch (FileCapabilityService.InvalidCapabilityException expected) {
            // tampering detected — the normal case
        }
    }

    @Property(tries = 10)
    void forgedSignatureIsRejected(@ForAll @AlphaChars @StringLength(min = 1, max = 8) String lot) {
        FileCapabilityService issuer = service();
        FileCapabilityService other = new FileCapabilityService(
                props(), "a-completely-different-secret-32bytes!", TTL,
                Clock.fixed(Instant.parse("2026-12-07T00:00:00Z"), ZoneOffset.UTC));

        String capability = issuer.issue(ROOT + "/2026/" + lot + ".spd", "S", "E", 1, 1);

        // A service with a different key must not verify it.
        assertThatThrownBy(() -> other.verify(capability))
                .isInstanceOf(FileCapabilityService.InvalidCapabilityException.class);
    }

    @Property(tries = 10)
    void garbageTokenIsRejected(@ForAll @AlphaChars @StringLength(min = 1, max = 20) String junk) {
        FileCapabilityService svc = service();
        assertThatThrownBy(() -> svc.verify(junk))
                .isInstanceOf(FileCapabilityService.InvalidCapabilityException.class);
    }

    // ── Expiry ─────────────────────────────────────────────────────────────────

    @Property(tries = 10)
    void expiredCapabilityIsRejected(@ForAll @AlphaChars @StringLength(min = 1, max = 8) String lot) {
        Instant issuedAt = Instant.parse("2026-12-07T00:00:00Z");
        XfcsProperties props = props();
        Clock issueClock = Clock.fixed(issuedAt, ZoneOffset.UTC);
        FileCapabilityService issuer = new FileCapabilityService(props, SECRET, TTL, issueClock);

        String capability = issuer.issue(ROOT + "/2026/" + lot + ".spd", "S", "E", 1, 1);

        // Verify one second past expiry with a later clock.
        Clock laterClock = Clock.fixed(issuedAt.plusSeconds(TTL + 1), ZoneOffset.UTC);
        FileCapabilityService verifier = new FileCapabilityService(props, SECRET, TTL, laterClock);

        assertThatThrownBy(() -> verifier.verify(capability))
                .isInstanceOf(FileCapabilityService.InvalidCapabilityException.class)
                .hasMessageContaining("expired");
    }

    @Property(tries = 10)
    void capabilityValidJustBeforeExpiry(@ForAll @AlphaChars @StringLength(min = 1, max = 8) String lot) {
        Instant issuedAt = Instant.parse("2026-12-07T00:00:00Z");
        XfcsProperties props = props();
        FileCapabilityService issuer = new FileCapabilityService(props, SECRET, TTL,
                Clock.fixed(issuedAt, ZoneOffset.UTC));
        String capability = issuer.issue(ROOT + "/2026/" + lot + ".spd", "S", "E", 1, 1);

        FileCapabilityService verifier = new FileCapabilityService(props, SECRET, TTL,
                Clock.fixed(issuedAt.plusSeconds(TTL - 1), ZoneOffset.UTC));

        assertThat(verifier.verify(capability).relativePath()).contains(lot);
    }

    // ── Issuance guards ────────────────────────────────────────────────────────

    @Property(tries = 10)
    void pathOutsideRootCannotBeIssued(@ForAll @AlphaChars @StringLength(min = 1, max = 8) String other) {
        FileCapabilityService svc = service();
        assertThatThrownBy(() -> svc.issue("/etc/" + other + "/passwd", "S", "E", 1, 1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Property(tries = 5)
    void rootItselfCannotBeIssued() {
        FileCapabilityService svc = service();
        assertThatThrownBy(() -> svc.issue(ROOT, "S", "E", 1, 1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Property(tries = 20)
    void separatorInSiteOrEnvironmentCannotBreakFraming(
            @ForAll @AlphaChars @StringLength(min = 1, max = 6) String lot
    ) {
        FileCapabilityService svc = service();
        // A pipe in site/env must be sanitized, not corrupt the payload framing.
        String capability = svc.issue(ROOT + "/2026/" + lot + ".spd", "SIT|E", "EN|V", 1, 1);
        FileCapabilityService.Capability decoded = svc.verify(capability);
        assertThat(decoded.site()).doesNotContain("|");
        assertThat(decoded.environment()).doesNotContain("|");
    }

    @Property(tries = 10)
    void filenameContainingSeparatorStillVerifies(
            @ForAll @AlphaChars @StringLength(min = 1, max = 6) String lot
    ) {
        FileCapabilityService svc = service();
        String path = ROOT + "/2026/" + lot + "|odd.spd";
        String capability = svc.issue(path, "S", "E", 1, 1);
        FileCapabilityService.Capability decoded = svc.verify(capability);
        assertThat(decoded.relativePath()).isEqualTo("2026/" + lot + "|odd.spd");
    }

    // ── Helpers ────────────────────────────────────────────────────────────────

    private static XfcsProperties props() {
        XfcsProperties props = new XfcsProperties();
        props.setArchivesRoot(ROOT);
        return props;
    }
}

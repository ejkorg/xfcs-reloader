package com.onsemi.cim.apps.exensio.xfcsreloader.service;

import net.jqwik.api.*;
import net.jqwik.api.constraints.AlphaChars;
import net.jqwik.api.constraints.IntRange;
import net.jqwik.api.constraints.StringLength;
import net.jqwik.api.lifecycle.AfterTry;
import net.jqwik.api.lifecycle.BeforeTry;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Task 10 property tests: collision-safe staging names (R5.6).
 *
 * The end-of-staging fail-fast behavior (R4.5) needs a live repository/transaction and is covered
 * by integration tests, not here.
 */
class StagingNamingPropertyTest {

    private Path temp;

    @BeforeTry
    void setUp() throws IOException {
        temp = Files.createTempDirectory("xfcs-staging-");
    }

    @AfterTry
    void tearDown() throws IOException {
        if (temp == null || !Files.exists(temp)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(temp)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // best effort
                }
            });
        }
    }

    @Property(tries = 30)
    void firstUseReturnsTheOriginalName(
            @ForAll @AlphaChars @StringLength(min = 1, max = 8) String lot
    ) {
        String name = lot + ".spd";
        Path chosen = ReloadExecutionService.uniqueStagingPath(temp, name);
        assertThat(chosen.getFileName().toString()).isEqualTo(name);
    }

    @Property(tries = 40)
    void repeatedCallsNeverReturnAnExistingPath(
            @ForAll @AlphaChars @StringLength(min = 1, max = 6) String lot,
            @ForAll @IntRange(min = 1, max = 8) int attempts
    ) throws IOException {
        String name = lot + ".spd";
        Set<String> used = new HashSet<>();
        for (int i = 0; i < attempts; i++) {
            Path chosen = ReloadExecutionService.uniqueStagingPath(temp, name);
            String base = chosen.getFileName().toString();
            assertThat(used).doesNotContain(base);
            used.add(base);
            // Materialize it so the next call sees it as taken.
            Files.createFile(chosen);
        }
        assertThat(used).hasSize(attempts);
    }

    @Property(tries = 30)
    void variantsPreserveTheExtension(
            @ForAll @AlphaChars @StringLength(min = 1, max = 6) String stem,
            @ForAll @IntRange(min = 1, max = 5) int collisions
    ) throws IOException {
        String name = stem + ".stdf";
        for (int i = 0; i < collisions; i++) {
            Files.createFile(ReloadExecutionService.uniqueStagingPath(temp, name));
        }
        Path chosen = ReloadExecutionService.uniqueStagingPath(temp, name);
        assertThat(chosen.getFileName().toString()).endsWith(".stdf");
    }

    @Property(tries = 20)
    void extensionlessNamesAreHandled(
            @ForAll @AlphaChars @StringLength(min = 1, max = 8) String stem
    ) throws IOException {
        Files.createFile(ReloadExecutionService.uniqueStagingPath(temp, stem));
        Path chosen = ReloadExecutionService.uniqueStagingPath(temp, stem);
        assertThat(Files.exists(chosen)).isFalse();
    }
}

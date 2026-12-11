package com.github.rahulsom.formal;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class LauncherPublicationTest {
    @TempDir
    Path directory;

    static Stream<Arguments> failures() {
        return Stream.of("accessDenied", "alreadyExists", "other")
                .flatMap(failure ->
                        Stream.of("file", "missing", "directory").map(target -> Arguments.of(failure, target)));
    }

    @ParameterizedTest(name = "{0} with {1} at destination")
    @MethodSource("failures")
    void reusesOnlyCompletedWinnersAndAlwaysCleansStaging(String error, String target) throws Exception {
        var launcher = directory.resolve("allium.exe");
        if (target.equals("file")) Files.writeString(launcher, "verified launcher");
        if (target.equals("directory")) Files.createDirectory(launcher);
        var failure = switch (error) {
            case "accessDenied" -> new AccessDeniedException(launcher.toString());
            case "alreadyExists" -> new FileAlreadyExistsException(launcher.toString());
            default -> new IOException("Unrelated publication failure");
        };
        AlliumDistribution.LauncherWriter writer = staged -> Files.writeString(staged, "verified launcher");
        AlliumDistribution.LauncherMover mover = (staged, destination) -> {
            assertEquals(launcher, destination);
            assertEquals("verified launcher", Files.readString(staged));
            assertFalse(staged.equals(destination));
            throw failure;
        };
        if (target.equals("file") && !error.equals("other")) {
            assertDoesNotThrow(() -> AlliumDistribution.stageAndPublish(launcher, writer, mover));
        } else {
            assertSame(
                    failure,
                    assertThrows(IOException.class, () -> AlliumDistribution.stageAndPublish(launcher, writer, mover)));
        }
        if (target.equals("file")) assertEquals("verified launcher", Files.readString(launcher));
        if (target.equals("directory")) assertTrue(Files.isDirectory(launcher));
        if (target.equals("missing")) assertFalse(Files.exists(launcher));
        try (var files = Files.list(directory)) {
            assertEquals(target.equals("missing") ? List.of() : List.of(launcher), files.toList());
        }
    }
}

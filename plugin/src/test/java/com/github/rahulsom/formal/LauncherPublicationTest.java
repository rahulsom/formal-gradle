package com.github.rahulsom.formal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.catchThrowable;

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
                .flatMap(failure -> Stream.of("file", "different", "empty", "missing", "directory")
                        .map(target -> Arguments.of(failure, target)));
    }

    @ParameterizedTest(name = "{0} with {1} at destination")
    @MethodSource("failures")
    void reusesOnlyCompletedWinnersAndAlwaysCleansStaging(String error, String target) throws Exception {
        var launcher = directory.resolve("allium.exe");
        if (target.equals("file")) Files.writeString(launcher, "verified launcher");
        if (target.equals("different")) Files.writeString(launcher, "corrupted winner");
        if (target.equals("empty")) Files.writeString(launcher, "");
        if (target.equals("directory")) Files.createDirectory(launcher);
        var failure = switch (error) {
            case "accessDenied" -> new AccessDeniedException(launcher.toString());
            case "alreadyExists" -> new FileAlreadyExistsException(launcher.toString());
            default -> new IOException("Unrelated publication failure");
        };
        AlliumDistribution.LauncherWriter writer = staged -> Files.writeString(staged, "verified launcher");
        AlliumDistribution.LauncherMover mover = (staged, destination) -> {
            assertThat(destination).isEqualTo(launcher);
            assertThat(Files.readString(staged)).isEqualTo("verified launcher");
            assertThat(staged).isNotEqualTo(destination);
            throw failure;
        };
        if (target.equals("file") && !error.equals("other")) {
            assertThatCode(() -> AlliumDistribution.stageAndPublish(launcher, writer, mover))
                    .doesNotThrowAnyException();
        } else {
            assertThat(catchThrowable(() -> AlliumDistribution.stageAndPublish(launcher, writer, mover)))
                    .isSameAs(failure);
        }
        if (target.equals("file")) assertThat(Files.readString(launcher)).isEqualTo("verified launcher");
        if (target.equals("different")) assertThat(Files.readString(launcher)).isEqualTo("corrupted winner");
        if (target.equals("empty")) assertThat(Files.readString(launcher)).isEqualTo("");
        if (target.equals("directory")) assertThat(launcher).isDirectory();
        if (target.equals("missing")) assertThat(launcher).doesNotExist();
        try (var files = Files.list(directory)) {
            assertThat(files.toList()).isEqualTo(target.equals("missing") ? List.of() : List.of(launcher));
        }
    }
}

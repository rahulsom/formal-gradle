package com.github.rahulsom.formal;

import java.net.URI;
import java.util.List;
import org.gradle.api.GradleException;
import org.gradle.api.Project;
import org.gradle.api.artifacts.repositories.IvyArtifactRepository;

final class VerifierRepository {
    private VerifierRepository() {}

    static String upstream(VerificationTask.Tool tool) {
        return switch (tool) {
            case TLC -> "https://github.com/tlaplus/tlaplus/releases/download";
            case ALLIUM -> AlliumDistribution.DEFAULT_DOWNLOAD_BASE_URL;
            case ALLOY -> "https://repo.maven.apache.org/maven2/";
            case LEAN -> "https://github.com/leanprover/lean4/releases/download";
        };
    }

    static void add(Project project, String language, VerificationTask.Tool tool, String url) {
        var uri = URI.create(url);
        if (!uri.isAbsolute()
                || uri.isOpaque()
                || !List.of("https", "file").contains(uri.getScheme())
                || uri.getUserInfo() != null
                || uri.getQuery() != null
                || uri.getFragment() != null) {
            throw new GradleException(
                    "Expected an HTTPS or file verifier repository URL without credentials, query, or fragment");
        }
        var group = switch (tool) {
            case TLC -> "org.lamport";
            case ALLIUM -> "org.juxt";
            case ALLOY -> "org.alloytools";
            case LEAN -> "leanprover";
        };
        var module = switch (tool) {
            case TLC -> "tla2tools";
            case ALLIUM -> "allium";
            case ALLOY -> "org.alloytools.alloy.dist";
            case LEAN -> "lean4";
        };
        project.getRepositories().exclusiveContent(content -> {
            content.forRepository(() -> {
                if (tool == VerificationTask.Tool.ALLOY) {
                    return project.getRepositories().maven(repository -> {
                        repository.setName(language + "Releases");
                        repository.setUrl(uri);
                    });
                }
                return project.getRepositories().ivy(repository -> {
                    repository.setName(language + "Releases");
                    repository.setUrl(uri);
                    repository.patternLayout(pattern -> pattern.artifact(
                            tool == VerificationTask.Tool.TLC
                                    ? "v[revision]/[artifact].[ext]"
                                    : tool == VerificationTask.Tool.LEAN
                                            ? "v[revision]/lean-[revision]-[classifier].[ext]"
                                            : "v[revision]/[artifact]-[classifier].[ext]"));
                    repository.metadataSources(IvyArtifactRepository.MetadataSources::artifact);
                });
            });
            content.filter(filter -> filter.includeModule(group, module));
        });
    }
}

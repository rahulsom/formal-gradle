// tag::tool-repositories.settings[]
dependencyResolutionManagement {
    repositories {
        mavenCentral()
        exclusiveContent {
            forRepository {
                ivy {
                    url = uri(
                        providers.gradleProperty("formal.tlaps.downloadBaseUrl")
                            .orElse("https://github.com/tlaplus/tlapm/releases/download").get()
                    )
                    patternLayout { artifact("[revision]/[artifact]-[revision]-[classifier].[ext]") }
                    metadataSources { artifact() }
                }
            }
            filter { includeModule("org.tlaplus", "tlapm") }
        }
        exclusiveContent {
            forRepository {
                ivy {
                    url = uri("https://github.com/tlaplus/tlaplus/releases/download")
                    patternLayout { artifact("v[revision]/[artifact].[ext]") }
                    metadataSources { artifact() }
                }
            }
            filter { includeModule("org.lamport", "tla2tools") }
        }
        exclusiveContent {
            forRepository {
                ivy {
                    url = uri(
                        providers.gradleProperty("formal.allium.downloadBaseUrl")
                            .orElse("https://github.com/juxt/allium-tools/releases/download").get()
                    )
                    patternLayout { artifact("v[revision]/[artifact]-[classifier].[ext]") }
                    metadataSources { artifact() }
                }
            }
            filter { includeModule("org.juxt", "allium") }
        }
    }
}
// end::tool-repositories.settings[]

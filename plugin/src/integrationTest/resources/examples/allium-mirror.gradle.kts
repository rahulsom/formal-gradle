// tag::allium-mirror[]
allium {
    downloadBaseUrl.set(
        providers.gradleProperty("formal.allium.downloadBaseUrl")
            .orElse(layout.projectDirectory.dir("allium-mirror").asFile.toURI().toString())
    )
}
// end::allium-mirror[]

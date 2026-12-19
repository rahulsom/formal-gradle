// tag::alloy-local[]
alloy {
    commandLine.set(listOf("java", "-jar", file("tools/org.alloytools.alloy.dist.jar").absolutePath, "exec"))
    excludes.add("lib/**")
}
// end::alloy-local[]

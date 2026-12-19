// tag::runtime-options[]
tlaplus {
    arguments.set(listOf("-workers", "1", "-seed", "1", "-fp", "0", "-fpmem", "0.1"))
    jvmArguments.set(listOf("-Xmx256m"))
    toolSha256.set("936a262061c914694dfd669a543be24573c45d5aa0ff20a8b96b23d01e050e88")
}
alloy {
    jvmArguments.set(listOf("-Xmx256m"))
}
// end::runtime-options[]

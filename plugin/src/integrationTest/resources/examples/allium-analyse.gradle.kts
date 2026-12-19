// tag::allium-analyse[]
allium {
    val launcher = fileTree("tools/allium") {
        include("allium", "allium.exe")
    }.singleFile
    commandLine.set(listOf(launcher.absolutePath, "analyse"))
}
// end::allium-analyse[]

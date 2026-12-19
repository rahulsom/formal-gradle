// tag::source-overrides[]
allium {
    sourceDirectory.set(layout.projectDirectory.dir("specs/allium"))
    includes.set(listOf("core/**/*.allium"))
    excludes.add("**/draft-*.allium")
}
// end::source-overrides[]

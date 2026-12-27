// tag::quint-apalache[]
tlaplus {
    quintRepository()
    apalacheRepository()
    quintEnabled.set(true)
    apalacheEnabled.set(true)
    quintIncludes.set(listOf("quint/**/*.qnt"))
    apalacheIncludes.set(listOf("symbolic/**/*.tla"))
    apalacheArguments.add("--inv=Bounded")
}
// end::quint-apalache[]

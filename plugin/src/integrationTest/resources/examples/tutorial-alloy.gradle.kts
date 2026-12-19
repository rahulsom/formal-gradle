// tag::tutorial-alloy[]
plugins {
    id("io.github.rahulsom.formal.alloy") version "VERSION"
}

alloy {
    repository()
    requireExpectations.set(true)
}
// end::tutorial-alloy[]

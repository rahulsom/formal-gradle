// tag::task-import[]
import com.github.rahulsom.formal.VerificationTask
// end::task-import[]

plugins {
    id("io.github.rahulsom.formal.allium")
    id("io.github.rahulsom.formal.tlaplus")
    id("io.github.rahulsom.formal.alloy")
}

// tag::task-directories[]
tasks.withType<VerificationTask>().configureEach {
    reportDirectory.set(layout.buildDirectory.dir("verification-reports/$name"))
    toolDirectory.set(layout.buildDirectory.dir("verifier-cache/$name"))
}
// end::task-directories[]

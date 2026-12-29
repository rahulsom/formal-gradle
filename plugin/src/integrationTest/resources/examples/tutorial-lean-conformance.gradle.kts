// tag::tutorial-lean-conformance[]
repositories {
    mavenCentral()
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}

val leanCheck = tasks.named<com.github.rahulsom.formal.VerificationTask>("leanCheck")

tasks.processTestResources {
    from(leanCheck.flatMap { it.reportDirectory.file("DiscountCases.lean/verification.log") }) {
        rename { "discount-cases.tsv" }
    }
}
// end::tutorial-lean-conformance[]

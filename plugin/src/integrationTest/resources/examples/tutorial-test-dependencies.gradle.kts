// tag::tutorial-test-dependencies[]
group = "sample"

repositories {
    mavenCentral()
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.assertj:assertj-core:3.27.7")
}
// end::tutorial-test-dependencies[]

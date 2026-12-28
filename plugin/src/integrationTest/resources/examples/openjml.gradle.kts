import com.github.rahulsom.formal.OpenJmlRunTask
import com.github.rahulsom.formal.OpenJmlTask

// tag::openjml-version[]
openjml {
    version.set("21.0.29")
}
// end::openjml-version[]

// tag::openjml-options[]
openjml {
    arguments.add("--progress")
}

tasks.named<OpenJmlTask>("openjmlCheck") {
    arguments.add("--timeout=30")
}

tasks.named<OpenJmlRunTask>("openjmlRacRun") {
    arguments.set(listOf("hello world"))
}
// end::openjml-options[]

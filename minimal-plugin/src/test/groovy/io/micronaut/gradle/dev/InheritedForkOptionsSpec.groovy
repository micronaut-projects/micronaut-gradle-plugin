package io.micronaut.gradle.dev

import org.gradle.api.Project
import org.gradle.api.tasks.JavaExec
import org.gradle.testfixtures.ProjectBuilder
import spock.lang.Specification

class InheritedForkOptionsSpec extends Specification {

    private final Project project = ProjectBuilder.builder().build()
    private final JavaExec run = project.tasks.register("run", JavaExec).get()
    private final JavaExec dev = project.tasks.register("mnDev", JavaExec).get()

    def "the development task takes the JVM arguments, system properties, environment and heap sizes of run"() {
        given:
        run.jvmArgs("-Dfrom.jvm.args=run", "-XX:+UseSerialGC")
        run.systemProperty("micronaut.environments", "h2")
        run.systemProperty("flag", null)
        run.environment("FROM_RUN", "run")
        run.minHeapSize = "64m"
        run.maxHeapSize = "320m"

        when:
        def inherited = InheritedForkOptions.of(run, System::getenv).remainder(dev)

        then:
        inherited.jvmArgs() == ["-Dfrom.jvm.args=run", "-XX:+UseSerialGC"]
        inherited.systemProperties() == ["micronaut.environments": "h2", "flag": null]
        // the variables the build has were not added by it
        inherited.environment() == ["FROM_RUN": "run"]
        inherited.minHeapSize() == "64m"
        inherited.maxHeapSize() == "320m"

        when:
        inherited.applyTo(dev)

        then:
        dev.jvmArgs.containsAll(["-Dfrom.jvm.args=run", "-XX:+UseSerialGC"])
        dev.systemProperties["micronaut.environments"] == "h2"
        dev.environment["FROM_RUN"] == "run"
        dev.maxHeapSize == "320m"
    }

    def "what the development task sets itself wins, however either task sets it"() {
        given:
        run.jvmArgs("--enable-native-access=ALL-UNNAMED", "-Draw=run", "-Dboth=run", "-Xmx1g", "-Xms128m")
        run.systemProperty("set.by.property", "run")
        run.systemProperty("set.by.argument", "run")
        run.environment("SHARED", "run")
        run.environment("MODE", "run")
        dev.jvmArgs("--enable-native-access=ALL-UNNAMED", "-Dset.by.argument=mnDev", "-Xms256m")
        dev.systemProperty("raw", "mnDev")
        dev.systemProperty("set.by.property", "mnDev")
        dev.environment("SHARED", "run")
        dev.environment("MODE", "mnDev")
        dev.maxHeapSize = "512m"

        when:
        def inherited = InheritedForkOptions.of(run, System::getenv).remainder(dev)

        then:
        inherited.jvmArgs() == ["-Dboth=run"]
        inherited.systemProperties().isEmpty()
        inherited.environment().isEmpty()
        inherited.minHeapSize() == null
        inherited.maxHeapSize() == null
    }

    def "nothing is taken without a task to take it from"() {
        expect:
        !InheritedForkOptions.from(project, "missing").present
    }

    def "an option and its operand are taken as one, so distinct opens are both kept"() {
        given:
        run.jvmArgs("--add-opens", "java.base/java.lang=ALL-UNNAMED", "--add-opens", "java.base/java.io=ALL-UNNAMED")
        dev.jvmArgs("--add-opens", "java.base/java.util=ALL-UNNAMED", "--add-opens", "java.base/java.io=ALL-UNNAMED")

        when:
        def inherited = InheritedForkOptions.of(run, System::getenv).remainder(dev)

        then:
        inherited.jvmArgs() == ["--add-opens", "java.base/java.lang=ALL-UNNAMED"]
    }

    def "a JVM option the development task sets with another value is not taken, which would come last and win"() {
        given:
        run.jvmArgs("-XX:MaxMetaspaceSize=128m", "-XX:-UseSerialGC", "-Xss1m", "-XX:+ExitOnOutOfMemoryError",
            "-XX:CompileCommand=quiet", "-XX:DisableIntrinsic=_hashCode", "-XX:ControlIntrinsic=-_getClass")
        dev.jvmArgs("-XX:MaxMetaspaceSize=256m", "-XX:+UseSerialGC", "-Xss2m", "-XX:CompileCommand=exclude,example/Slow.run",
            "-XX:DisableIntrinsic=_dsin", "-XX:ControlIntrinsic=-_dcos")

        when:
        def inherited = InheritedForkOptions.of(run, System::getenv).remainder(dev)

        then: "but the options the JVM adds up, which are taken"
        inherited.jvmArgs() == ["-XX:+ExitOnOutOfMemoryError", "-XX:CompileCommand=quiet", "-XX:DisableIntrinsic=_hashCode",
            "-XX:ControlIntrinsic=-_getClass"]
    }

    def "the collector the development task selects is the only one selected, which the JVM requires"() {
        given:
        run.jvmArgs("-XX:+UseG1GC", "-XX:-UseZGC", "-XX:+UseParallelGC")
        dev.jvmArgs("-XX:+UseSerialGC")

        when:
        InheritedForkOptions.of(run, System::getenv).applyTo(dev)

        then: "a collector turned off selects none, and is taken"
        dev.jvmArgs == ["-XX:+UseSerialGC", "-XX:-UseZGC"]
    }

    def "a collector the development task turns off is not selected again"() {
        given:
        run.jvmArgs("-XX:+UseG1GC")
        dev.jvmArgs("-XX:-UseG1GC")

        when:
        InheritedForkOptions.of(run, System::getenv).applyTo(dev)

        then:
        dev.jvmArgs == ["-XX:-UseG1GC"]
    }

    def "a collector the development task turns on and then off selects none, and the collector of run is taken"() {
        given:
        run.jvmArgs("-XX:+UseParallelGC")
        dev.jvmArgs("-XX:+UseG1GC", "-XX:-UseG1GC")

        when:
        InheritedForkOptions.of(run, System::getenv).applyTo(dev)

        then: "the JVM keeps the last of a collector's options"
        dev.jvmArgs == ["-XX:+UseG1GC", "-XX:-UseG1GC", "-XX:+UseParallelGC"]
    }

    def "a collector the development task turns off and then on is the only one selected"() {
        given:
        run.jvmArgs("-XX:+UseParallelGC")
        dev.jvmArgs("-XX:-UseG1GC", "-XX:+UseG1GC")

        when:
        InheritedForkOptions.of(run, System::getenv).applyTo(dev)

        then:
        dev.jvmArgs == ["-XX:-UseG1GC", "-XX:+UseG1GC"]
    }

    def "a module the development task patches is not patched again, whichever way either task writes it"() {
        given:
        run.jvmArgs("--patch-module", "java.base=/run/base.jar", "--patch-module=java.sql=/run/sql.jar",
            "--patch-module=java.xml=/run/xml.jar", "--patch-module", "java.logging=/run/logging.jar")
        dev.jvmArgs("--patch-module=java.base=/dev/base.jar", "--patch-module", "java.sql=/dev/sql.jar")

        when:
        def inherited = InheritedForkOptions.of(run, System::getenv).remainder(dev)

        then: "the patches of other modules are taken"
        inherited.jvmArgs() == ["--patch-module=java.xml=/run/xml.jar", "--patch-module", "java.logging=/run/logging.jar"]
    }

    def "the path of modules the development task sets is the one the JVM gets, whichever way either task writes it"() {
        given:
        run.jvmArgs(runPath)
        dev.jvmArgs(devPath)

        when:
        InheritedForkOptions.of(run, System::getenv).applyTo(dev)

        then:
        dev.jvmArgs == devPath

        where:
        runPath                                                  | devPath
        ["--module-path=run-mods"]                               | ["-p", "dev-mods"]
        ["-p", "run-mods"]                                       | ["--module-path=dev-mods"]
        ["--module-path", "run-mods"]                            | ["-p", "dev-mods"]
        ["--upgrade-module-path=run-up"]                         | ["--upgrade-module-path", "dev-up"]
    }

    def "a path of modules only the run task sets is taken"() {
        given:
        run.jvmArgs("--module-path=run-mods", "--upgrade-module-path", "run-up")
        dev.jvmArgs("-p", "dev-mods")

        when:
        InheritedForkOptions.of(run, System::getenv).applyTo(dev)

        then:
        dev.jvmArgs == ["-p", "dev-mods", "--upgrade-module-path", "run-up"]
    }

    def "what the development task sets after the options are read, as when the configuration cache is reused, wins"() {
        given: "the options read, and stored as the configuration cache stores them"
        run.systemProperty("set.later", "run")
        run.environment("SET_LATER", "run")
        run.jvmArgs("-Dlater.argument=run")
        def bytes = new ByteArrayOutputStream()
        new ObjectOutputStream(bytes).withCloseable { it.writeObject(InheritedForkOptions.of(run, System::getenv)) }
        def stored = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray())).withCloseable { it.readObject() as InheritedForkOptions }

        when: "the development task sets them itself before it runs, as a doFirst action does"
        dev.systemProperty("set.later", "mnDev")
        dev.environment("SET_LATER", "mnDev")
        dev.systemProperty("later.argument", "mnDev")
        stored.applyTo(dev)

        then:
        dev.systemProperties["set.later"] == "mnDev"
        dev.environment["SET_LATER"] == "mnDev"
        dev.systemProperties["later.argument"] == "mnDev"
        !dev.jvmArgs.contains("-Dlater.argument=run")
    }
}

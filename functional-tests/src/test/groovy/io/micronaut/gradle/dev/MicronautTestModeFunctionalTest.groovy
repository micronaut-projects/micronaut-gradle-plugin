package io.micronaut.gradle.dev

import io.micronaut.gradle.fixtures.AbstractEagerConfiguringFunctionalTest
import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.TaskOutcome
import org.gradle.testkit.runner.UnexpectedBuildFailure
import spock.lang.Requires
import spock.lang.Shared
import spock.lang.Timeout

import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class MicronautTestModeFunctionalTest extends AbstractEagerConfiguringFunctionalTest {

    @Shared
    private final String kotlin2Version = System.getProperty("kotlin2Version")
    @Shared
    private final String ksp2Version = System.getProperty("ksp2Version")

    // the Kotlin the launcher compiles with, the Build Tools API it uses being of Kotlin 2.4
    private static final String EMBEDDED_KOTLIN_VERSION = "2.4.10"
    private static final Duration STARTUP_TIMEOUT = Duration.ofMinutes(3)
    private static final Duration RERUN_TIMEOUT = Duration.ofSeconds(90)
    // how long cleanup waits for a build that is still running, say compiling, before the launcher it would start
    private static final Duration BUILD_END_TIMEOUT = Duration.ofMinutes(3)

    // the build running mnTest in the background, if any
    private CompletableFuture<Object> run

    def cleanup() {
        // a failed run leaves nothing behind: the launchers of this project, which the build running in this JVM started,
        // and the build, which may not have started its launcher yet
        long deadline = System.nanoTime() + BUILD_END_TIMEOUT.toNanos()
        while (true) {
            launchers().each { destroy(it) }
            if (run == null || run.done) {
                break
            }
            if (System.nanoTime() > deadline) {
                throw new IllegalStateException("The build running mnTest did not end within $BUILD_END_TIMEOUT")
            }
            try {
                run.get(1, TimeUnit.SECONDS)
            } catch (java.util.concurrent.TimeoutException ignored) {
                // still building: look for the launcher again
            }
        }
    }

    def "the manifest of test mode describes the tests and the mnTest task is registered"() {
        given:
        writeProject("""
            dev {
                test {
                    selection = "all"
                    initialRun = false
                    reportPath = "/reports/tests/"
                    liveReloadPort = 35740
                    parameters.put("junit.jupiter.execution.parallel.enabled", "false")
                }
            }
        """)

        when:
        def result = build("mnTestManifest")

        then:
        result.task(":mnTestManifest").outcome == TaskOutcome.SUCCESS
        def manifest = manifest()
        manifest."micronaut.dev.mode" == "test"
        manifest."micronaut.dev.main-class" == "example.Application"
        manifest."micronaut.dev.sources.java".endsWith(path("src", "main", "java"))
        manifest."micronaut.dev.test.sources.java".endsWith(path("src", "test", "java"))
        manifest."micronaut.dev.test.resources.config".endsWith(path("src", "test", "resources"))
        manifest."micronaut.dev.compile.java.output".endsWith(path("build", "classes", "java", "main"))
        manifest."micronaut.dev.test.compile.java.output".endsWith(path("build", "classes", "java", "test"))
        manifest."micronaut.dev.test.compile.java.options" == "@test-java-options.argfile"
        manifest."micronaut.dev.test.compile-classpath" == "@test-compile.argfile"
        manifest."micronaut.dev.test.processor-path" == "@test-processors.argfile"
        manifest."micronaut.dev.test.runner" == "junit-platform"
        manifest."micronaut.dev.test.selection" == "all"
        manifest."micronaut.dev.test.initial-run" == "false"
        manifest."micronaut.dev.test.html-report-path" == "/reports/tests/"
        manifest."micronaut.dev.livereload.port" == "35740"
        manifest."micronaut.dev.generations" == file("build/micronaut-dev/test/generations").canonicalPath
        manifest."micronaut.dev.test.parameters.junit.jupiter.execution.parallel.enabled" == "false"
        manifest."micronaut.dev.test.reports".endsWith(path("build", "test-results", "mnTest"))
        manifest."micronaut.dev.test.html-report".endsWith(path("build", "reports", "tests", "mnTest"))
        file("build/micronaut-dev/test/test-compile.argfile").readLines().any { it.contains("junit-jupiter-api") }
        file("build/micronaut-dev/test/test-processors.argfile").readLines().any { it.contains("micronaut-inject-java") }

        and: "the tests' outputs are reloadable ahead of the application's, and the run-mode manifest is left alone"
        def reloadable = manifest."micronaut.dev.reloadable".split(File.pathSeparator).toList()
        int testClasses = reloadable.findIndexOf { it.endsWith(path("classes", "java", "test")) }
        int mainClasses = reloadable.findIndexOf { it.endsWith(path("classes", "java", "main")) }
        testClasses >= 0
        testClasses < mainClasses
        reloadable.any { it.endsWith(path("resources", "test")) }
        !file("build/micronaut-dev/dev.properties").exists()

        when:
        def tasks = build("tasks", "--all")

        then:
        tasks.output.contains("mnTest - Runs the tests in test mode")

        when: "the configuration cache stores the manifest task and reuses it"
        file("build/micronaut-dev").deleteDir()
        def stored = build("mnTestManifest", "--configuration-cache")
        def reused = build("mnTestManifest", "--configuration-cache")

        then:
        stored.output.contains("Configuration cache entry stored")
        reused.output.contains("Reusing configuration cache")
        this.manifest()."micronaut.dev.mode" == "test"
    }

    def "test mode has its own LiveReload port and generations, apart from development mode's, so that both run at once"() {
        given:
        writeProject()

        when:
        build("mnDevManifest", "mnTestManifest")
        def dev = new Properties()
        file("build/micronaut-dev/dev.properties").withInputStream { dev.load(it) }
        def test = manifest()

        then:
        dev."micronaut.dev.livereload.port" == "35729"
        test."micronaut.dev.livereload.port" == "35730"
        dev."micronaut.dev.generations" == file("build/micronaut-dev/generations").canonicalPath
        test."micronaut.dev.generations" == file("build/micronaut-dev/test/generations").canonicalPath

        when: "each port is set on its own"
        buildFile << """
            micronaut.dev {
                liveReload { port = 35801 }
                test { liveReloadPort = 35802 }
            }
        """
        build("mnDevManifest", "mnTestManifest")
        file("build/micronaut-dev/dev.properties").withInputStream { dev.load(it) }
        test = manifest()

        then:
        dev."micronaut.dev.livereload.port" == "35801"
        test."micronaut.dev.livereload.port" == "35802"
    }

    @Requires({ os.macOs })
    def "mnTest watches through the native macOS service"() {
        given:
        writeProject()

        when:
        def result = build("dependencies", "--configuration", "mnTestRuntime")

        then:
        result.output.contains("io.micronaut:micronaut-runtime-osx")
    }

    def "a module substituted on the test runtime classpath is replaced on the mnTest launch classpath"() {
        given:
        writeProject()
        published("example", "original")
        published("example", "replacement")
        buildFile << """
            repositories {
                maven { url = uri("local-repository") }
            }
            dependencies {
                testRuntimeOnly("example:original:1.0")
            }
            configurations.testRuntimeClasspath {
                resolutionStrategy.dependencySubstitution {
                    substitute(module("example:original")).using(module("example:replacement:1.0"))
                }
            }
            tasks.register("testClasspath") {
                def classpath = tasks.named("mnTest", JavaExec).map { it.classpath }
                doLast {
                    classpath.get().files.each { println("TEST-CLASSPATH " + it.name) }
                }
            }
        """

        when:
        def result = build("testClasspath")

        then:
        def launch = result.output.readLines().findAll { it.startsWith("TEST-CLASSPATH ") }
        launch.contains("TEST-CLASSPATH replacement-1.0.jar")
        !launch.contains("TEST-CLASSPATH original-1.0.jar")
        launch.any { it.startsWith("TEST-CLASSPATH micronaut-dev-") }

        when: "the configuration cache stores the launch classpath and reuses it"
        def stored = build("testClasspath", "--configuration-cache")
        def reused = build("testClasspath", "--configuration-cache")

        then:
        stored.output.contains("Configuration cache entry stored")
        reused.output.contains("Reusing configuration cache")
        def reusedLaunch = reused.output.readLines().findAll { it.startsWith("TEST-CLASSPATH ") }
        reusedLaunch.contains("TEST-CLASSPATH replacement-1.0.jar")
        !reusedLaunch.contains("TEST-CLASSPATH original-1.0.jar")
    }

    def "a version a rule of the test runtime classpath does not replace is kept on the mnTest launch classpath"() {
        given:
        writeProject()
        published("example", "original")
        published("example", "original", "2.0")
        published("example", "replacement")
        buildFile << """
            repositories {
                maven { url = uri("local-repository") }
            }
            dependencies {
                testRuntimeOnly("example:original:1.0")
                // a module of test mode alone, as the launcher's are, that requests a version the rule does not replace
                mnTestRuntime("example:original:2.0")
            }
            configurations.testRuntimeClasspath {
                resolutionStrategy.dependencySubstitution {
                    substitute(module("example:original:1.0")).using(module("example:replacement:1.0"))
                }
            }
        """
        testClasspathTask()

        when:
        def launch = testClasspath(build("testClasspath"))

        then:
        launch.contains("replacement-1.0.jar")
        launch.contains("original-2.0.jar")
        !launch.contains("original-1.0.jar")
    }

    def "a module substituted with the test fixtures of another module is the fixtures on the mnTest launch classpath"() {
        given:
        writeProject()
        published("example", "original")
        publishedWithTestFixtures("example", "replacement")
        buildFile << """
            repositories {
                maven { url = uri("local-repository") }
            }
            dependencies {
                testRuntimeOnly("example:original:1.0")
            }
            configurations.testRuntimeClasspath {
                resolutionStrategy.dependencySubstitution {
                    substitute(module("example:original")).using(variant(module("example:replacement:1.0")) {
                        capabilities { requireCapability("example:replacement-test-fixtures") }
                    })
                }
            }
        """
        testClasspathTask()

        when:
        def launch = testClasspath(build("testClasspath"))

        then:
        launch.contains("replacement-1.0-test-fixtures.jar")
        !launch.contains("replacement-1.0.jar")
        !launch.contains("original-1.0.jar")
    }

    def "a module substituted with its own test fixtures is the fixtures on the mnTest launch classpath"() {
        given:
        writeProject()
        publishedWithTestFixtures("example", "original")
        buildFile << """
            repositories {
                maven { url = uri("local-repository") }
            }
            dependencies {
                testRuntimeOnly("example:original:1.0")
            }
            configurations.testRuntimeClasspath {
                resolutionStrategy.dependencySubstitution {
                    substitute(module("example:original")).using(variant(module("example:original:1.0")) {
                        capabilities { requireCapability("example:original-test-fixtures") }
                    })
                }
            }
        """
        testClasspathTask()

        when:
        def launch = testClasspath(build("testClasspath"))

        then:
        launch.contains("original-1.0-test-fixtures.jar")
        !launch.contains("original-1.0.jar")
    }

    def "a variant a rule of the test runtime classpath selects by attribute alone is the variant on the mnTest launch classpath"() {
        given:
        writeProject()
        publishedWithShadowedVariant("example", "original")
        buildFile << """
            repositories {
                maven { url = uri("local-repository") }
            }
            dependencies {
                testRuntimeOnly("example:original:1.0")
            }
            configurations.testRuntimeClasspath {
                resolutionStrategy.dependencySubstitution {
                    // the same module, version and capability: the shaded JAR, which only its bundling tells apart
                    substitute(module("example:original")).using(variant(module("example:original:1.0")) {
                        attributes {
                            attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling, Bundling.SHADOWED))
                        }
                    })
                }
            }
            tasks.register("gradleTestClasspath") {
                def classpath = configurations.testRuntimeClasspath
                doLast {
                    classpath.files.each { println("GRADLE-TEST-CLASSPATH " + it.name) }
                }
            }
        """
        testClasspathTask()

        when:
        def result = build("gradleTestClasspath", "testClasspath")
        def launch = testClasspath(result)

        then: "Gradle's tests have the shaded JAR, and so does the launch"
        result.output.contains("GRADLE-TEST-CLASSPATH original-1.0-all.jar")
        !result.output.contains("GRADLE-TEST-CLASSPATH original-1.0.jar")
        launch.contains("original-1.0-all.jar")
        !launch.contains("original-1.0.jar")
    }

    def "a variant a rule of the test runtime classpath selects by an attribute the classpath does not request is the variant on the mnTest launch classpath"() {
        given:
        writeProject()
        publishedWithShadowedVariant("example", "original")
        buildFile << """
            repositories {
                maven { url = uri("local-repository") }
            }
            dependencies {
                testRuntimeOnly("example:original:1.0")
            }
            configurations.testRuntimeClasspath {
                resolutionStrategy.dependencySubstitution {
                    substitute(module("example:original")).using(variant(module("example:original:1.0")) {
                        attributes {
                            attribute(Attribute.of("com.example.flavor", String), "special")
                        }
                    })
                }
            }
            tasks.register("gradleTestClasspath") {
                def classpath = configurations.testRuntimeClasspath
                doLast {
                    classpath.files.each { println("GRADLE-TEST-CLASSPATH " + it.name) }
                }
            }
        """
        testClasspathTask()

        when:
        def result = build("gradleTestClasspath", "testClasspath")
        def launch = testClasspath(result)

        then:
        result.output.contains("GRADLE-TEST-CLASSPATH original-1.0-special.jar")
        !result.output.contains("GRADLE-TEST-CLASSPATH original-1.0.jar")
        launch.contains("original-1.0-special.jar")
        !launch.contains("original-1.0.jar")
    }

    def "a variant of another module a rule of the test runtime classpath selects by attribute is the variant on the mnTest launch classpath"() {
        given:
        writeProject()
        published("example", "original")
        publishedWithShadowedVariant("example", "replacement")
        buildFile << """
            repositories {
                maven { url = uri("local-repository") }
            }
            dependencies {
                testRuntimeOnly("example:original:1.0")
            }
            configurations.testRuntimeClasspath {
                resolutionStrategy.dependencySubstitution {
                    substitute(module("example:original")).using(variant(module("example:replacement:1.0")) {
                        attributes {
                            attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling, Bundling.SHADOWED))
                        }
                    })
                }
            }
        """
        testClasspathTask()

        when:
        def launch = testClasspath(build("testClasspath"))

        then:
        launch.contains("replacement-1.0-all.jar")
        !launch.contains("replacement-1.0.jar")
        !launch.contains("original-1.0.jar")
    }

    def "a flavor a rule of the test runtime classpath selects of a module with no default flavor is the flavor on the mnTest launch classpath"() {
        given:
        writeProject()
        publishedWithFlavors("example", "original")
        buildFile << """
            repositories {
                maven { url = uri("local-repository") }
            }
            dependencies {
                testRuntimeOnly("example:original:1.0")
            }
            configurations.testRuntimeClasspath {
                resolutionStrategy.dependencySubstitution {
                    // without the rule neither flavor is selected: the module's two variants differ by flavor alone
                    substitute(module("example:original")).using(variant(module("example:original:1.0")) {
                        attributes {
                            attribute(Attribute.of("com.example.flavor", String), "two")
                        }
                    })
                }
            }
            tasks.register("gradleTestClasspath") {
                def classpath = configurations.testRuntimeClasspath
                doLast {
                    classpath.files.each { println("GRADLE-TEST-CLASSPATH " + it.name) }
                }
            }
        """
        testClasspathTask()

        when:
        def result = build("gradleTestClasspath", "testClasspath")
        def launch = testClasspath(result)

        then:
        result.output.contains("GRADLE-TEST-CLASSPATH original-1.0-two.jar")
        launch.contains("original-1.0-two.jar")
        !launch.contains("original-1.0-one.jar")
    }

    def "a version a rule of the test runtime classpath gives a BOM a module imports is the version of the platform on the mnTest launch classpath"() {
        given:
        writeProject()
        publishedPlatform("example", "bom", "1.0")
        publishedPlatform("example", "bom", "2.0")
        published("example", "managed", "1.0")
        published("example", "managed", "2.0")
        published("example", "library")
        // the library's Gradle module metadata imports the BOM as a platform, which manages the module it uses
        file("local-repository/example/library/1.0/library-1.0.pom").text = """
            <project>
                <!-- do_not_remove: published-with-gradle-metadata -->
                <modelVersion>4.0.0</modelVersion>
                <groupId>example</groupId>
                <artifactId>library</artifactId>
                <version>1.0</version>
            </project>
        """.stripIndent().trim()
        file("local-repository/example/library/1.0/library-1.0.module").text = """
            {
                "formatVersion": "1.1",
                "component": { "group": "example", "module": "library", "version": "1.0" },
                "variants": [
                    {
                        "name": "runtimeElements",
                        "attributes": {
                            "org.gradle.category": "library",
                            "org.gradle.dependency.bundling": "external",
                            "org.gradle.libraryelements": "jar",
                            "org.gradle.usage": "java-runtime"
                        },
                        "dependencies": [
                            {
                                "group": "example", "module": "bom", "version": { "requires": "1.0" },
                                "attributes": { "org.gradle.category": "platform" }
                            },
                            { "group": "example", "module": "managed" }
                        ],
                        "files": [ { "name": "library-1.0.jar", "url": "library-1.0.jar" } ]
                    }
                ]
            }
        """.stripIndent().trim()
        buildFile << """
            repositories {
                maven { url = uri("local-repository") }
            }
            dependencies {
                testRuntimeOnly("example:library:1.0")
            }
            configurations.testRuntimeClasspath {
                resolutionStrategy.eachDependency { details ->
                    if (details.requested.group == "example" && details.requested.name == "bom") {
                        details.useVersion("2.0")
                    }
                }
            }
            tasks.register("gradleTestClasspath") {
                def classpath = configurations.testRuntimeClasspath
                doLast {
                    classpath.files.each { println("GRADLE-TEST-CLASSPATH " + it.name) }
                }
            }
        """
        testClasspathTask()

        when:
        def result = build("gradleTestClasspath", "testClasspath")
        def launch = testClasspath(result)

        then: "Gradle's tests have the module at the version the BOM's rule gives"
        result.output.contains("GRADLE-TEST-CLASSPATH managed-2.0.jar")

        and: "so does the launch: the BOM stays a platform"
        launch.contains("library-1.0.jar")
        launch.contains("managed-2.0.jar")
        !launch.contains("managed-1.0.jar")
    }

    def "a version a rule of the test runtime classpath gives a module follows that request alone, not another of the module a substitution replaces"() {
        given:
        writeProject()
        publishedWithTestFixtures("example", "lib")
        published("example", "lib", "2.0")
        published("example", "fixtures")
        buildFile << """
            repositories {
                maven { url = uri("local-repository") }
            }
            dependencies {
                testRuntimeOnly("example:lib:1.0")
                testRuntimeOnly(testFixtures("example:lib:1.0"))
            }
            configurations.testRuntimeClasspath {
                // the version rule first, for both requests of the library, then a substitution of the request of its
                // test fixtures alone, which a version rule of the launch run after it would move too
                resolutionStrategy.eachDependency { details ->
                    if (details.requested.group == "example" && details.requested.name == "lib") {
                        details.useVersion("2.0")
                    }
                }
                resolutionStrategy.dependencySubstitution.all { substitution ->
                    def requested = substitution.requested
                    if (requested instanceof ModuleComponentSelector && requested.module == "lib"
                        && !requested.requestedCapabilities.isEmpty()) {
                        substitution.useTarget("example:fixtures:1.0")
                    }
                }
            }
            tasks.register("gradleTestClasspath") {
                def classpath = configurations.testRuntimeClasspath
                doLast {
                    classpath.files.each { println("GRADLE-TEST-CLASSPATH " + it.name) }
                }
            }
        """
        testClasspathTask()

        when:
        def result = build("gradleTestClasspath", "testClasspath")
        def launch = testClasspath(result)
        def gradle = result.output.readLines().findAll { it.startsWith("GRADLE-TEST-CLASSPATH ") }
            .collect { it.substring("GRADLE-TEST-CLASSPATH ".length()).trim() }
        def example = { List<String> files -> files.findAll { it.startsWith("lib-") || it.startsWith("fixtures-") }.toSet() }

        then: "the launch has, request by request, the modules Gradle's tests have"
        !example(gradle).isEmpty()
        example(launch) == example(gradle)
    }

    def "a version a rule of the test runtime classpath gives a module is the version on the mnTest launch classpath"() {
        given:
        writeProject()
        published("example", "original")
        published("example", "original", "2.0")
        buildFile << """
            repositories {
                maven { url = uri("local-repository") }
            }
            dependencies {
                testRuntimeOnly("example:original:1.0")
            }
            configurations.testRuntimeClasspath {
                resolutionStrategy.eachDependency { details ->
                    if (details.requested.group == "example" && details.requested.name == "original") {
                        details.useVersion("2.0")
                    }
                }
            }
        """
        testClasspathTask()

        when:
        def launch = testClasspath(build("testClasspath"))

        then:
        launch.contains("original-2.0.jar")
        !launch.contains("original-1.0.jar")
    }

    def "the configuration cache stores mnTest and reuses it"() {
        given:
        writeProject()

        when: "in a daemon of its own, which opens what the configuration cache serializes"
        def stored = configureRunner("mnTest", "--dry-run", "--configuration-cache", "--once", "--tests", "example.GreetingTest").withDebug(false).build()
        def reused = configureRunner("mnTest", "--dry-run", "--configuration-cache", "--once", "--tests", "example.GreetingTest").withDebug(false).build()

        then:
        stored.output.contains("Configuration cache entry stored")
        reused.output.contains("Reusing configuration cache")
    }

    def "mnTest runs the tests once, fails with a failing test, and passes once the application is fixed"() {
        given:
        writeProject()
        writeCalculator("a - b")

        when:
        def failed = fails("mnTest", "--once")

        then:
        failed.task(":mnTest").outcome == TaskOutcome.FAILED
        !failed.output.contains("A restricted method")
        def failure = file("build/test-results/mnTest/TEST-example.CalculatorTest.xml")
        failure.text.contains("<failure")
        !file("build/test-results/mnTest/TEST-example.GreetingTest.xml").text.contains("<failure")

        when: "only the passing test is selected"
        def filtered = build("mnTest", "--once", "--tests", "example.GreetingTest")

        then:
        filtered.task(":mnTest").outcome == TaskOutcome.SUCCESS

        when: "the application is fixed"
        writeCalculator("a + b")
        def passed = build("mnTest", "--once")

        then:
        passed.task(":mnTest").outcome == TaskOutcome.SUCCESS
        !file("build/test-results/mnTest/TEST-example.CalculatorTest.xml").text.contains("<failure")
        file("build/test-results/mnTest/TEST-example.GreetingTest.xml").exists()
        file("build/reports/tests/mnTest/index.html").exists()
    }

    def "mnTest runs the tests with the JVM arguments, system properties and environment of test"() {
        given:
        writeProject()
        buildFile << """
            tasks.named("test", Test) {
                systemProperty("micronaut.environments", "h2")
                systemProperty("both", "test")
                environment("FROM_TEST", "test")
                jvmArgs("-Dfrom.test.jvm.args=test")
                maxHeapSize = "320m"
            }
            tasks.named("mnTest", JavaExec) {
                // what mnTest sets itself wins
                systemProperty("both", "mnTest")
            }
        """
        writeSource("src/test/java/example/InheritedTest.java", """
            package example;
            import org.junit.jupiter.api.Test;
            import java.lang.management.ManagementFactory;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class InheritedTest {
                @Test
                void runsAsTheTestTaskWould() {
                    assertEquals("h2", System.getProperty("micronaut.environments"));
                    assertEquals("mnTest", System.getProperty("both"));
                    assertEquals("test", System.getenv("FROM_TEST"));
                    assertEquals("test", System.getProperty("from.test.jvm.args"));
                    assertEquals(1L, ManagementFactory.getRuntimeMXBean().getInputArguments().stream().filter("-Xmx320m"::equals).count());
                }
            }
        """)

        when:
        def result = build("mnTest", "--once", "--tests", "example.InheritedTest")

        then:
        result.task(":mnTest").outcome == TaskOutcome.SUCCESS
        !file("build/test-results/mnTest/TEST-example.InheritedTest.xml").text.contains("<failure")
    }

    def "mnTest runs the tests of an application that names no main class, and the launcher watches the trigger mnDevTrigger touches"() {
        given:
        writeProject()
        buildFile.text = buildFile.text.replace('application { mainClass = "example.Application" }', '')

        when: "in a daemon of its own, so that the system property of the build stays in it"
        def result = configureRunner("mnTest", "--once", "--info", "-Dmicronaut.dev.build-tool.trigger=custom/reload").withDebug(false).build()

        then: "the manifest names no main class, and the tests ran"
        result.task(":mnTest").outcome == TaskOutcome.SUCCESS
        !manifest().containsKey("micronaut.dev.main-class")
        file("build/test-results/mnTest/TEST-example.GreetingTest.xml").exists()

        and: "a relative trigger reaches the launcher resolved as mnDevTrigger resolves it, not against the manifest of test mode"
        // the whole argument, the project's directory as the fixture names it or resolved, which may hold a space
        File trigger = file(path("build", "micronaut-dev", "custom", "reload"))
        [trigger.absolutePath, trigger.canonicalPath].any { result.output.contains("-Dmicronaut.dev.build-tool.trigger=" + it) }
        !result.output.contains(path("micronaut-dev", "test", "custom"))
    }

    def "in build-tool mode for the tests alone the test classes touch the trigger"() {
        given:
        writeProject()
        file("gradle.properties") << "\nsystemProp.micronaut.dev.test.compile.java.mode=build-tool\n"

        when: "in a daemon of its own, so that the system property of the build stays in it"
        def result = configureRunner("testClasses").withDebug(false).build()

        then:
        result.task(":mnDevTrigger").outcome == TaskOutcome.SUCCESS
        file("build/micronaut-dev/reload").exists()

        when: "the tests compile embedded too"
        file("gradle.properties").text = ""
        file("build/micronaut-dev/reload").delete()
        result = configureRunner("testClasses").withDebug(false).build()

        then:
        result.task(":mnDevTrigger").outcome == TaskOutcome.SKIPPED
        !file("build/micronaut-dev/reload").exists()
    }

    def "the tests compile against what the build adds to the test compile classpath beyond its configuration"() {
        given:
        writeProject()
        buildFile << """
            sourceSets {
                fixtures
                test {
                    compileClasspath += fixtures.output
                }
            }
        """
        writeSource("src/fixtures/java/fixtures/Fixture.java", """
            package fixtures;
            public class Fixture { }
        """)

        when:
        def result = build("mnTestManifest")

        then: "the other source set's output is built and on it, and the application's, which the launcher adds itself, is neither"
        result.task(":compileFixturesJava").outcome == TaskOutcome.SUCCESS
        result.task(":compileJava") == null
        def classpath = file("build/micronaut-dev/test/test-compile.argfile").readLines()
        classpath.any { it.endsWith(path("classes", "java", "fixtures")) }
        !classpath.any { it.endsWith(path("classes", "java", "main")) }
        classpath.any { it.contains("junit-jupiter-api") }
    }

    def "mnTest recompiles an edited test that uses a class of a directory the build registers as an output of the application"() {
        given:
        writeProject()
        buildFile << """
            // classes a task writes, which the application's output holds by output.dir, as a bytecode generator's are
            def compileGenerated = tasks.register("compileGenerated", JavaCompile) {
                source = fileTree("src/generated/java")
                classpath = files()
                destinationDirectory = layout.buildDirectory.dir("generated-classes")
            }
            sourceSets.main.output.dir(compileGenerated.flatMap { it.destinationDirectory }, builtBy: compileGenerated)
        """
        writeSource("src/generated/java/generated/Marker.java", """
            package generated;
            public class Marker {
                public static String value() { return "marked"; }
            }
        """)
        writeMarkerTest("first")

        when:
        def manifest = build("mnTestManifest")

        then: "the directory is on the tests' compile classpath, built by its task, and the application's classes are not"
        manifest.task(":compileGenerated").outcome == TaskOutcome.SUCCESS
        manifest.task(":compileJava") == null
        def classpath = file("build/micronaut-dev/test/test-compile.argfile").readLines()
        classpath.any { it.endsWith(path("build", "generated-classes")) }
        !classpath.any { it.endsWith(path("classes", "java", "main")) }

        when: "mnTest runs in the background, and its first run passes"
        run = CompletableFuture.supplyAsync {
            try {
                configureRunner("mnTest").run()
            } catch (UnexpectedBuildFailure failure) {
                failure.buildResult
            }
        }
        File report = file("build/test-results/mnTest/TEST-example.MarkerTest.xml")
        awaitReport(report, 'name="first', STARTUP_TIMEOUT)

        and: "the test is edited, still using the generated class"
        writeMarkerTest("second")

        then: "the embedded compilation finds the class, and the edited test runs and passes"
        awaitReport(report, 'name="second', RERUN_TIMEOUT)
        !report.text.contains("<failure")
        !report.text.contains("<error")
    }

    @Requires({ !os.windows })
    @Timeout(value = 6, unit = TimeUnit.MINUTES)
    def "mnTest recompiles an edited Kotlin test that uses an internal declaration of the application"() {
        given:
        settingsFile << "rootProject.name = 'hello-kotlin'"
        buildFile << """
            plugins {
                id("org.jetbrains.kotlin.jvm") version "$EMBEDDED_KOTLIN_VERSION"
                id "io.micronaut.application"
            }
            micronaut {
                version "$micronautVersion"
                runtime "netty"
                testRuntime "junit5"
                dev {
                    // no server on the default port, which a running mnDev may hold
                    liveReload {
                        enabled = false
                    }
                }
            }
            $repositoriesBlock
            dependencies {
                mnTestRuntime(platform("io.micronaut:micronaut-core-bom:$DEV_CORE_VERSION"))
            }
            application { mainClass = "example.Application" }
        """
        writeSource("src/main/kotlin/example/Application.kt", """
            package example
            object Application {
                @JvmStatic fun main(args: Array<String>) { }
            }
            internal object Calculator {
                internal fun add(a: Int, b: Int): Int = a + b
            }
        """)
        writeKotlinTest("first")

        when: "mnTest runs in the background, and its first run passes"
        run = CompletableFuture.supplyAsync {
            try {
                configureRunner("mnTest").run()
            } catch (UnexpectedBuildFailure failure) {
                failure.buildResult
            }
        }
        File report = file("build/test-results/mnTest/TEST-example.CalculatorTest.xml")
        // the method's name, which the report may follow with its parameters
        awaitReport(report, 'name="first', STARTUP_TIMEOUT)

        and: "the test is edited, still calling the internal function"
        writeKotlinTest("second")

        then: "the embedded compilation sees it, and the edited test runs and passes"
        awaitReport(report, 'name="second', RERUN_TIMEOUT)
        !report.text.contains("<failure")
        !report.text.contains("<error")
    }

    def "the manifest of test mode describes Kotlin tests with KSP"() {
        given:
        settingsFile << "rootProject.name = 'hello-kotlin'"
        buildFile << """
            plugins {
                id("org.jetbrains.kotlin.jvm") version "$kotlin2Version"
                id("com.google.devtools.ksp") version "$ksp2Version"
                id "io.micronaut.application"
            }
            micronaut {
                version "$micronautVersion"
                runtime "netty"
                testRuntime "junit5"
            }
            $repositoriesBlock
            application { mainClass = "example.Application" }
        """
        writeSource("src/main/kotlin/example/Application.kt", """
            package example
            object Application {
                @JvmStatic fun main(args: Array<String>) { }
            }
        """)
        writeSource("src/test/kotlin/example/ApplicationTest.kt", """
            package example
            import org.junit.jupiter.api.Test
            class ApplicationTest {
                @Test fun runs() { }
            }
        """)

        when:
        def result = build("mnTestManifest")

        then:
        result.task(":mnTestManifest").outcome == TaskOutcome.SUCCESS
        def manifest = manifest()
        manifest."micronaut.dev.sources.kotlin".endsWith(path("src", "main", "kotlin"))
        manifest."micronaut.dev.test.sources.kotlin".endsWith(path("src", "test", "kotlin"))
        manifest."micronaut.dev.compile.kotlin.output".endsWith(path("kotlin", "main"))
        manifest."micronaut.dev.test.compile.kotlin.output".endsWith(path("kotlin", "test"))
        manifest."micronaut.dev.test.compile.kotlin.options" == "@test-kotlin-options.argfile"
        def testOptions = file("build/micronaut-dev/test/test-kotlin-options.argfile").readLines()
        testOptions.contains("-java-parameters")
        // main's output, whose internal declarations the tests see, as Gradle passes it to their compilation
        testOptions.any { it.startsWith("-Xfriend-paths=") && it.contains(path("kotlin", "main")) }
        manifest."micronaut.dev.test.html-report-path" == "/tests/"
        file("build/micronaut-dev/test/test-processors.argfile").readLines().any { it.contains("micronaut-inject-kotlin") }
    }

    private void writeProject(String dev = "") {
        settingsFile << "rootProject.name = 'hello-world'"
        buildFile << """
            plugins {
                id "io.micronaut.application"
            }
            group = "example"
            micronaut {
                version "$micronautVersion"
                runtime "netty"
                testRuntime "junit5"
                dev {
                    // no server on the default port, which a running mnDev may hold
                    liveReload {
                        enabled = false
                    }
                }
                $dev
            }
            $repositoriesBlock
            dependencies {
                mnTestRuntime(platform("io.micronaut:micronaut-core-bom:$DEV_CORE_VERSION"))
            }
            application { mainClass = "example.Application" }
        """
        writeSource("src/main/java/example/Application.java", """
            package example;
            public class Application {
                public static void main(String[] args) { }
            }
        """)
        writeSource("src/test/java/example/GreetingTest.java", """
            package example;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class GreetingTest {
                @Test
                void greets() {
                    assertEquals("hello", "hel" + "lo");
                }
            }
        """)
        writeSource("src/test/java/example/CalculatorTest.java", """
            package example;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class CalculatorTest {
                @Test
                void adds() {
                    assertEquals(3, Calculator.add(1, 2));
                }
            }
        """)
        writeCalculator("a + b")
        file("src/test/resources").mkdirs()
        file("src/test/resources/application-test.yml") << "micronaut:\n  application:\n    name: hello-test\n"
    }

    private void writeCalculator(String expression) {
        File calculator = file("src/main/java/example/Calculator.java")
        calculator.parentFile.mkdirs()
        calculator.text = """
            package example;
            public class Calculator {
                public static int add(int a, int b) {
                    return $expression;
                }
            }
        """.stripIndent()
    }

    private void writeMarkerTest(String method) {
        File source = file("src/test/java/example/MarkerTest.java")
        source.parentFile.mkdirs()
        source.text = """
            package example;
            import generated.Marker;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class MarkerTest {
                @Test
                void ${method}() {
                    assertEquals("marked", Marker.value());
                }
            }
        """.stripIndent()
    }

    private void writeSource(String path, String source) {
        File file = file(path)
        file.parentFile.mkdirs()
        file << source.stripIndent()
    }

    private void writeKotlinTest(String method) {
        File source = file("src/test/kotlin/example/CalculatorTest.kt")
        long previous = source.exists() ? source.lastModified() : 0
        source.parentFile.mkdirs()
        source.text = """
            package example
            import org.junit.jupiter.api.Assertions.assertEquals
            import org.junit.jupiter.api.Test
            class CalculatorTest {
                @Test fun $method() {
                    assertEquals(3, Calculator.add(1, 2))
                }
            }
        """.stripIndent()
        // a watcher comparing modification times sees the edit even within the file system's resolution
        if (source.lastModified() <= previous) {
            source.setLastModified(previous + 2000)
        }
    }

    /**
     * Waits for the JUnit XML report of a run to hold a text, failing as soon as the build running mnTest ends.
     */
    private void awaitReport(File report, String expected, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos()
        while (System.nanoTime() < deadline) {
            if (run.done) {
                Object result = run.get()
                throw new AssertionError("mnTest ended before its report held '$expected':\n" + (result instanceof BuildResult ? result.output : result))
            }
            try {
                if (report.exists() && report.text.contains(expected)) {
                    return
                }
            } catch (IOException ignored) {
                // replaced by the next run while it was read
            }
            Thread.sleep(250)
        }
        throw new AssertionError("The report $report did not hold '$expected' within $timeout")
    }

    /**
     * The launchers of this project among the processes this JVM started, through the build running in it.
     */
    private List<ProcessHandle> launchers() {
        String project = baseDir.fileName.toString()
        new ArrayList<>(ProcessHandle.current().descendants().filter { process ->
            List<String> arguments = arguments(process)
            arguments.any { it.contains("MicronautDevMain") } && arguments.any { it.contains(project) }
        }.toList())
    }

    /**
     * The arguments of a process. On Linux the JDK reports those of the first page of its command line alone, which the
     * launcher's classpath fills before the main class: there they are read from /proc.
     */
    private static List<String> arguments(ProcessHandle process) {
        File commandLine = new File("/proc/${process.pid()}/cmdline")
        if (commandLine.exists()) {
            try {
                return new String(commandLine.bytes, java.nio.charset.StandardCharsets.UTF_8).split("\u0000").toList()
            } catch (IOException ignored) {
                // the process ended
                return []
            }
        }
        process.info().arguments().map { it.toList() }.orElse([])
    }

    private static void destroy(ProcessHandle process) {
        process.descendants().forEach { it.destroyForcibly() }
        process.destroyForcibly()
    }

    private static String path(String... segments) {
        segments.join(File.separator)
    }

    /**
     * A task printing the files of the mnTest launch classpath, one per line.
     */
    private void testClasspathTask() {
        buildFile << """
            tasks.register("testClasspath") {
                def classpath = tasks.named("mnTest", JavaExec).map { it.classpath }
                doLast {
                    classpath.get().files.each { println("TEST-CLASSPATH " + it.name) }
                }
            }
        """
    }

    private static List<String> testClasspath(BuildResult result) {
        result.output.readLines().findAll { it.startsWith("TEST-CLASSPATH ") }.collect { it.substring("TEST-CLASSPATH ".length()) }
    }

    private void published(String group, String name, String version = "1.0") {
        File directory = file("local-repository/${group.replace('.', '/')}/$name/$version")
        directory.mkdirs()
        new File(directory, "$name-${version}.pom").text = """
            <project>
                <modelVersion>4.0.0</modelVersion>
                <groupId>$group</groupId>
                <artifactId>$name</artifactId>
                <version>$version</version>
            </project>
        """.stripIndent().trim()
        new File(directory, "$name-${version}.jar").bytes = minimalJar()
    }

    /**
     * A module published with Gradle module metadata whose test fixtures, a variant of a capability of their own, are a
     * JAR apart from the module's main one.
     */
    /**
     * A module whose shaded JAR, {@code -all}, is a second runtime variant of the same capability, told apart by its
     * bundling alone, and whose {@code -special} JAR is a third, told apart by an attribute no consumer requests.
     */
    private void publishedWithShadowedVariant(String group, String name) {
        published(group, name)
        File directory = file("local-repository/${group.replace('.', '/')}/$name/1.0")
        new File(directory, "$name-1.0.pom").text = """
            <project>
                <!-- do_not_remove: published-with-gradle-metadata -->
                <modelVersion>4.0.0</modelVersion>
                <groupId>$group</groupId>
                <artifactId>$name</artifactId>
                <version>1.0</version>
            </project>
        """.stripIndent().trim()
        new File(directory, "$name-1.0-all.jar").bytes = minimalJar()
        new File(directory, "$name-1.0-special.jar").bytes = minimalJar()
        String attributes = """{
            "org.gradle.category": "library",
            "org.gradle.dependency.bundling": "external",
            "org.gradle.libraryelements": "jar",
            "org.gradle.usage": "java-runtime"
        }"""
        String shadowed = attributes.replace('"external"', '"shadowed"')
        String special = attributes.replace('"org.gradle.usage"', '"com.example.flavor": "special",\n            "org.gradle.usage"')
        new File(directory, "$name-1.0.module").text = """
            {
                "formatVersion": "1.1",
                "component": { "group": "$group", "module": "$name", "version": "1.0" },
                "variants": [
                    {
                        "name": "runtimeElements",
                        "attributes": $attributes,
                        "files": [ { "name": "$name-1.0.jar", "url": "$name-1.0.jar" } ]
                    },
                    {
                        "name": "shadowRuntimeElements",
                        "attributes": $shadowed,
                        "files": [ { "name": "$name-1.0-all.jar", "url": "$name-1.0-all.jar" } ]
                    },
                    {
                        "name": "specialRuntimeElements",
                        "attributes": $special,
                        "files": [ { "name": "$name-1.0-special.jar", "url": "$name-1.0-special.jar" } ]
                    }
                ]
            }
        """.stripIndent().trim()
    }

    /**
     * A module with two runtime variants of the same capability, {@code -one} and {@code -two}, told apart by an
     * attribute no consumer requests alone: it has no default flavor.
     */
    private void publishedWithFlavors(String group, String name) {
        published(group, name)
        File directory = file("local-repository/${group.replace('.', '/')}/$name/1.0")
        new File(directory, "$name-1.0.pom").text = """
            <project>
                <!-- do_not_remove: published-with-gradle-metadata -->
                <modelVersion>4.0.0</modelVersion>
                <groupId>$group</groupId>
                <artifactId>$name</artifactId>
                <version>1.0</version>
            </project>
        """.stripIndent().trim()
        List<String> variants = ["one", "two"].collect { flavor ->
            new File(directory, "$name-1.0-${flavor}.jar").bytes = minimalJar()
            """{
                "name": "${flavor}RuntimeElements",
                "attributes": {
                    "com.example.flavor": "$flavor",
                    "org.gradle.category": "library",
                    "org.gradle.dependency.bundling": "external",
                    "org.gradle.libraryelements": "jar",
                    "org.gradle.usage": "java-runtime"
                },
                "files": [ { "name": "$name-1.0-${flavor}.jar", "url": "$name-1.0-${flavor}.jar" } ]
            }""".toString()
        }
        new File(directory, "$name-1.0.module").text = """
            {
                "formatVersion": "1.1",
                "component": { "group": "$group", "module": "$name", "version": "1.0" },
                "variants": [ ${variants.join(", ")} ]
            }
        """.stripIndent().trim()
    }

    /**
     * A BOM, published with Gradle module metadata as a platform, managing {@code example:managed} at its own version.
     */
    private void publishedPlatform(String group, String name, String version) {
        File directory = file("local-repository/${group.replace('.', '/')}/$name/$version")
        directory.mkdirs()
        new File(directory, "$name-${version}.pom").text = """
            <project>
                <!-- do_not_remove: published-with-gradle-metadata -->
                <modelVersion>4.0.0</modelVersion>
                <groupId>$group</groupId>
                <artifactId>$name</artifactId>
                <version>$version</version>
                <packaging>pom</packaging>
            </project>
        """.stripIndent().trim()
        List<String> variants = ["api", "runtime"].collect { usage ->
            """{
                "name": "${usage}Elements",
                "attributes": { "org.gradle.category": "platform", "org.gradle.usage": "java-$usage" },
                "dependencyConstraints": [ { "group": "example", "module": "managed", "version": { "requires": "$version" } } ]
            }""".toString()
        }
        new File(directory, "$name-${version}.module").text = """
            {
                "formatVersion": "1.1",
                "component": { "group": "$group", "module": "$name", "version": "$version" },
                "variants": [ ${variants.join(", ")} ]
            }
        """.stripIndent().trim()
    }

    private void publishedWithTestFixtures(String group, String name) {
        published(group, name)
        File directory = file("local-repository/${group.replace('.', '/')}/$name/1.0")
        new File(directory, "$name-1.0.pom").text = """
            <project>
                <!-- do_not_remove: published-with-gradle-metadata -->
                <modelVersion>4.0.0</modelVersion>
                <groupId>$group</groupId>
                <artifactId>$name</artifactId>
                <version>1.0</version>
            </project>
        """.stripIndent().trim()
        new File(directory, "$name-1.0-test-fixtures.jar").bytes = minimalJar()
        String attributes = """{
            "org.gradle.category": "library",
            "org.gradle.dependency.bundling": "external",
            "org.gradle.libraryelements": "jar",
            "org.gradle.usage": "java-runtime"
        }"""
        new File(directory, "$name-1.0.module").text = """
            {
                "formatVersion": "1.1",
                "component": { "group": "$group", "module": "$name", "version": "1.0" },
                "variants": [
                    {
                        "name": "runtimeElements",
                        "attributes": $attributes,
                        "files": [ { "name": "$name-1.0.jar", "url": "$name-1.0.jar" } ]
                    },
                    {
                        "name": "testFixturesRuntimeElements",
                        "attributes": $attributes,
                        "capabilities": [ { "group": "$group", "name": "$name-test-fixtures", "version": "1.0" } ],
                        "files": [ { "name": "$name-1.0-test-fixtures.jar", "url": "$name-1.0-test-fixtures.jar" } ]
                    }
                ]
            }
        """.stripIndent().trim()
    }

    private static byte[] minimalJar() {
        def bytes = new ByteArrayOutputStream()
        new java.util.zip.ZipOutputStream(bytes).withCloseable { zip ->
            zip.putNextEntry(new java.util.zip.ZipEntry("META-INF/MANIFEST.MF"))
            zip.closeEntry()
        }
        bytes.toByteArray()
    }

    private Properties manifest() {
        Properties properties = new Properties()
        file("build/micronaut-dev/test/dev.properties").withInputStream { properties.load(it) }
        properties
    }
}

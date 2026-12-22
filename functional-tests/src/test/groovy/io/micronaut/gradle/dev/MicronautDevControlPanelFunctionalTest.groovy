package io.micronaut.gradle.dev

import io.micronaut.gradle.fixtures.AbstractEagerConfiguringFunctionalTest
import org.gradle.testkit.runner.TaskOutcome
import org.gradle.testkit.runner.UnexpectedBuildFailure
import spock.lang.Requires
import spock.lang.Timeout

import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class MicronautDevControlPanelFunctionalTest extends AbstractEagerConfiguringFunctionalTest {

    // Control Panel requires Micronaut Platform 5.2.4 or later, which manages Control Panel 2.2.1
    private static final String PLATFORM_VERSION = "5.2.4"

    def "mnDev adds Micronaut Control Panel with its development defaults, and the production classpath is unchanged"() {
        given:
        application()

        when:
        def result = build("mnDevManifest", "mnDevControlPanelDefaults", "dependencies", "--configuration", "runtimeClasspath")

        then:
        result.task(":mnDevManifest").outcome == TaskOutcome.SUCCESS
        def runtime = runtimeClasspath()
        runtime.any { it.contains("micronaut-control-panel-ui-2.2.1.jar") }
        runtime.any { it.contains("micronaut-control-panel-management-2.2.1.jar") }
        runtime.every { !it.contains("micronaut-control-panel-kafka-") }
        !result.output.contains("Micronaut Control Panel requires Micronaut Platform")
        runtime.any { it.endsWith("micronaut-dev" + File.separator + "control-panel") }

        and: "the defaults are the property source Control Panel reads with the lowest precedence"
        def defaults = defaults()
        defaults."micronaut.control-panel.enabled" == "true"
        defaults."micronaut.control-panel.path" == "/control-panel"
        defaults."micronaut.control-panel.security.access" == "ANONYMOUS"

        and: "the launcher is told to bind the application to localhost by default"
        manifest()."micronaut.dev.bind-loopback" == "true"

        and: "the runtime classpath of production has no Control Panel"
        !result.output.contains("micronaut-control-panel-management")
        !result.output.contains("micronaut-control-panel-ui")

        when: "the configuration cache stores the manifest task and reuses it"
        file("build/micronaut-dev").deleteDir()
        def stored = build("mnDevManifest", "--configuration-cache")
        def reused = build("mnDevManifest", "--configuration-cache")

        then:
        stored.output.contains("Configuration cache entry stored")
        reused.output.contains("Reusing configuration cache")
        runtimeClasspath().any { it.contains("micronaut-control-panel-management-") }
    }

    def "Control Panel is not added on a Micronaut Platform older than 5.2.4"() {
        given:
        application("", "", "5.2.3")

        when:
        def result = build("mnDevManifest", "dependencies", "--configuration", "mnDevControlPanel")

        then:
        result.task(":mnDevManifest").outcome == TaskOutcome.SUCCESS
        result.output.count("Micronaut Control Panel requires Micronaut Platform 5.2.4 or later; not adding it (the build uses 5.2.3)") == 1
        runtimeClasspath().every { !it.contains("micronaut-control-panel") }
        result.output.contains("No dependencies")
        !defaultsFile().exists()
    }

    def "the Kafka panel is added for an application that uses Micronaut Kafka"() {
        given:
        application('implementation("io.micronaut.kafka:micronaut-kafka")')

        when:
        def result = build("mnDevManifest", "dependencies", "--configuration", "mnDevApplicationClasspath")

        then:
        result.task(":mnDevManifest").outcome == TaskOutcome.SUCCESS
        def runtime = runtimeClasspath()
        runtime.any { it.contains("micronaut-control-panel-kafka-") }
        runtime.any { it.contains("micronaut-control-panel-management-") }
        runtime.every { !it.contains("micronaut-control-panel-datasource-") }
        result.output.contains("io.micronaut.controlpanel:micronaut-control-panel-kafka")
    }

    def "Control Panel is turned off with the DSL or the Gradle property, which wins"() {
        given:
        application("", """
            dev {
                controlPanel {
                    enabled = false
                }
            }
        """)

        when:
        def result = build("mnDevManifest")

        then:
        result.task(":mnDevManifest").outcome == TaskOutcome.SUCCESS
        runtimeClasspath().every { !it.contains("micronaut-control-panel") }
        !defaultsFile().exists()

        when: "the Gradle property turns it on over the DSL"
        build("mnDevManifest", "-Pmicronaut.dev.control-panel=true")

        then:
        runtimeClasspath().any { it.contains("micronaut-control-panel-management-") }
        defaultsFile().exists()

        when: "and off, whatever the DSL says"
        buildFile.text = buildFile.text.replace("enabled = false", "enabled = true")
        build("mnDevManifest", "-Pmicronaut.dev.control-panel=false")

        then:
        runtimeClasspath().every { !it.contains("micronaut-control-panel") }
        !defaultsFile().exists()
    }

    def "with Micronaut Security the defaults do not open Control Panel to anonymous users"() {
        given:
        application('implementation("io.micronaut.security:micronaut-security")')

        when:
        def result = build("mnDevManifest")

        then:
        result.task(":mnDevManifest").outcome == TaskOutcome.SUCCESS
        def defaults = defaults()
        defaults."micronaut.control-panel.enabled" == "true"
        defaults."micronaut.control-panel.path" == "/control-panel"
        !defaults.containsKey("micronaut.control-panel.security.access")
    }

    def "binding to localhost is turned off with the DSL or the Gradle property, which wins"() {
        given:
        application("", """
            dev {
                bindLoopback = false
            }
        """)

        when:
        build("mnDevManifest")

        then:
        manifest()."micronaut.dev.bind-loopback" == "false"

        when: "the Gradle property turns it on over the DSL"
        build("mnDevManifest", "-Pmicronaut.dev.bind-loopback=true")

        then:
        manifest()."micronaut.dev.bind-loopback" == "true"

        when: "and off, whatever the DSL says"
        buildFile.text = buildFile.text.replace("bindLoopback = false", "bindLoopback = true")
        build("mnDevManifest", "-Pmicronaut.dev.bind-loopback=false")

        then:
        manifest()."micronaut.dev.bind-loopback" == "false"
    }

    @Requires({ !os.windows })
    @Timeout(value = 5, unit = TimeUnit.MINUTES)
    def "mnDev fails when the artifact of a module does not resolve"() {
        given: "a module whose metadata is published without its jar"
        application('runtimeOnly("example:without-jar:1.0")')
        publishedWithoutJar("example", "without-jar")
        localRepository()

        when:
        def result = fails("mnDevManifest")

        then: "the graph has no unresolved dependency, and the launch is stopped rather than missing the jar"
        result.output.contains("Could not resolve the classpath of :mnDevManifest")
        result.output.contains("without-jar-1.0.jar")
    }

    def "a Control Panel module that does not resolve, or whose artifact does not, is left out"() {
        given:
        application('''
            mnDevControlPanel("io.micronaut.controlpanel:micronaut-control-panel-without-jar:1.0")
            mnDevControlPanel("io.micronaut.controlpanel:micronaut-control-panel-unpublished:1.0")
        ''')
        publishedWithoutJar("io.micronaut.controlpanel", "micronaut-control-panel-without-jar")
        localRepository()

        when:
        def result = build("mnDevManifest", "--info")

        then:
        result.task(":mnDevManifest").outcome == TaskOutcome.SUCCESS
        runtimeClasspath().every { !it.contains("micronaut-control-panel-without-jar") && !it.contains("micronaut-control-panel-unpublished") }
        runtimeClasspath().any { it.contains("micronaut-control-panel-management-") }

        and: "both are reported, the module whose jar is missing too"
        String skipped = result.output.readLines().find { it.contains("Micronaut Control Panel modules not available for mnDevApplicationClasspath") }
        skipped != null
        skipped.contains("micronaut-control-panel-unpublished")
        skipped.contains("micronaut-control-panel-without-jar")
    }

    def "a Control Panel module a platform of the application gives the version of is left out when its artifact does not resolve"() {
        given:
        application('''
            implementation(platform("example:panel-platform:1.0"))
            mnDevControlPanel("io.micronaut.controlpanel:micronaut-control-panel-without-jar")
        ''')
        publishedPlatform("example", "panel-platform", "io.micronaut.controlpanel", "micronaut-control-panel-without-jar")
        publishedWithoutJar("io.micronaut.controlpanel", "micronaut-control-panel-without-jar")
        localRepository()

        when:
        def result = build("mnDevManifest", "--info")

        then: "the platform's constraint does not make the module one the application requires"
        result.task(":mnDevManifest").outcome == TaskOutcome.SUCCESS
        runtimeClasspath().every { !it.contains("micronaut-control-panel-without-jar") }
        result.output.readLines().find { it.contains("Micronaut Control Panel modules not available for mnDevApplicationClasspath") }
            ?.contains("micronaut-control-panel-without-jar")
    }

    def "a Control Panel module that misses a library it needs is left out of the classpaths of the application and of the launch"() {
        given:
        application('''
            mnDevControlPanel("io.micronaut.controlpanel:micronaut-control-panel-needs-library:1.0")
        ''')
        published("io.micronaut.controlpanel", "micronaut-control-panel-needs-library", "example", "unavailable")
        if (libraryWithoutJar) {
            publishedWithoutJar("example", "unavailable")
        }
        localRepository()
        buildFile << """
            tasks.register("devClasspath") {
                def classpath = tasks.named("mnDev", JavaExec).map { it.classpath }
                doLast {
                    classpath.get().files.each { println("DEV-CLASSPATH " + it.name) }
                }
            }
        """

        when:
        def result = build("mnDevManifest", "devClasspath", "--info")

        then:
        result.task(":mnDevManifest").outcome == TaskOutcome.SUCCESS
        runtimeClasspath().every { !it.contains("micronaut-control-panel-needs-library") }
        runtimeClasspath().any { it.contains("micronaut-control-panel-management-") }
        def launch = result.output.readLines().findAll { it.startsWith("DEV-CLASSPATH ") }
        launch.any { it.contains("micronaut-control-panel-management-") }
        launch.every { !it.contains("micronaut-control-panel-needs-library") }

        and: "the module is reported with the library it misses"
        String skipped = result.output.readLines().find { it.contains("Micronaut Control Panel modules not available for mnDevApplicationClasspath") }
        skipped.contains("micronaut-control-panel-needs-library")
        skipped.contains("unavailable")

        where:
        libraryWithoutJar << [false, true]
    }

    def "a Control Panel module the application declares itself must resolve, Control Panel on or off"() {
        given:
        application('runtimeOnly("io.micronaut.controlpanel:micronaut-control-panel-unpublished:1.0")')
        localRepository()

        when:
        def result = fails("mnDevManifest")

        then:
        result.output.contains("Could not resolve the classpath of :mnDevManifest")
        result.output.contains("micronaut-control-panel-unpublished:1.0")

        when:
        result = fails("mnDevManifest", "-Pmicronaut.dev.control-panel=false")

        then:
        result.output.contains("Could not resolve the classpath of :mnDevManifest")
        result.output.contains("micronaut-control-panel-unpublished:1.0")
    }

    def "a Control Panel module a library of the application requires must resolve, whatever mnDevControlPanel adds"() {
        given:
        application('''
            runtimeOnly("example:uses-panel:1.0")
            mnDevControlPanel("io.micronaut.controlpanel:micronaut-control-panel-unpublished:1.0")
        ''')
        published("example", "uses-panel", "io.micronaut.controlpanel", "micronaut-control-panel-unpublished")
        localRepository()

        when:
        def result = fails("mnDevManifest")

        then:
        result.output.contains("Could not resolve the classpath of :mnDevManifest")
        result.output.contains("micronaut-control-panel-unpublished:1.0")
    }

    def "a dependency added after a successful build that does not resolve fails the manifest"() {
        given:
        application()
        localRepository()

        when:
        def result = build("mnDevManifest")

        then:
        result.task(":mnDevManifest").outcome == TaskOutcome.SUCCESS

        when: "the lenient classpath is the same without the module, which does not resolve"
        buildFile << """
            dependencies {
                runtimeOnly("example:unpublished:1.0")
            }
        """
        result = fails("mnDevManifest")

        then:
        result.output.contains("Could not resolve the classpath of :mnDevManifest")
        result.output.contains("example:unpublished:1.0")
    }

    def "a version forced on the development runtime classpath is the one of development mode, Control Panel on or off"() {
        given:
        application()
        buildFile << """
            configurations.developmentRuntimeClasspath {
                resolutionStrategy.force("org.slf4j:slf4j-api:2.0.9")
            }
        """

        when:
        build("mnDevManifest")

        then:
        runtimeClasspath().any { it.endsWith("slf4j-api-2.0.9.jar") }
        runtimeClasspath().every { !it.contains("slf4j-api-2.0.18") }
        runtimeClasspath().any { it.contains("micronaut-control-panel-management-") }

        when:
        build("mnDevManifest", "-Pmicronaut.dev.control-panel=false")

        then:
        runtimeClasspath().any { it.endsWith("slf4j-api-2.0.9.jar") }
        runtimeClasspath().every { !it.contains("micronaut-control-panel") }
    }

    def "a module substituted on the development runtime classpath is replaced in development mode, Control Panel on or off"() {
        given:
        application('runtimeOnly("example:original:1.0")')
        published("example", "original")
        published("example", "replacement")
        localRepository()
        buildFile << """
            configurations.developmentRuntimeClasspath {
                resolutionStrategy.dependencySubstitution {
                    substitute(module("example:original")).using(module("example:replacement:1.0"))
                }
            }
            tasks.register("devClasspath") {
                def classpath = tasks.named("mnDev", JavaExec).map { it.classpath }
                doLast {
                    classpath.get().files.each { println("DEV-CLASSPATH " + it.name) }
                }
            }
        """

        when:
        def result = build("mnDevManifest", "devClasspath")

        then:
        runtimeClasspath().any { it.endsWith("replacement-1.0.jar") }
        runtimeClasspath().every { !it.endsWith("original-1.0.jar") }
        runtimeClasspath().any { it.contains("micronaut-control-panel-management-") }
        def launch = result.output.readLines().findAll { it.startsWith("DEV-CLASSPATH ") }
        launch.contains("DEV-CLASSPATH replacement-1.0.jar")
        !launch.contains("DEV-CLASSPATH original-1.0.jar")

        when:
        result = build("mnDevManifest", "devClasspath", "-Pmicronaut.dev.control-panel=false")

        then:
        runtimeClasspath().any { it.endsWith("replacement-1.0.jar") }
        runtimeClasspath().every { !it.endsWith("original-1.0.jar") }
        runtimeClasspath().every { !it.contains("micronaut-control-panel") }
        def launchWithoutPanel = result.output.readLines().findAll { it.startsWith("DEV-CLASSPATH ") }
        launchWithoutPanel.contains("DEV-CLASSPATH replacement-1.0.jar")
        !launchWithoutPanel.contains("DEV-CLASSPATH original-1.0.jar")

        when: "the configuration cache stores the manifest task and reuses it"
        file("build/micronaut-dev").deleteDir()
        def stored = build("mnDevManifest", "--configuration-cache")
        def reused = build("mnDevManifest", "--configuration-cache")

        then:
        stored.output.contains("Configuration cache entry stored")
        reused.output.contains("Reusing configuration cache")
        runtimeClasspath().any { it.endsWith("replacement-1.0.jar") }
        runtimeClasspath().every { !it.endsWith("original-1.0.jar") }
    }

    def "a module substituted with a project on the development runtime classpath is the project's output in development mode"() {
        given:
        application('runtimeOnly("example:original:1.0")')
        published("example", "original")
        localRepository()
        settingsFile << "\ninclude 'lib'\n"
        file("lib/src/main/java/example/lib").mkdirs()
        file("lib/build.gradle") << """
            plugins {
                id "java-library"
            }
        """
        file("lib/src/main/java/example/lib/Library.java") << "package example.lib; public class Library { }"
        buildFile << """
            configurations.developmentRuntimeClasspath {
                resolutionStrategy.dependencySubstitution {
                    substitute(module("example:original")).using(project(":lib"))
                }
            }
        """

        when:
        build("mnDevManifest")

        then:
        runtimeClasspath().every { !it.endsWith("original-1.0.jar") }
        runtimeClasspath().any { it.contains("micronaut-control-panel-management-") }
        manifest()."micronaut.dev.reloadable".contains("lib" + File.separator + "build" + File.separator + "classes")
    }

    def "a version a rule of the development runtime classpath does not replace is kept in development mode, as a panel may request it"() {
        given:
        application('runtimeOnly("example:original:1.0")')
        published("example", "original")
        published("example", "original", "2.0")
        published("example", "replacement")
        localRepository()
        buildFile << """
            configurations.developmentRuntimeClasspath {
                resolutionStrategy.dependencySubstitution {
                    substitute(module("example:original:1.0")).using(module("example:replacement:1.0"))
                }
            }
            dependencies {
                // a module of development mode alone, as a panel is, that requests a version the rule does not replace
                mnDevControlPanel("example:original:2.0")
            }
        """
        launchClasspathTask()

        when:
        def result = build("mnDevManifest", "devClasspath")

        then:
        runtimeClasspath().any { it.endsWith("replacement-1.0.jar") }
        runtimeClasspath().any { it.endsWith("original-2.0.jar") }
        runtimeClasspath().every { !it.endsWith("original-1.0.jar") }
        def launch = launchClasspath(result)
        launch.contains("replacement-1.0.jar")
        launch.contains("original-2.0.jar")
        !launch.contains("original-1.0.jar")
    }

    def "a version only development mode requests is optional, though the application requests another version of the module"() {
        given:
        application('runtimeOnly("example:original:1.0")')
        published("example", "original")
        publishedWithoutJar("example", "original", "2.0")
        published("example", "replacement")
        localRepository()
        buildFile << """
            configurations.developmentRuntimeClasspath {
                resolutionStrategy.dependencySubstitution {
                    substitute(module("example:original:1.0")).using(module("example:replacement:1.0"))
                }
            }
            dependencies {
                // a module of development mode alone, as a panel is, whose JAR is missing
                mnDevControlPanel("example:original:2.0")
            }
        """
        launchClasspathTask()

        when:
        def result = build("mnDevManifest", "devClasspath")

        then:
        result.task(":mnDevManifest").outcome == TaskOutcome.SUCCESS
        runtimeClasspath().any { it.endsWith("replacement-1.0.jar") }
        runtimeClasspath().every { !it.contains("original-") }
        def launch = launchClasspath(result)
        launch.contains("replacement-1.0.jar")
        launch.every { !it.contains("original-") }
    }

    def "a module substituted with the test fixtures of another module is the fixtures in development mode"() {
        given:
        application('runtimeOnly("example:original:1.0")')
        published("example", "original")
        publishedWithTestFixtures("example", "replacement")
        localRepository()
        buildFile << """
            configurations.developmentRuntimeClasspath {
                resolutionStrategy.dependencySubstitution {
                    substitute(module("example:original")).using(variant(module("example:replacement:1.0")) {
                        capabilities { requireCapability("example:replacement-test-fixtures") }
                    })
                }
            }
        """
        launchClasspathTask()

        when:
        def result = build("mnDevManifest", "devClasspath")

        then:
        runtimeClasspath().any { it.endsWith("replacement-1.0-test-fixtures.jar") }
        runtimeClasspath().every { !it.endsWith("replacement-1.0.jar") && !it.endsWith("original-1.0.jar") }
        def launch = launchClasspath(result)
        launch.contains("replacement-1.0-test-fixtures.jar")
        !launch.contains("replacement-1.0.jar")
        !launch.contains("original-1.0.jar")
    }

    def "a module substituted with a platform is the platform in development mode, which gives the versions it manages"() {
        given:
        application('''
            runtimeOnly("example:original:1.0")
            runtimeOnly("example:managed")
        ''')
        published("example", "original")
        published("example", "managed")
        publishedPlatform("example", "bom", "example", "managed")
        localRepository()
        buildFile << """
            configurations.developmentRuntimeClasspath {
                // a library is asked for, which a rule overrides for the module it replaces with a platform
                attributes {
                    attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category, Category.LIBRARY))
                }
                resolutionStrategy.dependencySubstitution {
                    substitute(module("example:original")).using(platform(module("example:bom:1.0")))
                }
            }
            tasks.register("devVariants") {
                def roots = ["mnDevApplicationClasspath", "mnDevRuntime"].collectEntries { name ->
                    [name, configurations.named(name).flatMap { it.incoming.resolutionResult.rootComponent }]
                }
                doLast {
                    roots.each { name, root ->
                        root.get().dependencies.findAll { it.requested.displayName == "example:original:1.0" }.each {
                            println("DEV-VARIANT " + name + " " + it.selected.id.displayName + " " + it.resolvedVariant.displayName)
                        }
                    }
                }
            }
        """
        launchClasspathTask()

        when:
        def result = build("mnDevManifest", "devClasspath", "devVariants")

        then:
        runtimeClasspath().any { it.endsWith("managed-1.0.jar") }
        runtimeClasspath().every { !it.endsWith("original-1.0.jar") }
        def launch = launchClasspath(result)
        launch.contains("managed-1.0.jar")
        !launch.contains("original-1.0.jar")

        and: "the platform's variant is the one selected on both classpaths"
        def variants = result.output.readLines().findAll { it.startsWith("DEV-VARIANT ") }
        variants.contains("DEV-VARIANT mnDevApplicationClasspath example:bom:1.0 platform-runtime")
        variants.contains("DEV-VARIANT mnDevRuntime example:bom:1.0 platform-runtime")
    }

    def "a module substituted with the test fixtures of a project brings what the fixtures require in development mode"() {
        given:
        application('runtimeOnly("example:original:1.0")')
        published("example", "original")
        published("example", "fixture-library")
        localRepository()
        settingsFile << "\ninclude 'lib'\n"
        file("lib/src/testFixtures/java/example/lib").mkdirs()
        file("lib/build.gradle") << """
            plugins {
                id "java-library"
                id "java-test-fixtures"
            }
            group = "example"
            repositories {
                maven { url = uri("../local-repository") }
            }
            dependencies {
                testFixturesRuntimeOnly("example:fixture-library:1.0")
            }
        """
        file("lib/src/testFixtures/java/example/lib/Fixture.java") << "package example.lib; public class Fixture { }"
        buildFile << """
            configurations.developmentRuntimeClasspath {
                resolutionStrategy.dependencySubstitution {
                    substitute(module("example:original")).using(variant(project(":lib")) {
                        capabilities { requireCapability("example:lib-test-fixtures") }
                    })
                }
            }
        """
        launchClasspathTask()

        when:
        def result = build("mnDevManifest", "devClasspath")

        then:
        runtimeClasspath().any { it.endsWith("fixture-library-1.0.jar") }
        runtimeClasspath().every { !it.endsWith("original-1.0.jar") }
        def launch = launchClasspath(result)
        launch.contains("fixture-library-1.0.jar")
        !launch.contains("original-1.0.jar")
    }

    def "a module that does not resolve is reported once"() {
        given:
        application('runtimeOnly("example:unpublished:1.0")')
        localRepository()

        when:
        def result = fails("mnDevManifest")

        then:
        result.output.contains("Could not resolve the classpath of :mnDevManifest")
        result.output.substring(result.output.indexOf("* What went wrong"), result.output.indexOf("* Try")).count("Could not find example:unpublished:1.0.") == 1
    }

    def "an artifact that resolves after a failure is picked up with the configuration cache"() {
        given:
        application('runtimeOnly("example:without-jar:1.0")')
        publishedWithoutJar("example", "without-jar")
        localRepository()

        when:
        def failed = fails("mnDevManifest", "--configuration-cache")

        then:
        failed.output.contains("without-jar-1.0.jar")

        when: "the jar is published"
        file("local-repository/example/without-jar/1.0/without-jar-1.0.jar").bytes = minimalJar()
        def result = build("mnDevManifest", "--configuration-cache")

        then:
        result.task(":mnDevManifest").outcome == TaskOutcome.SUCCESS
        runtimeClasspath().any { it.contains("without-jar-1.0.jar") }
    }

    def "mnDev serves Control Panel behind the access token of the launch"() {
        given:
        int port
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.localPort
        }
        application('runtimeOnly("ch.qos.logback:logback-classic"); runtimeOnly("io.micronaut:micronaut-jackson-databind")', """
            dev {
                liveReload {
                    enabled = false
                }
            }
        """)
        // the application on the core that has development mode, with what the platform gives it
        buildFile << """
            configurations.configureEach {
                resolutionStrategy.eachDependency {
                    if (requested.group == "io.micronaut") {
                        useVersion("$DEV_CORE_VERSION")
                    }
                }
            }
        """
        file("src/main/resources").mkdirs()
        file("src/main/resources/application.properties").text = "micronaut.server.port=$port\n"
        file("src/main/java/example/Application.java").text = """
            package example;
            import io.micronaut.runtime.Micronaut;
            public class Application {
                public static void main(String[] args) {
                    Micronaut.run(Application.class, args);
                }
            }
        """.stripIndent()
        def output = new StringWriter()
        def forwarded = new Writer() {
            void write(char[] chars, int off, int len) { synchronized (output) { output.write(chars, off, len) } }
            void flush() { }
            void close() { }
        }
        def text = { synchronized (output) { return output.toString() } }

        when:
        def run = CompletableFuture.supplyAsync {
            try {
                configureRunner("mnDev").forwardStdOutput(forwarded).run()
            } catch (UnexpectedBuildFailure failure) {
                failure.buildResult
            }
        }
        def link = null
        long deadline = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(3)
        while (link == null && !run.done && System.currentTimeMillis() < deadline) {
            def matcher = text() =~ /Development pages: (\S+)\?token=(\S+)/
            link = matcher.find() ? [matcher.group(1), matcher.group(2)] : null
            Thread.sleep(250)
        }
        if (link == null) {
            throw new AssertionError("mnDev logged no link to the development pages:\n" + text())
        }

        then: "the startup note links to Control Panel, on localhost, with the token"
        link[0] == "http://localhost:$port/control-panel".toString()

        and: "the panels answer the token, and nothing else"
        status("http://localhost:$port/control-panel", [:]) == 401
        status("http://localhost:$port/control-panel", ["X-Micronaut-Dev-Token": link[1]]) == 200
        status("http://127.0.0.1:$port/control-panel", ["X-Micronaut-Dev-Token": link[1]]) == 200

        and: "the server listens on the loopback interface alone, as the launcher binds it by default"
        accepts(InetAddress.loopbackAddress, port)
        InetAddress external = nonLoopbackAddress()
        external == null || !accepts(external, port)

        cleanup:
        ProcessHandle.current().descendants().filter { process ->
            List<String> arguments = arguments(process)
            arguments.any { it.contains("MicronautDevMain") } && arguments.any { it.contains(baseDir.fileName.toString()) }
        }.forEach { it.destroyForcibly() }
        run?.get(60, TimeUnit.SECONDS)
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

    private void publishedWithoutJar(String group, String name, String version = "1.0") {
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

    /**
     * A task that prints the classpath of the launch of mnDev, a line {@code DEV-CLASSPATH <file name>} for each entry.
     */
    private void launchClasspathTask() {
        buildFile << """
            tasks.register("devClasspath") {
                def classpath = tasks.named("mnDev", JavaExec).map { it.classpath }
                doLast {
                    classpath.get().files.each { println("DEV-CLASSPATH " + it.name) }
                }
            }
        """
    }

    private static List<String> launchClasspath(def result) {
        result.output.readLines().findAll { it.startsWith("DEV-CLASSPATH ") }.collect { it.substring("DEV-CLASSPATH ".length()) }
    }

    private void published(String group, String name, String dependencyGroup, String dependencyName) {
        File directory = file("local-repository/${group.replace('.', '/')}/$name/1.0")
        directory.mkdirs()
        new File(directory, "$name-1.0.pom").text = """
            <project>
                <modelVersion>4.0.0</modelVersion>
                <groupId>$group</groupId>
                <artifactId>$name</artifactId>
                <version>1.0</version>
                <dependencies>
                    <dependency>
                        <groupId>$dependencyGroup</groupId>
                        <artifactId>$dependencyName</artifactId>
                        <version>1.0</version>
                        <scope>runtime</scope>
                    </dependency>
                </dependencies>
            </project>
        """.stripIndent().trim()
        new File(directory, "$name-1.0.jar").bytes = minimalJar()
    }

    private void publishedPlatform(String group, String name, String managedGroup, String managedName) {
        File directory = file("local-repository/${group.replace('.', '/')}/$name/1.0")
        directory.mkdirs()
        new File(directory, "$name-1.0.pom").text = """
            <project>
                <modelVersion>4.0.0</modelVersion>
                <groupId>$group</groupId>
                <artifactId>$name</artifactId>
                <version>1.0</version>
                <packaging>pom</packaging>
                <dependencyManagement>
                    <dependencies>
                        <dependency>
                            <groupId>$managedGroup</groupId>
                            <artifactId>$managedName</artifactId>
                            <version>1.0</version>
                        </dependency>
                    </dependencies>
                </dependencyManagement>
            </project>
        """.stripIndent().trim()
    }

    private void localRepository() {
        buildFile << """
            repositories {
                maven { url = uri("local-repository") }
            }
        """
    }

    private static byte[] minimalJar() {
        def bytes = new ByteArrayOutputStream()
        new java.util.zip.ZipOutputStream(bytes).withCloseable { zip ->
            zip.putNextEntry(new java.util.zip.ZipEntry("META-INF/MANIFEST.MF"))
            zip.closeEntry()
        }
        bytes.toByteArray()
    }

    private void application(String dependencies = "", String dev = "", String platformVersion = PLATFORM_VERSION) {
        settingsFile << "rootProject.name = 'hello-world'"
        buildFile << """
            plugins {
                id "io.micronaut.application"
            }
            micronaut {
                version "$platformVersion"
                runtime "netty"
                $dev
            }
            $repositoriesBlock
            dependencies {
                $dependencies
            }
            application { mainClass = "example.Application" }
        """
        def source = file("src/main/java/example/Application.java")
        source.parentFile.mkdirs()
        source << """
            package example;
            public class Application {
                public static void main(String[] args) { }
            }
        """.stripIndent()
    }

    private static boolean accepts(InetAddress address, int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(address, port), 2000)
            true
        } catch (IOException ignored) {
            false
        }
    }

    /**
     * An address of this machine on another interface than loopback, which a server bound to every interface answers on.
     */
    private static InetAddress nonLoopbackAddress() {
        NetworkInterface.networkInterfaces()
            .filter { it.up && !it.loopback }
            .flatMap { it.inetAddresses() }
            .filter { it instanceof Inet4Address && !it.loopbackAddress && !it.linkLocalAddress }
            .findFirst()
            .orElse(null)
    }

    private static int status(String url, Map<String, String> headers) {
        def builder = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30))
        headers.each { name, value -> builder.header(name, value) }
        HttpClient.newHttpClient().send(builder.build(), HttpResponse.BodyHandlers.discarding()).statusCode()
    }

    private List<String> runtimeClasspath() {
        file("build/micronaut-dev/runtime.argfile").readLines()
    }

    private Properties defaults() {
        Properties properties = new Properties()
        defaultsFile().withInputStream { properties.load(it) }
        properties
    }

    private Properties manifest() {
        Properties properties = new Properties()
        file("build/micronaut-dev/dev.properties").withInputStream { properties.load(it) }
        properties
    }

    private File defaultsFile() {
        file("build/micronaut-dev/control-panel/micronaut-control-panel/micronaut-control-panel.properties")
    }
}

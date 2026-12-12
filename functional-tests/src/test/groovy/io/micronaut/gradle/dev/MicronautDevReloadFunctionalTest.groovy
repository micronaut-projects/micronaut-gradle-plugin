package io.micronaut.gradle.dev

import groovy.json.JsonSlurper
import io.micronaut.gradle.fixtures.AbstractFunctionalTest
import org.gradle.testkit.runner.BuildResult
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

/**
 * {@code mnDev} end to end: the application is launched, a controller is edited and another added while it runs, and
 * the new code answers from the same process, which is then stopped.
 *
 * <p>Development mode is in micronaut-dev, Micronaut Core 5.3 and later: the launch resolves core 5.3.0 from Maven
 * Central.</p>
 */
@Requires({ !os.windows })
@Timeout(value = 5, unit = TimeUnit.MINUTES)
class MicronautDevReloadFunctionalTest extends AbstractFunctionalTest {

    // the Kotlin the launcher compiles with, the Build Tools API it uses being of Kotlin 2.4
    private static final String EMBEDDED_KOTLIN_VERSION = "2.4.10"
    private static final Duration STARTUP_TIMEOUT = Duration.ofMinutes(3)
    private static final Duration RELOAD_TIMEOUT = Duration.ofSeconds(60)
    // how long cleanup waits for a build that is still running, say compiling, before the launcher it would start
    private static final Duration BUILD_END_TIMEOUT = Duration.ofMinutes(3)

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()
    private ProcessHandle launcher
    // the build running mnDev in the background
    private CompletableFuture<Object> run
    // the build running mnTest in the background, beside it, if any
    private CompletableFuture<Object> testRun

    def cleanup() {
        // a failed run leaves nothing behind: the launchers of this project, which the builds started, whether or not
        // the application answered, and the builds, which may not have started their launchers yet
        if (launcher != null) {
            destroy(launcher)
        }
        long deadline = System.nanoTime() + BUILD_END_TIMEOUT.toNanos()
        while (true) {
            launchers().each { destroy(it) }
            CompletableFuture<Object> running = [run, testRun].find { it != null && !it.done }
            if (running == null) {
                break
            }
            if (System.nanoTime() > deadline) {
                throw new IllegalStateException("The builds running mnDev and mnTest did not end within $BUILD_END_TIMEOUT")
            }
            try {
                running.get(1, TimeUnit.SECONDS)
            } catch (java.util.concurrent.TimeoutException ignored) {
                // still building: look for the launcher again
            }
        }
    }

    private static void destroy(ProcessHandle process) {
        process.descendants().forEach { it.destroyForcibly() }
        process.destroyForcibly()
    }

    /**
     * Runs mnDev in the background; a failed build yields its result too.
     */
    private CompletableFuture<Object> startDev(String... arguments) {
        startDev(null, arguments)
    }

    /**
     * Runs mnDev in the background, in a daemon of its own given an environment, which an in-process build does not take.
     */
    private CompletableFuture<Object> startDev(Map<String, String> environment, String... arguments) {
        run = CompletableFuture.supplyAsync {
            try {
                def runner = configureRunner((["mnDev"] + arguments.toList()) as String[])
                if (environment != null) {
                    runner = runner.withDebug(false).withEnvironment(environment)
                }
                runner.run()
            } catch (UnexpectedBuildFailure failure) {
                failure.buildResult
            }
        }
        run
    }

    /**
     * The build ended as launcher.destroy() ends it: mnDev succeeded, or failed only on the exit status of a launcher
     * terminated by SIGTERM, and no other task failed.
     */
    private static void assertStopped(BuildResult result, String task = ":mnDev") {
        TaskOutcome outcome = result.task(task)?.outcome
        assert outcome == TaskOutcome.SUCCESS
            || (outcome == TaskOutcome.FAILED && result.output.contains("finished with non-zero exit value 143")) : result.output
        assert result.tasks(TaskOutcome.FAILED).every { it.path == task } : result.output
    }

    def "mnDev and mnTest, run side by side in two builds of one project, both take an edit of the source they share"() {
        given: "a class the application serves and a test checks"
        int port = freePort()
        int liveReloadPort = freePort(port)
        int testLiveReloadPort = freePort(port, liveReloadPort)
        writeProject(port)
        buildFile << """
            micronaut {
                testRuntime "junit5"
                dev {
                    // both LiveReload servers, each on a port of its own, so that a clash between them fails the run
                    liveReload {
                        enabled = true
                        port = $liveReloadPort
                    }
                    test {
                        liveReloadPort = $testLiveReloadPort
                    }
                }
            }
        """
        writeGreeting("one")
        writeSource("src/main/java/example/HelloController.java", """
            package example;
            import io.micronaut.http.MediaType;
            import io.micronaut.http.annotation.Controller;
            import io.micronaut.http.annotation.Get;
            import io.micronaut.http.annotation.Produces;
            @Controller("/hello")
            public class HelloController {
                @Get
                @Produces(MediaType.TEXT_PLAIN)
                public String index() {
                    return Greeting.text();
                }
            }
        """)
        writeSource("src/test/java/example/GreetingTest.java", """
            package example;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class GreetingTest {
                @Test
                void greets() {
                    assertEquals("one", Greeting.text());
                }
            }
        """)
        File report = file("build/test-results/mnTest/TEST-example.GreetingTest.xml")

        when: "mnDev runs in one build, in this JVM"
        startDev()

        then:
        awaitBody(run, port, "/hello", "one", STARTUP_TIMEOUT)
        long pid = Long.parseLong(awaitAny(run, port, "/pid", RELOAD_TIMEOUT))

        when: "mnTest runs in another, in a daemon of its own, while mnDev runs"
        testRun = CompletableFuture.supplyAsync {
            try {
                configureRunner("mnTest").withDebug(false).run()
            } catch (UnexpectedBuildFailure failure) {
                failure.buildResult
            }
        }

        then: "its first run passes"
        awaitReport(report, 'tests="1"', STARTUP_TIMEOUT)
        !report.text.contains("<failure")
        assertRunning(run)

        and: "the live report says so, served by the LiveReload server of mnTest while mnDev serves its own"
        Map passing = awaitLiveReport(testLiveReloadPort, RELOAD_TIMEOUT) { it.last?.passed == 1 && it.last?.failed == 0 }
        passing.live == true
        passing.pid != pid
        get(liveReloadPort, "/livereload.js") != null
        assertRunning(run)

        when: "the shared class is edited while both run"
        launcher = ProcessHandle.of(pid).get()
        writeGreeting("two")

        then: "the application answers with the edit, from the same process"
        awaitBody(run, port, "/hello", "two", RELOAD_TIMEOUT)
        awaitAny(run, port, "/pid", RELOAD_TIMEOUT) == String.valueOf(pid)

        and: "the test ran again on the edit, and fails on it"
        awaitReport(report, "<failure", RELOAD_TIMEOUT)
        report.text.contains("two")
        awaitLiveReport(testLiveReloadPort, RELOAD_TIMEOUT) { it.last?.failed == 1 }
        get(liveReloadPort, "/livereload.js") != null
        assertRunning(run)

        when: "both launchers are stopped"
        List<ProcessHandle> testLaunchers = launchers().findAll { process -> arguments(process).any { it.contains(path("micronaut-dev", "test")) } }
        assert testLaunchers.size() == 1
        launcher.destroy()
        testLaunchers*.destroy()
        BuildResult developed = run.get(60, TimeUnit.SECONDS) as BuildResult
        BuildResult tested = testRun.get(60, TimeUnit.SECONDS) as BuildResult

        then:
        assertStopped(developed)
        assertStopped(tested, ":mnTest")
        !developed.output.contains("Reload failed")
        portIsFree(port)
        portIsFree(liveReloadPort)
        portIsFree(testLiveReloadPort)
    }

    /**
     * Waits for the live report of mnTest, the state its LiveReload server serves over HTTP, to meet a condition,
     * failing as soon as either build ends.
     */
    private Map awaitLiveReport(int port, Duration timeout, Closure<Boolean> condition) {
        long deadline = System.nanoTime() + timeout.toNanos()
        String last = null
        while (System.nanoTime() < deadline) {
            assertRunning(run)
            if (testRun.done) {
                Object result = testRun.get()
                throw new AssertionError("mnTest ended before its live report was served:\n" + (result instanceof BuildResult ? result.output : result))
            }
            last = get(port, "/tests/state.json")
            if (last != null) {
                Map state = new JsonSlurper().parseText(last) as Map
                if (condition.call(state)) {
                    return state
                }
            }
            Thread.sleep(250)
        }
        throw new AssertionError("The live report on port $port did not meet the condition within $timeout: last state $last")
    }

    /**
     * Waits for the JUnit XML report of mnTest to hold a text, failing as soon as the build running mnTest ends.
     */
    private void awaitReport(File report, String expected, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos()
        while (System.nanoTime() < deadline) {
            if (testRun.done) {
                Object result = testRun.get()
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

    private void writeGreeting(String text) {
        File source = file("src/main/java/example/Greeting.java")
        long previous = source.exists() ? source.lastModified() : 0
        writeSource(source, """
            package example;
            public class Greeting {
                public static String text() {
                    return "$text";
                }
            }
        """)
        // a watcher comparing modification times sees the edit even within the file system's resolution
        if (source.lastModified() <= previous) {
            source.setLastModified(previous + 2000)
        }
    }

    private static String path(String... segments) {
        segments.join(File.separator)
    }

    def "mnDev reloads an edited controller and a new one in the same process, and stops cleanly"() {
        given:
        int port = freePort()
        writeProject(port)
        writeController("HelloController", "/hello", "one")

        when: "mnDev runs in the background"
        long started = System.nanoTime()
        CompletableFuture<Object> run = startDev()

        then: "the application answers with the controller as written"
        awaitBody(run, port, "/hello", "one", STARTUP_TIMEOUT)
        long pid = Long.parseLong(awaitAny(run, port, "/pid", RELOAD_TIMEOUT))
        ProcessHandle.of(pid).present
        println "mnDev answered after ${elapsedSeconds(started)}s"

        when: "the controller is edited"
        launcher = ProcessHandle.of(pid).get()
        long edited = System.nanoTime()
        writeController("HelloController", "/hello", "two")

        then: "the edit answers, from the same process"
        awaitBody(run, port, "/hello", "two", RELOAD_TIMEOUT)
        awaitAny(run, port, "/pid", RELOAD_TIMEOUT) == String.valueOf(pid)
        println "the edit answered after ${elapsedSeconds(edited)}s"

        when: "a controller is added"
        long added = System.nanoTime()
        writeController("AddedController", "/added", "added")

        then: "it answers, from the same process"
        awaitBody(run, port, "/added", "added", RELOAD_TIMEOUT)
        awaitAny(run, port, "/pid", RELOAD_TIMEOUT) == String.valueOf(pid)
        get(port, "/hello") == "two"
        println "the new controller answered after ${elapsedSeconds(added)}s"

        when: "the launcher is stopped"
        List<ProcessHandle> processes = [launcher] + launcher.descendants().toList()
        launcher.destroy()
        BuildResult result = run.get(60, TimeUnit.SECONDS) as BuildResult

        then: "it shuts the application down and leaves no process behind"
        assertStopped(result)
        launcher.onExit().get(30, TimeUnit.SECONDS) != null
        processes.every { !it.alive }
        !result.output.contains("Exception in thread")
        !result.output.contains("A restricted method")
        result.output.contains("Development Mode Active")
        result.output.contains("Development pages: http://localhost:$port/dev?token=")
        portIsFree(port)
        println "mnDev ran for ${elapsedSeconds(started)}s"
    }

    def "mnDev starts the launcher again when a system property of the build gives it a generation budget it spends"() {
        given:
        int port = freePort()
        writeProject(port)
        writeController("HelloController", "/hello", "one")

        when: "mnDev runs with a budget of two generations"
        CompletableFuture<Object> run = startDev("-Dmicronaut.dev.max-generations=2")

        then:
        awaitBody(run, port, "/hello", "one", STARTUP_TIMEOUT)
        long first = Long.parseLong(awaitAny(run, port, "/pid", RELOAD_TIMEOUT))

        when: "a new class starts the second generation"
        writeController("SecondController", "/second", "second")

        then: "from the same process"
        awaitBody(run, port, "/second", "second", RELOAD_TIMEOUT)
        awaitAny(run, port, "/pid", RELOAD_TIMEOUT) == String.valueOf(first)

        when: "another would start a third"
        writeController("ThirdController", "/third", "third")

        then: "a new process serves it, and the build goes on"
        awaitBody(run, port, "/third", "third", STARTUP_TIMEOUT)
        long second = Long.parseLong(awaitAny(run, port, "/pid", RELOAD_TIMEOUT))
        second != first
        !ProcessHandle.of(first).present || !ProcessHandle.of(first).get().alive

        when: "the launcher is stopped"
        launcher = ProcessHandle.of(second).get()
        launcher.destroy()
        BuildResult result = run.get(60, TimeUnit.SECONDS) as BuildResult

        then:
        assertStopped(result)
        result.output.contains("The generation budget of the development process is spent: starting it again")
        portIsFree(port)
    }

    def "mnDev runs the application with the JVM arguments, system properties, environment and environments of run"() {
        given: "run sets the application's environment as a system property, as the Micronaut samples do"
        int port = freePort()
        writeProject(port)
        buildFile << """
            application {
                applicationDefaultJvmArgs = ["-Dfrom.default.jvm.args=default", "-Dprofile=default"]
            }
            tasks.named("run", JavaExec) {
                // run replaces the application's defaults: mnDev takes run's arguments, not the defaults
                jvmArgs = ["-Dfrom.default.jvm.args=default", "-Dprofile=local"]
                systemProperty("micronaut.environments", "h2")
                systemProperty("from.run", "run")
                systemProperty("both", "run")
                environment("FROM_RUN", "run")
                jvmArgs("-Dfrom.run.jvm.args=run")
                maxHeapSize = "320m"
            }
            tasks.named("mnDev", JavaExec) {
                // what mnDev sets itself wins
                systemProperty("both", "mnDev")
            }
        """
        writeSource("src/main/java/example/InheritedController.java", """
            package example;
            import io.micronaut.context.env.Environment;
            import io.micronaut.http.MediaType;
            import io.micronaut.http.annotation.Controller;
            import io.micronaut.http.annotation.Get;
            import io.micronaut.http.annotation.Produces;
            import java.lang.management.ManagementFactory;
            @Controller("/inherited")
            public class InheritedController {
                private final Environment environment;
                InheritedController(Environment environment) {
                    this.environment = environment;
                }
                @Get
                @Produces(MediaType.TEXT_PLAIN)
                public String index() {
                    long xmx = ManagementFactory.getRuntimeMXBean().getInputArguments().stream().filter("-Xmx320m"::equals).count();
                    return "h2=" + environment.getActiveNames().contains("h2")
                        + " from.run=" + System.getProperty("from.run")
                        + " both=" + System.getProperty("both")
                        + " FROM_RUN=" + System.getenv("FROM_RUN")
                        + " run.jvm.args=" + System.getProperty("from.run.jvm.args")
                        + " default.jvm.args=" + System.getProperty("from.default.jvm.args")
                        + " profile=" + System.getProperty("profile")
                        + " xmx=" + xmx;
                }
            }
        """)

        when:
        CompletableFuture<Object> run = startDev()
        String body = awaitAny(run, port, "/inherited", STARTUP_TIMEOUT)
        launcher = ProcessHandle.of(Long.parseLong(awaitAny(run, port, "/pid", RELOAD_TIMEOUT))).get()
        List<String> arguments = arguments(launcher)

        then: "each once, and mnDev's own value over run's"
        body.startsWith("h2=true ")
        body.contains(" from.run=run ")
        body.contains(" both=mnDev ")
        body.contains(" FROM_RUN=run ")
        body.contains(" run.jvm.args=run ")
        body.contains(" default.jvm.args=default ")
        body.contains(" profile=local ")
        body.endsWith(" xmx=1")
        arguments.count { it == "-Dfrom.default.jvm.args=default" } == 1
        arguments.count { it == "--enable-native-access=ALL-UNNAMED" } == 1

        when: "the launcher is stopped"
        launcher.destroy()
        BuildResult result = run.get(60, TimeUnit.SECONDS) as BuildResult

        then:
        assertStopped(result)
        launcher.onExit().get(30, TimeUnit.SECONDS) != null
    }

    def "a variable run sets keeps run's value when the build's changes, and one run inherits takes the build's"() {
        given:
        int port = freePort()
        writeProject(port)
        buildFile << """
            tasks.named("run", JavaExec) {
                environment("APP_MODE", "local")
            }
        """
        writeSource("src/main/java/example/EnvironmentController.java", """
            package example;
            import io.micronaut.http.MediaType;
            import io.micronaut.http.annotation.Controller;
            import io.micronaut.http.annotation.Get;
            import io.micronaut.http.annotation.Produces;
            @Controller("/environment")
            public class EnvironmentController {
                @Get
                @Produces(MediaType.TEXT_PLAIN)
                public String index() {
                    return "APP_MODE=" + System.getenv("APP_MODE") + " UNRELATED_TO_RUN=" + System.getenv("UNRELATED_TO_RUN");
                }
            }
        """)

        when: "the build has the value run sets"
        Map<String, String> first = new HashMap<>(System.getenv())
        first.put("APP_MODE", "local")
        first.put("UNRELATED_TO_RUN", "local")
        CompletableFuture<Object> run = startDev(first, "--configuration-cache")
        String body = awaitAny(run, port, "/environment", STARTUP_TIMEOUT)
        launcher = ProcessHandle.of(Long.parseLong(awaitAny(run, port, "/pid", RELOAD_TIMEOUT))).get()

        then:
        body == "APP_MODE=local UNRELATED_TO_RUN=local"

        when: "the launcher is stopped"
        launcher.destroy()
        BuildResult result = run.get(60, TimeUnit.SECONDS) as BuildResult
        launcher.onExit().get(30, TimeUnit.SECONDS)

        then:
        assertStopped(result)

        when: "both change in the build's environment"
        Map<String, String> second = new HashMap<>(System.getenv())
        second.put("APP_MODE", "prod")
        second.put("UNRELATED_TO_RUN", "changed")
        run = startDev(second, "--configuration-cache")
        body = awaitAny(run, port, "/environment", STARTUP_TIMEOUT)
        launcher = ProcessHandle.of(Long.parseLong(awaitAny(run, port, "/pid", RELOAD_TIMEOUT))).get()

        then: "run's value is kept, and the inherited one is the build's"
        body == "APP_MODE=local UNRELATED_TO_RUN=changed"

        when:
        launcher.destroy()
        result = run.get(60, TimeUnit.SECONDS) as BuildResult

        then:
        assertStopped(result)
        launcher.onExit().get(30, TimeUnit.SECONDS) != null
    }

    def "mnDev reloads a Kotlin controller, compiled with KSP"() {
        given:
        int port = freePort()
        writeBuild(port, """
                id("org.jetbrains.kotlin.jvm") version "$EMBEDDED_KOTLIN_VERSION"
                id("com.google.devtools.ksp") version "${System.getProperty("ksp2Version")}"
                id("org.jetbrains.kotlin.plugin.allopen") version "$EMBEDDED_KOTLIN_VERSION"
        """, 'implementation("org.jetbrains.kotlin:kotlin-stdlib")')
        writeSource("src/main/kotlin/example/Application.kt", """
            package example
            import io.micronaut.runtime.Micronaut
            object Application {
                @JvmStatic fun main(args: Array<String>) {
                    Micronaut.run(Application::class.java, *args)
                }
            }
        """)
        def writeKotlin = { String name, String path, String body ->
            writeSource("src/main/kotlin/example/${name}.kt", """
                package example
                import io.micronaut.http.MediaType
                import io.micronaut.http.annotation.Controller
                import io.micronaut.http.annotation.Get
                import io.micronaut.http.annotation.Produces
                @Controller("$path")
                class $name {
                    @Get
                    @Produces(MediaType.TEXT_PLAIN)
                    fun index(): String = "$body"
                }
            """)
        }

        writeSource("src/main/kotlin/example/PidController.kt", """
            package example
            import io.micronaut.http.MediaType
            import io.micronaut.http.annotation.Controller
            import io.micronaut.http.annotation.Get
            import io.micronaut.http.annotation.Produces
            @Controller("/pid")
            class PidController {
                @Get
                @Produces(MediaType.TEXT_PLAIN)
                fun pid(): String = ProcessHandle.current().pid().toString()
            }
        """)

        expect:
        reloads(port, "[JAVA, KOTLIN] compiler(s)", writeKotlin)
    }

    def "mnDev reloads a Groovy controller"() {
        given:
        int port = freePort()
        writeBuild(port, 'id "groovy"', 'implementation("org.apache.groovy:groovy")')
        writeSource("src/main/groovy/example/Application.groovy", """
            package example
            import io.micronaut.runtime.Micronaut
            class Application {
                static void main(String[] args) {
                    Micronaut.run(Application, args)
                }
            }
        """)
        def writeGroovy = { String name, String path, String body ->
            writeSource("src/main/groovy/example/${name}.groovy", """
                package example
                import io.micronaut.http.MediaType
                import io.micronaut.http.annotation.Controller
                import io.micronaut.http.annotation.Get
                import io.micronaut.http.annotation.Produces
                @Controller("$path")
                class $name {
                    @Get
                    @Produces(MediaType.TEXT_PLAIN)
                    String index() {
                        "$body"
                    }
                }
            """)
        }

        writeSource("src/main/groovy/example/PidController.groovy", """
            package example
            import io.micronaut.http.MediaType
            import io.micronaut.http.annotation.Controller
            import io.micronaut.http.annotation.Get
            import io.micronaut.http.annotation.Produces
            @Controller("/pid")
            class PidController {
                @Get
                @Produces(MediaType.TEXT_PLAIN)
                String pid() {
                    String.valueOf(ProcessHandle.current().pid())
                }
            }
        """)

        expect:
        reloads(port, "[JAVA, GROOVY] compiler(s)", writeGroovy)
    }

    /**
     * Runs mnDev on a project, with a controller at /hello that the writer writes, then edited, and another added.
     */
    private boolean reloads(int port, String compilers, Closure writer) {
        writer("HelloController", "/hello", "one")
        CompletableFuture<Object> run = startDev()
        awaitBody(run, port, "/hello", "one", STARTUP_TIMEOUT)
        // the launcher runs the application: the edits answer from it, not from one started again
        String pid = awaitAny(run, port, "/pid", RELOAD_TIMEOUT)
        launcher = ProcessHandle.of(Long.parseLong(pid)).get()
        writer("HelloController", "/hello", "two")
        awaitBody(run, port, "/hello", "two", RELOAD_TIMEOUT)
        assert awaitAny(run, port, "/pid", RELOAD_TIMEOUT) == pid
        writer("AddedController", "/added", "added")
        awaitBody(run, port, "/added", "added", RELOAD_TIMEOUT)
        assert awaitAny(run, port, "/pid", RELOAD_TIMEOUT) == pid
        assert get(port, "/hello") == "two"
        launcher.destroy()
        BuildResult result = run.get(60, TimeUnit.SECONDS) as BuildResult
        assertStopped(result)
        assert result.output.contains(compilers)
        assert !result.output.contains("Reload failed")
        true
    }

    def "mnDev reloads an edit of a project depended on that uses what that project alone compiles against"() {
        given: "a project whose code uses its implementation and compileOnly dependencies, which the application's compile classpath does not hold"
        int port = freePort()
        writeBuild(port, "", 'implementation(project(":lib"))')
        settingsFile << "\ninclude 'lib'\n"
        writeSource("lib/build.gradle", """
            plugins { id "java-library" }
            $repositoriesBlock
            dependencies {
                implementation("org.apache.commons:commons-lang3:3.17.0")
                compileOnly("org.jetbrains:annotations:26.0.1")
            }
        """)
        writeGreeter("one")
        writeJavaSources()
        writeSource("src/main/java/example/HelloController.java", """
            package example;
            import io.micronaut.http.MediaType;
            import io.micronaut.http.annotation.Controller;
            import io.micronaut.http.annotation.Get;
            import io.micronaut.http.annotation.Produces;
            @Controller("/hello")
            public class HelloController {
                @Get
                @Produces(MediaType.TEXT_PLAIN)
                public String index() {
                    return lib.Greeter.greeting();
                }
            }
        """)

        when: "mnDev runs in the background"
        CompletableFuture<Object> run = startDev()

        then: "the application answers with the class as written"
        awaitBody(run, port, "/hello", "ONE", STARTUP_TIMEOUT)
        long pid = Long.parseLong(awaitAny(run, port, "/pid", RELOAD_TIMEOUT))

        when: "the class of the project depended on is edited"
        launcher = ProcessHandle.of(pid).get()
        writeGreeter("two")

        then: "it compiles, and the edit answers from the same process"
        awaitBody(run, port, "/hello", "TWO", RELOAD_TIMEOUT)
        awaitAny(run, port, "/pid", RELOAD_TIMEOUT) == String.valueOf(pid)

        and: "nothing of it lands in the application's output, which the jar task packages"
        file("build/micronaut-dev/siblings/classes/lib/Greeter.class").exists()
        !file("build/classes/java/main/lib").exists()

        when: "the launcher is stopped"
        launcher.destroy()
        BuildResult result = run.get(60, TimeUnit.SECONDS) as BuildResult

        then:
        assertStopped(result)
        launcher.onExit().get(30, TimeUnit.SECONDS) != null
    }

    private void writeProject(int port) {
        writeBuild(port)
        writeJavaSources()
    }

    private void writeBuild(int port, String plugins = "", String dependencies = "") {
        settingsFile << "rootProject.name = 'hello-world'"
        buildFile << """
            plugins {
                $plugins
                id "io.micronaut.application"
            }
            group = "example"
            micronaut {
                version "$micronautVersion"
                runtime "netty"
                dev {
                    // no server on the default port, which another run may hold
                    liveReload {
                        enabled = false
                    }
                }
            }
            $repositoriesBlock
            // the application and the launcher both on the core that has development mode
            configurations.configureEach {
                resolutionStrategy.eachDependency {
                    if (requested.group == "io.micronaut") {
                        useVersion("$DEV_CORE_VERSION")
                    }
                }
            }
            dependencies {
                // the JSON the server answers errors with, from core
                runtimeOnly("io.micronaut:micronaut-jackson-databind")
                runtimeOnly("ch.qos.logback:logback-classic")
                $dependencies
            }
            application { mainClass = "example.Application" }
        """
        writeSource("src/main/resources/application.properties", """
            micronaut.application.name=hello-world
            micronaut.server.port=$port
        """)
        writeSource("src/main/resources/logback.xml", """
            <configuration>
                <appender name="STDOUT" class="ch.qos.logback.core.ConsoleAppender">
                    <encoder><pattern>%d{HH:mm:ss.SSS} %-5level %logger{36} - %msg%n</pattern></encoder>
                </appender>
                <root level="info"><appender-ref ref="STDOUT"/></root>
            </configuration>
        """)
    }

    private void writeJavaSources() {
        writeSource("src/main/java/example/Application.java", """
            package example;
            import io.micronaut.runtime.Micronaut;
            public class Application {
                public static void main(String[] args) {
                    Micronaut.run(Application.class, args);
                }
            }
        """)
        writeSource("src/main/java/example/PidController.java", """
            package example;
            import io.micronaut.http.MediaType;
            import io.micronaut.http.annotation.Controller;
            import io.micronaut.http.annotation.Get;
            import io.micronaut.http.annotation.Produces;
            @Controller("/pid")
            public class PidController {
                @Get
                @Produces(MediaType.TEXT_PLAIN)
                public String pid() {
                    return String.valueOf(ProcessHandle.current().pid());
                }
            }
        """)
    }

    /**
     * The launchers of this project, whichever process started them: a build in a daemon of its own, which an earlier
     * test may have started, runs outside this JVM's processes. The launcher is told by its main class and the project's
     * directory, of a name no other test's shares, in its arguments.
     */
    private List<ProcessHandle> launchers() {
        String project = baseDir.fileName.toString()
        new ArrayList<>(ProcessHandle.allProcesses().filter { process ->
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

    private void writeController(String name, String path, String body) {
        File source = file("src/main/java/example/${name}.java")
        long previous = source.exists() ? source.lastModified() : 0
        writeSource(source, """
            package example;
            import io.micronaut.http.MediaType;
            import io.micronaut.http.annotation.Controller;
            import io.micronaut.http.annotation.Get;
            import io.micronaut.http.annotation.Produces;
            @Controller("$path")
            public class $name {
                @Get
                @Produces(MediaType.TEXT_PLAIN)
                public String index() {
                    return "$body";
                }
            }
        """)
        // a watcher comparing modification times sees the edit even within the file system's resolution
        if (source.lastModified() <= previous) {
            source.setLastModified(previous + 2000)
        }
    }

    private void writeGreeter(String body) {
        File source = file("lib/src/main/java/lib/Greeter.java")
        long previous = source.exists() ? source.lastModified() : 0
        writeSource(source, """
            package lib;
            import org.apache.commons.lang3.StringUtils;
            import org.jetbrains.annotations.NotNull;
            public class Greeter {
                @NotNull
                public static String greeting() {
                    return StringUtils.upperCase("$body");
                }
            }
        """)
        // a watcher comparing modification times sees the edit even within the file system's resolution
        if (source.lastModified() <= previous) {
            source.setLastModified(previous + 2000)
        }
    }

    private String awaitBody(CompletableFuture<Object> run, int port, String path, String expected, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos()
        String last = null
        while (System.nanoTime() < deadline) {
            assertRunning(run)
            last = get(port, path)
            if (last == expected) {
                return last
            }
            Thread.sleep(250)
        }
        throw new AssertionError("$path did not answer '$expected' within $timeout: last answer '$last'")
    }

    private String awaitAny(CompletableFuture<Object> run, int port, String path, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos()
        while (System.nanoTime() < deadline) {
            assertRunning(run)
            String body = get(port, path)
            if (body != null) {
                return body
            }
            Thread.sleep(250)
        }
        throw new AssertionError("$path did not answer within $timeout")
    }

    private static void assertRunning(CompletableFuture<Object> run) {
        if (run.done) {
            Object result = run.get()
            throw new AssertionError("mnDev ended before the application answered:\n" + (result instanceof BuildResult ? result.output : result))
        }
    }

    private String get(int port, String path) {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:$port$path")).timeout(Duration.ofSeconds(5)).build()
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString())
            response.statusCode() == 200 ? response.body() : null
        } catch (IOException ignored) {
            null
        }
    }

    private static int freePort() {
        new ServerSocket(0).withCloseable { it.localPort }
    }

    /**
     * A free port other than those already chosen, which the OS may hand out again once their sockets are closed.
     */
    private static int freePort(int... chosen) {
        int port = freePort()
        while (chosen.contains(port)) {
            port = freePort()
        }
        port
    }

    private static boolean portIsFree(int port) {
        try {
            new ServerSocket(port).close()
            true
        } catch (IOException ignored) {
            false
        }
    }

    private static String elapsedSeconds(long since) {
        String.format("%.1f", (System.nanoTime() - since) / 1e9d)
    }

    private void writeSource(String path, String source) {
        writeSource(file(path), source)
    }

    private static void writeSource(File file, String source) {
        file.parentFile.mkdirs()
        file.text = source.stripIndent()
    }
}

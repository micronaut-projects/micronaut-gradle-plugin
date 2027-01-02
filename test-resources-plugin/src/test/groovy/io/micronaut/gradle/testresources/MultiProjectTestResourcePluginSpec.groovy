package io.micronaut.gradle.testresources

import io.micronaut.gradle.AbstractGradleBuildSpec
import org.gradle.testkit.runner.TaskOutcome
import org.gradle.util.GradleVersion
import spock.lang.Requires
import spock.util.concurrent.PollingConditions

@Requires({ !os.windows })
class MultiProjectTestResourcePluginSpec extends AbstractGradleBuildSpec {

    @Requires({ GradleVersion.current() >= GradleVersion.version("9.7") })
    def "stops the test resources service after storing and reusing the configuration cache with isolated projects"() {
        prepareIsolatedTestResourcesBuild()

        // Use a separate Gradle daemon: embedded TestKit with JaCoCo cannot store the configuration cache.
        def runner = configureRunner('--isolated-projects', '--configuration-cache', ':app1:internalStartTestResourcesService', ':app2:help')
                .withDebug(false)

        when:
        def first = runner.build()

        then:
        first.task(':app1:internalStartTestResourcesService').outcome == TaskOutcome.SUCCESS
        first.output.contains('Configuration cache entry stored')
        assertServerStopped(first.output)

        when:
        def second = runner.build()

        then:
        second.task(':app1:internalStartTestResourcesService').outcome == TaskOutcome.SUCCESS
        second.output.contains('Reusing configuration cache')
        assertServerStopped(second.output)
    }

    @Requires({ GradleVersion.current() >= GradleVersion.version("9.7") })
    def "keeps the standalone test resources service running with isolated projects and configuration cache"() {
        prepareIsolatedTestResourcesBuild()
        def runner = configureRunner('--isolated-projects', '--configuration-cache', ':app1:startTestResourcesService')
                .withDebug(false)
        def stopRunner = configureRunner('--isolated-projects', ':app1:stopTestResourcesService')
                .withDebug(false)

        when:
        def first = runner.build()

        then:
        first.output.contains('Configuration cache entry stored')
        int firstPort = startedPort(first.output)
        canConnectTo(firstPort)

        when:
        stopRunner.build()
        new PollingConditions(timeout: 5).eventually {
            assert !canConnectTo(firstPort)
        }
        def second = runner.build()

        then:
        second.output.contains('Reusing configuration cache')
        canConnectTo(startedPort(second.output))

        cleanup:
        stopRunner?.build()
    }

    private void prepareIsolatedTestResourcesBuild() {
        withSample("test-resources/isolated-multiproject")
        buildFile.text = ""
        settingsFile << """
            dependencyResolutionManagement {
                $repositoriesBlock
            }
        """
        file("app1/build.gradle") << """
            micronaut.testResources.inferClasspath = false
        """
    }

    private static int startedPort(String output) {
        def started = output =~ /A Micronaut Test Resources server is listening on port (\d+)/
        assert started.find()
        started.group(1).toInteger()
    }

    private void assertServerStopped(String output) {
        int port = startedPort(output)
        try {
            new PollingConditions(timeout: 5).eventually {
                assert !canConnectTo(port)
            }
        } catch (AssertionError failure) {
            try {
                configureRunner(':app1:stopTestResourcesService').withDebug(false).build()
            } catch (Exception cleanupFailure) {
                failure.addSuppressed(cleanupFailure)
            }
            throw failure
        }
    }

    private static boolean canConnectTo(int port) {
        try {
            new Socket().withCloseable {
                it.connect(new InetSocketAddress('127.0.0.1', port), 1000)
            }
            return true
        } catch (ConnectException ignored) {
            return false
        }
    }

    def "can share a test resources service in a multiproject"() {
        withSample("test-resources/multiproject")

        when:
        def result = build 'test'

        then:
        result.task(':testresources:internalStartTestResourcesService').outcome == TaskOutcome.SUCCESS
        result.task(':app1:test').outcome == TaskOutcome.SUCCESS
        result.task(':app2:test').outcome == TaskOutcome.SUCCESS
        result.task(':app3:test').outcome == TaskOutcome.SUCCESS
        result.output.contains "Loaded 4 test resources resolvers"
        result.output.contains "demo.GreetingTestResource"
        result.output.contains "io.micronaut.testresources.testcontainers.GenericTestContainerProvider"
        result.output.contains "io.micronaut.testresources.mysql.MySQLTestResourceProvider"
        result.output.contains "io.micronaut.testresources.postgres.PostgreSQLTestResourceProvider"
    }

    def "runs the application with test resources support in a multiproject consumer"() {
        withSample("test-resources/multiproject")

        // The sample Application.java already checks System.getProperty("interruptStartup"),
        // but the build.gradle doesn't forward the system property from Gradle to the JVM.
        file("app1/build.gradle") << """
            tasks.withType(JavaExec).configureEach {
                if (System.getProperty("interruptStartup")) {
                    systemProperty "interruptStartup", "true"
                }
            }
        """

        when:
        def result = build '-DinterruptStartup=true', ':app1:run'

        then:
        result.task(':testresources:internalStartTestResourcesService').outcome == TaskOutcome.SUCCESS
        result.task(':app1:run').outcome == TaskOutcome.SUCCESS
        result.output.contains "Loaded 4 test resources resolvers"
    }

    def "can use independent test resource services"() {
        withSample("test-resources/isolated-multiproject")

        when:
        def result = build 'test'

        then:
        result.task(':app1:internalStartTestResourcesService').outcome == TaskOutcome.SUCCESS
        result.task(':app1:test').outcome == TaskOutcome.SUCCESS
        result.task(':app2:internalStartTestResourcesService').outcome == TaskOutcome.SUCCESS
        result.task(':app2:test').outcome == TaskOutcome.SUCCESS
        result.task(':app3:internalStartTestResourcesService').outcome == TaskOutcome.SUCCESS
        result.task(':app3:test').outcome == TaskOutcome.SUCCESS
        if (System.getenv("TESTCONTAINERS_RYUK_DISABLED") != "true") {
            assert result.output.count("Creating container for image: testcontainers/ryuk") == 3
        }
    }

    def "detects transitive runtime classpath modules from project dependencies"() {
        withSample("test-resources/transitive-runtime-classpath")

        when:
        def result = build 'test'

        then:
        result.task(':app:internalStartTestResourcesService').outcome == TaskOutcome.SUCCESS
        result.task(':app:test').outcome == TaskOutcome.SUCCESS
        result.output.contains "io.micronaut.testresources.kafka.KafkaTestResourceProvider"
        result.output.contains "io.micronaut.testresources.redis.RedisTestResourceProvider"
        result.output.contains "io.micronaut.testresources.testcontainers.GenericTestContainerProvider"
        result.output.count("io.micronaut.testresources.redis.RedisTestResourceProvider") == 1
    }

}

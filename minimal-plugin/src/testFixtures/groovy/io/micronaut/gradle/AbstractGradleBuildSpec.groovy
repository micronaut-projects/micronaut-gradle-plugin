package io.micronaut.gradle

import io.micronaut.gradle.graalvm.GraalUtil
import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.BuildTask
import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import spock.lang.Specification
import spock.util.environment.Jvm

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption

abstract class AbstractGradleBuildSpec extends Specification {
    /**
     * A mirror of Maven Central, which stands in for it in the builds of the tests: the build's own, its
     * {@code mavenCentralMirrorUrl} property, or Google's where a test runs outside the build, as from an IDE. Not
     * tried before Maven Central but instead of it: a module the mirror does not hold, a plugin of the Gradle Plugin
     * Portal or a version a test expects to be missing, would otherwise be looked up on Maven Central, whose rate
     * limit fails the whole resolution.
     */
    static final String MAVEN_CENTRAL_MIRROR = System.getProperty("mavenCentralMirrorUrl",
            "https://maven-central.storage-download.googleapis.com/maven2/")

    protected static final String SHARED_ARENA_SUPPORT = "-H:+SharedArenaSupport"

    static boolean isGraalVmAvailable() {
        if (GraalUtil.isGraalJVM()) {
            return true
        }
        String graalvmHome = System.getenv("GRAALVM_HOME")
        if (graalvmHome != null) {
            Path nativeImage = Paths.get(graalvmHome, "bin", "native-image")
            if (Files.exists(nativeImage)) {
                return true
            }
        }
        return false
    }

    static boolean isDockerAvailable() {
        String dockerHost = System.getenv("DOCKER_HOST")
        if (dockerHost) {
            if (dockerHost.startsWith("unix://")) {
                String socketPath = dockerHost.substring("unix://".length())
                return new File(socketPath).exists()
            }
            // tcp://, npipe://, etc. Assume Docker is reachable if configured.
            return true
        }
        return new File("/var/run/docker.sock").exists() ||
                new File(new File(System.getProperty("user.home")), ".docker/run/docker.sock").exists()
    }

    boolean allowSnapshots = false
    // This flag is only for local tests, do not push with this flag set to true
    boolean allowMavenLocal = false

    boolean reproducibleArchives = true

    String getMicronautVersion() {
        System.getProperty("micronautVersion")
    }

    String getShadowVersion() {
        System.getProperty("shadowVersion")
    }

    boolean containsDependency(String mavenCoordinate, String configuration) {
        BuildResult result = build('dependencies', "--configuration", configuration)
        BuildTask task = result.task(":dependencies")
        assert task.outcome == TaskOutcome.SUCCESS
        result.output.contains(mavenCoordinate)
    }

    @Rule
    TemporaryFolder testProjectDir = new TemporaryFolder()
    protected Path baseDir

    File getSettingsFile() {
        baseDir.resolve("settings.gradle").toFile()
    }

    File getBuildFile() {
        baseDir.resolve("build.gradle").toFile()
    }

    File getKotlinBuildFile() {
        baseDir.resolve("build.gradle.kts").toFile()
    }

    // This can be used during development to add statements like includeBuild
    final List<String> postSettingsStatements = [
    ]

    def setup() {
        baseDir = testProjectDir.root.toPath()
    }

    void withSpacesInTestDir() {
        baseDir = testProjectDir.newFolder("with spaces").toPath()
    }

    protected void withSample(String name) {
        File sampleDir = new File("../samples/$name").canonicalFile
        copySample(sampleDir.toPath(), baseDir)
        buildFile << """
            allprojects {
                $repositoriesBlock
            }
        """
        def jacocoConf = AbstractGradleBuildSpec.classLoader.getResourceAsStream("testkit-gradle.properties")?.text
        if (jacocoConf) {
            println "Configuring Code Coverage support: ${jacocoConf}"
            file("gradle.properties") << jacocoConf
        }
        File gradleProperties = file("gradle.properties")
        if (gradleProperties.exists() && micronautVersion != null) {
            def writer = new StringWriter()
            gradleProperties.newReader().transformLine(writer) { line ->
                if (line.startsWith("micronautVersion=")) {
                    return "micronautVersion=$micronautVersion"
                }
                return line
            }
            gradleProperties.text = writer.toString()
        }
    }

    private static void copySample(Path from, Path into) {
        Files.walk(from).forEach(sourcePath -> {
            Path target = into.resolve(from.relativize(sourcePath))
            if (Files.isDirectory(sourcePath)) {
                Files.createDirectories(target)
            } else {
                Files.copy(sourcePath, target, StandardCopyOption.REPLACE_EXISTING)
            }
        })
    }

    File file(String relativePath) {
        baseDir.resolve(relativePath).toFile()
    }

    protected static String guardString(String s, boolean flag) {
        if (flag) {
            s
        } else {
            ""
        }
    }

    def getRepositoriesBlock(String dsl = 'groovy') {
        if (dsl == 'groovy') {
            // setUrl, not url =: some Kotlin build scripts use this block too, where a String is not a URI
            """repositories {
    ${guardString('mavenLocal()', allowMavenLocal)}
    maven { setUrl("$MAVEN_CENTRAL_MIRROR") }
    ${guardString('maven { url = "https://s01.oss.sonatype.org/content/repositories/snapshots" }', allowSnapshots)}
}"""

        } else {
            """repositories {
    ${guardString('mavenLocal()', allowMavenLocal)}
    maven { setUrl("$MAVEN_CENTRAL_MIRROR") }
    ${guardString('maven { setUrl("https://s01.oss.sonatype.org/content/repositories/snapshots/") }', allowSnapshots)}
}"""

        }
    }

    /**
     * Settings code for a build that applies the catalog plugin and declares no settings repository: checks that the
     * plugin added Maven Central, then points that repository at the mirror before the version catalog is resolved.
     * The plugin adds the repository once the settings are evaluated, before this code runs, as it was applied first.
     */
    String getCatalogPluginMavenCentralRedirect() {
        """gradle.settingsEvaluated { s ->
    def central = s.dependencyResolutionManagement.repositories.findByName(ArtifactRepositoryContainer.DEFAULT_MAVEN_CENTRAL_REPO_NAME)
    assert central != null : 'the catalog plugin did not add Maven Central to settings that declare no repository'
    assert central.url.toString() == ArtifactRepositoryContainer.MAVEN_CENTRAL_URL
    central.setUrl("$MAVEN_CENTRAL_MIRROR")
}"""
    }

    void withNativeImageDryRun() {
        buildFile << """
            graalvmNative.binaries.all {
                buildArgs.add("--dry-run")
            }
        """
    }


    private void prepareBuild() {
        if (postSettingsStatements) {
            postSettingsStatements.each {
                settingsFile << "\n$it\n"
            }
            postSettingsStatements.clear()
        }
        if (reproducibleArchives) {
            if (buildFile.exists()) {
                buildFile << """            
                tasks.withType(AbstractArchiveTask).configureEach {
                    preserveFileTimestamps = false
                    reproducibleFileOrder = true
                }
            """
            } else if (kotlinBuildFile.exists()) {
                kotlinBuildFile << """            
                tasks.withType<AbstractArchiveTask>().configureEach {
                    setPreserveFileTimestamps(false)
                    setReproducibleFileOrder(true)
                }
            """
            }
            // this is so that we don't append the same text on every invocation of builds
            reproducibleArchives = false
        }
    }

    protected GradleRunner newRunner() {
        GradleRunner.create()
                .withPluginClasspath()
    }

    BuildResult build(String... args) {
        configureRunner(args)
                .run()
    }

    BuildResult fails(String... args) {
        configureRunner(args)
                .buildAndFail()
    }

    GradleRunner configureRunner(String... args) {
        prepareBuild()
        def runner = newRunner()
        if (Jvm.current.java16Compatible) {
            if (Jvm.current.java16Compatible) {
                runner = runner.withJvmArguments(
                        '--illegal-access=permit',
                        '--add-exports=jdk.compiler/com.sun.tools.javac.util=ALL-UNNAMED',
                        '--add-opens=java.base/java.lang.invoke=ALL-UNNAMED'
                )
            }
        }
        runner.withProjectDir(baseDir.toFile())
                .withArguments(["--no-watch-fs",
                                 "-S",
                                 "-Porg.gradle.java.installations.auto-download=false",
                                 "-Porg.gradle.java.installations.auto-detect=false",
                                 "-Porg.gradle.java.installations.fromEnv=GRAALVM_HOME",
                                  "-Dio.micronaut.graalvm.rich.output=false",
                                  *args])
                .forwardStdOutput(System.out.newWriter())
                .forwardStdError(System.err.newWriter())
                .withDebug(true)
    }

    static String normalizeLineEndings(String s) {
        s.replaceAll("\\r\\n?", "\n")
    }

    static String normalizeNativeDockerfileConfigDirs(String s) {
        List<String> normalized = []
        List<String> configDirLines = []
        int configDirLineKind = 0
        s.readLines().each { line ->
            int lineKind = nativeDockerfileConfigDirLineKind(line)
            if (lineKind == 0) {
                flushNativeDockerfileConfigDirLines(normalized, configDirLines)
                configDirLineKind = 0
                normalized.add(line)
            } else {
                if (configDirLineKind != 0 && configDirLineKind != lineKind) {
                    flushNativeDockerfileConfigDirLines(normalized, configDirLines)
                }
                configDirLineKind = lineKind
                configDirLines.add(line)
            }
        }
        flushNativeDockerfileConfigDirLines(normalized, configDirLines)
        normalized.join("\n")
    }

    static String removeNativeDockerfileConfigDirLines(String s) {
        s.readLines().findAll { nativeDockerfileConfigDirLineKind(it) == 0 }.join("\n")
    }

    private static void flushNativeDockerfileConfigDirLines(List<String> normalized, List<String> configDirLines) {
        if (!configDirLines.empty) {
            normalized.addAll(configDirLines.sort())
            configDirLines.clear()
        }
    }

    private static int nativeDockerfileConfigDirLineKind(String line) {
        String trimmedLine = line.trim()
        if (trimmedLine.startsWith("RUN mkdir -p ") && trimmedLine.contains("/config-dirs/")) {
            return 1
        }
        if (trimmedLine.startsWith("COPY --link config-dirs/")) {
            return 2
        }
        0
    }

    private static determineArgFileName(String lookupString) {
        String name = lookupString.substring(lookupString.lastIndexOf('@') + 1)
        return name.substring(0, name.indexOf(".args") + 5)
    }

    static String argFileContentsOf(BuildResult result) {
        result.output.lines().filter {
            it.contains('Starting process') && it.contains('native-image') && !it.contains('--version')
        }.map {
            int workingDirIdx = it.indexOf('Working directory: ')
            int commandIdx = it.indexOf('Command: ')
            String workingDirectory = it.substring(workingDirIdx + 'Working directory: '.length(), commandIdx).trim()
            new File(new File(workingDirectory), determineArgFileName(it))
        }.findFirst()
                .map { it.text }
                .orElse("")
    }

    String getWithSerde() {
        """
            dependencies {
                runtimeOnly 'io.micronaut.serde:micronaut-serde-jackson'
            }
        """
    }
}

package io.micronaut.gradle.dev

import io.micronaut.gradle.fixtures.AbstractEagerConfiguringFunctionalTest
import org.gradle.testkit.runner.TaskOutcome
import spock.lang.IgnoreIf
import spock.lang.Shared

class MicronautDevFunctionalTest extends AbstractEagerConfiguringFunctionalTest {

    @Shared
    private final String kotlin2Version = System.getProperty("kotlin2Version")
    @Shared
    private final String ksp2Version = System.getProperty("ksp2Version")
    // the Kotlin the launcher compiles with, the Build Tools API it uses being of Kotlin 2.4
    private static final String EMBEDDED_KOTLIN_VERSION = "2.4.10"
    // a Kotlin older than the one the embedded compilation needs, whatever Kotlin the build tests with
    private static final String PRE_EMBEDDED_KOTLIN_VERSION = "2.3.21"

    def "the manifest describes a Java project and the mnDev task is registered"() {
        given:
        settingsFile << "rootProject.name = 'hello-world'"
        buildFile << """
            plugins {
                id "io.micronaut.application"
            }
            group = "example"
            micronaut {
                version "$micronautVersion"
                runtime "netty"
                dev {
                    strategy = "restart"
                    retain("javax.sql.DataSource")
                    liveReload {
                        port = 35730
                        injectScript = false
                    }
                }
            }
            $repositoriesBlock
            application { mainClass = "example.Application" }
        """
        writeApplication("java", "src/main/java/example/Application.java", """
            package example;
            public class Application {
                public static void main(String[] args) { }
            }
        """)
        file("src/main/resources/static").mkdirs()
        file("src/main/resources/application.yml") << "micronaut:\n  application:\n    name: hello\n"
        file("src/main/resources/static/app.css") << "body {}"

        when:
        def result = buildManifest()

        then:
        result.task(":mnDevManifest").outcome == TaskOutcome.SUCCESS
        def manifest = manifest()
        manifest."micronaut.dev.main-class" == "example.Application"
        manifest."micronaut.dev.strategy" == "restart"
        manifest."micronaut.dev.compile.mode" == "embedded"
        manifest."micronaut.dev.compile.incremental" == "true"
        manifest."micronaut.dev.build-tool" == "gradle"
        manifest."micronaut.dev.build-tool.trigger".endsWith("micronaut-dev" + File.separator + "reload")
        manifest."micronaut.dev.retain" == "javax.sql.DataSource"
        manifest."micronaut.dev.livereload.port" == "35730"
        manifest."micronaut.dev.livereload.inject-script" == "false"
        manifest."micronaut.dev.generations" == file("build/micronaut-dev/generations").canonicalPath
        manifest."micronaut.dev.sources.java".endsWith("src" + File.separator + "main" + File.separator + "java")
        manifest."micronaut.dev.resources.config".endsWith("src" + File.separator + "main" + File.separator + "resources")
        manifest."micronaut.dev.resources.static".endsWith("static")
        manifest."micronaut.dev.compile.java.output".endsWith("build" + File.separator + "classes" + File.separator + "java" + File.separator + "main")
        manifest."micronaut.dev.compile.java.generated-sources".contains("annotationProcessor")
        manifest."micronaut.dev.compile.java.options" == "@java-options.argfile"
        file("build/micronaut-dev/java-options.argfile").readLines().containsAll(["-parameters", "-Amicronaut.processing.group=example", "-Amicronaut.processing.module=hello-world"])

        and: "the reloadable tier is the project's outputs, the parent tier the modules"
        manifest."micronaut.dev.reloadable".contains("classes" + File.separator + "java" + File.separator + "main")
        manifest."micronaut.dev.reloadable".contains("resources" + File.separator + "main")
        manifest."micronaut.dev.runtime-classpath" == "@runtime.argfile"
        def runtime = file("build/micronaut-dev/runtime.argfile").readLines()
        runtime.any { it.contains("micronaut-http-server-netty-") }
        runtime.every { !it.contains("hello-world") }
        manifest."micronaut.dev.processor-path" == "@processors.argfile"
        file("build/micronaut-dev/processors.argfile").readLines().any { it.contains("micronaut-inject-java") }
        file("build/micronaut-dev/compile.argfile").readLines().any { it.contains("micronaut-inject-") }

        when:
        def tasks = build("tasks", "--all")

        then:
        tasks.output.contains("mnDev - Runs the application in development mode")

        when: "the configuration cache stores the manifest task and reuses it"
        file("build/micronaut-dev").deleteDir()
        def stored = build("mnDevManifest", "--configuration-cache")
        def reused = build("mnDevManifest", "--configuration-cache")

        then:
        stored.output.contains("Configuration cache entry stored")
        reused.output.contains("Reusing configuration cache")
        reused.task(":mnDevManifest").outcome in [TaskOutcome.SUCCESS, TaskOutcome.UP_TO_DATE]
        this.manifest()."micronaut.dev.main-class" == "example.Application"
    }

    def "the sources of the projects depended on are listed with the application's"() {
        given:
        settingsFile << """
            rootProject.name = 'hello-world'
            include 'lib'
            include 'common'
        """
        buildFile << """
            plugins {
                id "io.micronaut.application"
            }
            micronaut {
                version "$micronautVersion"
                runtime "netty"
            }
            $repositoriesBlock
            dependencies {
                implementation(project(":lib"))
            }
            application { mainClass = "example.Application" }
        """
        file("lib").mkdirs()
        file("lib/build.gradle") << """
            plugins { id "java-library" }
            $repositoriesBlock
            dependencies { api(project(":common")) }
        """
        file("common").mkdirs()
        file("common/build.gradle") << """
            plugins { id "java-library" }
            $repositoriesBlock
        """
        writeApplication("java", "src/main/java/example/Application.java", """
            package example;
            public class Application {
                public static void main(String[] args) { }
            }
        """)
        writeApplication("java", "lib/src/main/java/lib/Greeter.java", "package lib; public class Greeter { }")
        writeApplication("java", "common/src/main/java/common/Greeting.java", "package common; public class Greeting { }")
        file("common/src/main/resources").mkdirs()
        file("common/src/main/resources/common.properties") << "a=b"

        when:
        def result = buildManifest()

        then: "the application's own sources and those of lib and, through it, common"
        result.task(":mnDevManifest").outcome == TaskOutcome.SUCCESS
        def manifest = manifest()
        def sources = manifest."micronaut.dev.sources.java".split(File.pathSeparator).toList()
        sources.size() == 3
        sources.any { it.endsWith("lib" + File.separator + "src" + File.separator + "main" + File.separator + "java") }
        sources.any { it.endsWith("common" + File.separator + "src" + File.separator + "main" + File.separator + "java") }
        manifest."micronaut.dev.resources.config".contains("common" + File.separator + "src" + File.separator + "main" + File.separator + "resources")
        def reloadable = manifest."micronaut.dev.reloadable".split(File.pathSeparator).toList()
        reloadable[0].endsWith("classes" + File.separator + "java" + File.separator + "main")
        !reloadable[0].contains("lib" + File.separator)
        reloadable.any { it.contains("lib" + File.separator + "build") }
        reloadable.any { it.contains("common" + File.separator + "build") }

        and: "what the launcher compiles of them goes where the jar task does not read"
        def siblingSources = manifest."micronaut.dev.compile.sibling-sources".split(File.pathSeparator).toList()
        siblingSources.size() == 2
        siblingSources.any { it.endsWith("lib" + File.separator + "src" + File.separator + "main" + File.separator + "java") }
        siblingSources.any { it.endsWith("common" + File.separator + "src" + File.separator + "main" + File.separator + "java") }
        manifest."micronaut.dev.compile.sibling-output".endsWith("build" + File.separator + "micronaut-dev" + File.separator + "siblings")

        when: "each project compiles into its own output, and the application's JVM arguments, which mnDev gives the launcher, have it compile Java all the same"
        buildFile.text = buildFile.text
            .replace('runtime "netty"', 'runtime "netty"\n                dev { compile = "build-tool" }')
            .replace('application { mainClass = "example.Application" }', 'application {\n                mainClass = "example.Application"\n                applicationDefaultJvmArgs = ["-Dmicronaut.dev.compile.java.mode=embedded"]\n            }')
        buildManifest()

        then: "what it compiles of the projects depended on still goes to the directory of its own"
        this.manifest()."micronaut.dev.compile.mode" == "build-tool"
        this.manifest()."micronaut.dev.compile.sibling-sources".split(File.pathSeparator).size() == 2
        this.manifest()."micronaut.dev.compile.sibling-output".endsWith("build" + File.separator + "micronaut-dev" + File.separator + "siblings")
    }

    def "a project substituted for a library of an external module is listed with the application's sources"() {
        given:
        settingsFile << """
            rootProject.name = 'hello-world'
            include 'common'
        """
        buildFile << """
            plugins {
                id "io.micronaut.application"
            }
            micronaut {
                version "$micronautVersion"
                runtime "netty"
            }
            $repositoriesBlock
            repositories {
                maven { setUrl(file("repo").toURI()) }
            }
            configurations.configureEach {
                resolutionStrategy.dependencySubstitution {
                    substitute(module("ext:common")).using(project(":common"))
                }
            }
            dependencies {
                implementation("ext:wrapper:1.0")
            }
            application { mainClass = "example.Application" }
        """
        // an external module, without an artifact of its own, that depends on the library the project replaces
        file("repo/ext/wrapper/1.0").mkdirs()
        file("repo/ext/wrapper/1.0/wrapper-1.0.pom") << """<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0">
    <modelVersion>4.0.0</modelVersion>
    <groupId>ext</groupId>
    <artifactId>wrapper</artifactId>
    <version>1.0</version>
    <packaging>pom</packaging>
    <dependencies>
        <dependency>
            <groupId>ext</groupId>
            <artifactId>common</artifactId>
            <version>1.0</version>
        </dependency>
    </dependencies>
</project>
"""
        file("common").mkdirs()
        file("common/build.gradle") << """
            plugins { id "java-library" }
            $repositoriesBlock
        """
        writeApplication("java", "src/main/java/example/Application.java", """
            package example;
            public class Application {
                public static void main(String[] args) { }
            }
        """)
        writeApplication("java", "common/src/main/java/common/Greeting.java", "package common; public class Greeting { }")

        when:
        def result = buildManifest()

        then: "the sources of common, which the external module reaches"
        result.task(":mnDevManifest").outcome == TaskOutcome.SUCCESS
        def sources = manifest()."micronaut.dev.sources.java".split(File.pathSeparator).toList()
        sources.size() == 2
        sources.any { it.endsWith("common" + File.separator + "src" + File.separator + "main" + File.separator + "java") }
    }

    def "an edit of a project depended on compiles against what that project compiles against"() {
        given: "projects with dependencies the application's compile classpath and processor path do not hold"
        settingsFile << """
            rootProject.name = 'hello-world'
            include 'lib'
            include 'common'
            include 'compile-only'
        """
        buildFile << """
            plugins {
                id "io.micronaut.application"
            }
            micronaut {
                version "$micronautVersion"
                runtime "netty"
            }
            $repositoriesBlock
            dependencies {
                implementation(project(":lib"))
            }
            application { mainClass = "example.Application" }
        """
        file("lib").mkdirs()
        file("lib/build.gradle") << """
            plugins { id "java-library" }
            $repositoriesBlock
            dependencies {
                implementation(project(":common"))
                implementation("org.apache.commons:commons-lang3:3.17.0")
                compileOnly(project(":compile-only"))
                compileOnly("org.jetbrains:annotations:26.0.1")
                annotationProcessor("org.mapstruct:mapstruct-processor:1.6.3")
            }
        """
        file("common").mkdirs()
        file("common/build.gradle") << """
            plugins { id "java-library" }
            $repositoriesBlock
            dependencies {
                implementation("org.apache.commons:commons-text:1.13.0")
                annotationProcessor("org.immutables:value:2.10.1")
            }
        """
        file("compile-only").mkdirs()
        file("compile-only/build.gradle") << """
            plugins { id "java-library" }
            $repositoriesBlock
        """
        writeApplication("java", "src/main/java/example/Application.java", """
            package example;
            public class Application {
                public static void main(String[] args) { }
            }
        """)
        writeApplication("java", "lib/src/main/java/lib/Greeter.java", "package lib; public class Greeter { }")
        writeApplication("java", "common/src/main/java/common/Greeting.java", "package common; public class Greeting { }")
        writeApplication("java", "compile-only/src/main/java/provided/Provided.java", "package provided; public class Provided { }")

        when:
        def result = buildManifest()

        then: "the classpath holds what lib and, through it, common compile against, after the application's own"
        result.task(":mnDevManifest").outcome == TaskOutcome.SUCCESS
        def classpath = file("build/micronaut-dev/compile.argfile").readLines()
        classpath.any { it.contains("commons-lang3-") }
        classpath.any { it.contains("annotations-26") }
        classpath.any { it.contains("commons-text-") }
        classpath.findIndexOf { it.contains("micronaut-inject-") } < classpath.findIndexOf { it.contains("commons-lang3-") }

        and: "the outputs of a project lib alone compiles against are built, for the compilation to read"
        result.task(":compile-only:compileJava").outcome == TaskOutcome.SUCCESS
        classpath.any { it.contains("compile-only" + File.separator + "build") }

        and: "the processor path holds their processors, after the application's own"
        def processors = file("build/micronaut-dev/processors.argfile").readLines()
        processors.any { it.contains("mapstruct-processor-") }
        processors.any { it.contains("value-2.10.1") }
        processors.findIndexOf { it.contains("micronaut-inject-java") } < processors.findIndexOf { it.contains("mapstruct-processor-") }

        and: "the runtime classpath is left as it was"
        def runtime = file("build/micronaut-dev/runtime.argfile").readLines()
        !runtime.any { it.contains("annotations-26") || it.contains("mapstruct-processor-") }

        when: "test mode writes its manifest"
        build("mnTestManifest")

        then: "its compilation of the main sources holds them too"
        file("build/micronaut-dev/test/compile.argfile").readLines().any { it.contains("commons-lang3-") }
        file("build/micronaut-dev/test/processors.argfile").readLines().any { it.contains("mapstruct-processor-") }

        when: "the configuration cache stores the manifest task and reuses it"
        file("build/micronaut-dev").deleteDir()
        // a daemon, whose JVM the arguments of the fixture open what storing a compile task of these projects needs
        def stored = configureRunner("mnDevManifest", "--configuration-cache").withDebug(false).build()
        file("build/micronaut-dev").deleteDir()
        def reused = configureRunner("mnDevManifest", "--configuration-cache").withDebug(false).build()

        then:
        stored.output.contains("Configuration cache entry stored")
        reused.output.contains("Reusing configuration cache")
        file("build/micronaut-dev/compile.argfile").readLines() == classpath
        file("build/micronaut-dev/processors.argfile").readLines() == processors
    }

    def "the configuration cache stores mnDev and reuses it"() {
        given:
        settingsFile << "rootProject.name = 'hello-world'"
        buildFile << """
            plugins {
                id "io.micronaut.application"
            }
            micronaut {
                version "$micronautVersion"
                runtime "netty"
            }
            $repositoriesBlock
            application { mainClass = "example.Application" }
            // the launcher, of the core that has development mode, resolves for the classpath of mnDev
            configurations.configureEach {
                resolutionStrategy.eachDependency {
                    if (requested.group == "io.micronaut") {
                        useVersion("5.3.0")
                    }
                }
            }
        """

        when: "in a daemon of its own, which opens what the configuration cache serializes"
        def stored = configureRunner("mnDev", "--dry-run", "--configuration-cache").withDebug(false).build()
        def reused = configureRunner("mnDev", "--dry-run", "--configuration-cache").withDebug(false).build()

        then:
        stored.output.contains("Configuration cache entry stored")
        reused.output.contains("Reusing configuration cache")
    }

    def "in build-tool mode the classes task touches the trigger the launcher watches"() {
        given:
        settingsFile << "rootProject.name = 'hello-world'"
        buildFile << """
            plugins {
                id "io.micronaut.application"
            }
            micronaut {
                version "$micronautVersion"
                runtime "netty"
                dev {
                    compile = "build-tool"
                }
            }
            $repositoriesBlock
            application { mainClass = "example.Application" }
        """
        writeApplication("java", "src/main/java/example/Application.java", """
            package example;
            public class Application {
                public static void main(String[] args) { }
            }
        """)

        when:
        def result = build("classes")

        then:
        result.task(":mnDevTrigger").outcome == TaskOutcome.SUCCESS
        file("build/micronaut-dev/reload").exists()

        when: "embedded, the trigger is not touched"
        buildFile.text = buildFile.text.replace('compile = "build-tool"', 'compile = "embedded"')
        file("build/micronaut-dev/reload").delete()
        result = build("classes")

        then:
        result.task(":mnDevTrigger").outcome == TaskOutcome.SKIPPED
        !file("build/micronaut-dev/reload").exists()

        when: "a system property of the build, which the launcher reads too, asks for build-tool mode for Java only, in any case"
        file("gradle.properties") << "\nsystemProp.micronaut.dev.compile.java.mode=Build-Tool\n"
        result = build("classes")

        then:
        result.task(":mnDevTrigger").outcome == TaskOutcome.SUCCESS
        file("build/micronaut-dev/reload").exists()

        when: "a system property asks for build-tool mode for every language"
        file("gradle.properties").text = "systemProp.micronaut.dev.compile.mode=build-tool\n"
        file("build/micronaut-dev/reload").delete()
        result = build("classes")

        then:
        result.task(":mnDevTrigger").outcome == TaskOutcome.SUCCESS
        file("build/micronaut-dev/reload").exists()
    }

    def "paths holding a comma are listed in argument files, and a moved jar of the same content rewrites the classpaths"() {
        given:
        settingsFile << "rootProject.name = 'hello-world'"
        buildFile << """
            plugins {
                id "io.micronaut.application"
            }
            micronaut {
                version "$micronautVersion"
                runtime "netty"
            }
            $repositoriesBlock
            sourceSets {
                main {
                    java.srcDir("src/main/java,extra")
                    resources.srcDir("src/main/resources,extra")
                }
            }
            dependencies {
                implementation(fileTree("libs"))
            }
            application { mainClass = "example.Application" }
        """
        writeApplication("java", "src/main/java/example/Application.java", """
            package example;
            public class Application {
                public static void main(String[] args) { }
            }
        """)
        writeApplication("java", "src/main/java,extra/example/Extra.java", """
            package example;
            public class Extra { }
        """)
        file("src/main/resources,extra").mkdirs()
        file("src/main/resources,extra/application.properties") << "micronaut.application.name=hello\n"
        writeJar("libs/one/helper.jar")

        when:
        def result = buildManifest()

        then:
        result.task(":mnDevManifest").outcome == TaskOutcome.SUCCESS
        def manifest = manifest()
        manifest."micronaut.dev.sources.java" == "@sources-java.argfile"
        canonical(file("build/micronaut-dev/sources-java.argfile").readLines()) == [
            file("src/main/java").canonicalPath, file("src/main/java,extra").canonicalPath
        ]
        manifest."micronaut.dev.resources.config" == "@resources-config.argfile"
        canonical(file("build/micronaut-dev/resources-config.argfile").readLines()).contains(file("src/main/resources,extra").canonicalPath)
        canonical(file("build/micronaut-dev/runtime.argfile").readLines()).contains(file("libs/one/helper.jar").canonicalPath)

        when: "an argument file of a path list is deleted"
        file("build/micronaut-dev/sources-java.argfile").delete()
        result = buildManifest()

        then: "it is an output of the manifest task, which writes it again"
        result.task(":mnDevManifest").outcome == TaskOutcome.SUCCESS
        file("build/micronaut-dev/sources-java.argfile").exists()

        when: "the jar moves, its content the same"
        file("libs/two").mkdirs()
        assert file("libs/one/helper.jar").renameTo(file("libs/two/helper.jar"))
        result = buildManifest()

        then:
        result.task(":mnDevManifest").outcome == TaskOutcome.SUCCESS
        def runtime = canonical(file("build/micronaut-dev/runtime.argfile").readLines())
        runtime.contains(file("libs/two/helper.jar").canonicalPath)
        !runtime.any { it.contains("libs" + File.separator + "one") }
    }

    def "a project of an included build is not taken for the project of this build at the same path"() {
        given:
        settingsFile << """
            rootProject.name = 'hello-world'
            include 'lib'
            includeBuild 'other'
        """
        buildFile << """
            plugins {
                id "io.micronaut.application"
            }
            micronaut {
                version "$micronautVersion"
                runtime "netty"
            }
            $repositoriesBlock
            dependencies {
                implementation("com.example:lib")
            }
            application { mainClass = "example.Application" }
        """
        writeApplication("java", "src/main/java/example/Application.java", """
            package example;
            public class Application {
                public static void main(String[] args) { }
            }
        """)
        file("lib").mkdirs()
        file("lib/build.gradle") << """
            plugins {
                id "java-library"
            }
        """
        writeApplication("java", "lib/src/main/java/local/Local.java", "package local; public class Local { }")
        file("other/lib").mkdirs()
        file("other/settings.gradle") << """
            rootProject.name = 'other'
            include 'lib'
        """
        file("other/lib/build.gradle") << """
            plugins {
                id "java-library"
            }
            group = "com.example"
        """
        writeApplication("java", "other/lib/src/main/java/included/Included.java", "package included; public class Included { }")

        when:
        def result = buildManifest()

        then:
        result.task(":mnDevManifest").outcome == TaskOutcome.SUCCESS
        def sources = manifest()."micronaut.dev.sources.java"
        !sources.contains("lib" + File.separator + "src")
        sources.endsWith("src" + File.separator + "main" + File.separator + "java")
    }

    def "the launcher is the agent, not a jar of the application named alike"() {
        given:
        settingsFile << "rootProject.name = 'hello-world'"
        buildFile << """
            plugins {
                id "io.micronaut.application"
            }
            micronaut {
                version "$micronautVersion"
                runtime "netty"
            }
            $repositoriesBlock
            dependencies {
                implementation(files("libs/micronaut-dev-tools.jar"))
            }
            configurations.mnDevRuntime.resolutionStrategy.eachDependency {
                if (requested.group == "io.micronaut" && requested.name.startsWith("micronaut-dev")) {
                    useVersion("5.3.0")
                }
            }
            application { mainClass = "example.Application" }
            tasks.register("printAgent") {
                def mnDev = tasks.named("mnDev", JavaExec)
                doLast {
                    println "AGENTS=" + mnDev.get().allJvmArgs.findAll { it.startsWith("-javaagent:") }.collect { new File(it.substring(11)).name }
                }
            }
        """
        writeApplication("java", "src/main/java/example/Application.java", """
            package example;
            public class Application {
                public static void main(String[] args) { }
            }
        """)
        writeJar("libs/micronaut-dev-tools.jar")

        when:
        def result = build("printAgent")

        then:
        result.output.contains("AGENTS=[micronaut-dev-5.3.0.jar]")
    }

    def "the manifest describes a Kotlin project with KSP and the compilers join mnDevCompiler"() {
        given:
        settingsFile << "rootProject.name = 'hello-kotlin'"
        buildFile << """
            plugins {
                id("org.jetbrains.kotlin.jvm") version "$EMBEDDED_KOTLIN_VERSION"
                id("com.google.devtools.ksp") version "$ksp2Version"
                id("org.jetbrains.kotlin.plugin.allopen") version "$EMBEDDED_KOTLIN_VERSION"
                id "io.micronaut.application"
            }
            group = "example"
            micronaut {
                version "$micronautVersion"
                runtime "netty"
            }
            $repositoriesBlock
            kotlin {
                compilerOptions {
                    optIn.add("kotlin.ExperimentalStdlibApi")
                    languageVersion = org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_2_3
                    apiVersion = org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_2_3
                }
            }
            application { mainClass = "example.Application" }
            tasks.named("compileKotlin") {
                compilerOptions.moduleName.set("hello-module")
            }
        """
        writeApplication("kotlin", "src/main/kotlin/example/Application.kt", """
            package example
            object Application {
                // an experimental API, which the build opts into
                @JvmStatic fun main(args: Array<String>) { println(10.toHexString()) }
            }
        """)

        when:
        def result = buildManifest("dependencies", "--configuration", "mnDevCompiler")

        then:
        result.task(":mnDevManifest")?.outcome == TaskOutcome.SUCCESS
        def manifest = manifest()
        manifest."micronaut.dev.sources.kotlin".endsWith("src" + File.separator + "main" + File.separator + "kotlin")
        manifest."micronaut.dev.compile.kotlin.output".endsWith("kotlin" + File.separator + "main")
        !manifest.containsKey("micronaut.dev.compile.kotlin.mode")
        manifest."micronaut.dev.compile.kotlin.options" == "@kotlin-options.argfile"
        def options = file("build/micronaut-dev/kotlin-options.argfile").readLines()
        options.contains("-java-parameters")
        options.contains("-opt-in=kotlin.ExperimentalStdlibApi")
        options[options.indexOf("-language-version") + 1] == "2.3"
        options[options.indexOf("-api-version") + 1] == "2.3"
        options.any { it.startsWith("-Xplugin=") && it.contains("allopen") }
        // the module name of the build's compilation, which internal members are mangled with, and the JDK it compiled against
        options[options.indexOf("-module-name") + 1] == "hello-module"
        options.indexOf("-jdk-home") == 0
        new File(options[1], "bin").isDirectory()
        options.contains("plugin:org.jetbrains.kotlin.allopen:annotation=io.micronaut.aop.Around")
        options.containsAll(["-Amicronaut.processing.module=hello-kotlin", "-Amicronaut.processing.incremental=true"])
        file("build/micronaut-dev/processors.argfile").readLines().any { it.contains("micronaut-inject-kotlin") }
        result.output.contains("org.jetbrains.kotlin:kotlin-build-tools-impl:$EMBEDDED_KOTLIN_VERSION")
        result.output.contains("com.google.devtools.ksp:symbol-processing-aa-embeddable:$ksp2Version")
    }

    // a JDK older than the one Micronaut needs, which CI's runners and SDKMAN install beside it, for the build to be told of
    @IgnoreIf({ !MicronautDevFunctionalTest.jdkHome(21) })
    def "each Kotlin compilation is compiled against the JDK of its own task, not the project's toolchain alone"() {
        given: "a project on JDK 25, as Micronaut needs, whose main Kotlin compilation is given JDK 21"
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
            }
            $repositoriesBlock
            java {
                toolchain {
                    languageVersion = JavaLanguageVersion.of(25)
                }
            }
            application { mainClass = "example.Application" }
            tasks.named("compileKotlin") {
                kotlinJavaToolchain.toolchain.use(javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(21) })
            }
            tasks.register("printJdks") {
                def jdk25 = javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(25) }.map { it.metadata.installationPath.asFile.absolutePath }
                def jdk21 = javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(21) }.map { it.metadata.installationPath.asFile.absolutePath }
                doLast {
                    println "JDK25=\${jdk25.get()}"
                    println "JDK21=\${jdk21.get()}"
                }
            }
        """
        writeApplication("kotlin", "src/main/kotlin/example/Application.kt", """
            package example
            object Application {
                @JvmStatic fun main(args: Array<String>) { }
            }
        """)
        writeApplication("kotlin", "src/test/kotlin/example/ApplicationTest.kt", """
            package example
            class ApplicationTest
        """)
        // JDK 25 is the one the build runs on
        String jdks = "-Porg.gradle.java.installations.paths=${jdkHome(21)}"

        when:
        def result = build("mnDevManifest", "mnTestManifest", "printJdks", jdks)
        String jdk25 = result.output.readLines().find { it.startsWith("JDK25=") }.substring("JDK25=".length())
        String jdk21 = result.output.readLines().find { it.startsWith("JDK21=") }.substring("JDK21=".length())
        def mainOptions = file("build/micronaut-dev/kotlin-options.argfile").readLines()
        def testMainOptions = file("build/micronaut-dev/test/kotlin-options.argfile").readLines()
        def testOptions = file("build/micronaut-dev/test/test-kotlin-options.argfile").readLines()

        then: "the main compilation against its task's JDK 21, in both manifests, and the tests' against the project's JDK 25"
        jdk25 != jdk21
        mainOptions[mainOptions.indexOf("-jdk-home") + 1] == jdk21
        testMainOptions[testMainOptions.indexOf("-jdk-home") + 1] == jdk21
        testOptions[testOptions.indexOf("-jdk-home") + 1] == jdk25
    }

    @IgnoreIf({ os.windows })
    def "a Kotlin compilation given another installation of the project's Java version is compiled against that installation"() {
        given: "a second installation of the JDK the build runs on, at a path of its own, given to the main Kotlin compilation alone"
        settingsFile << "rootProject.name = 'hello-kotlin'"
        File installation = file("other-jdk")
        installation.mkdirs()
        new File(System.getProperty("java.home")).listFiles().each { entry ->
            java.nio.file.Files.createSymbolicLink(new File(installation, entry.name).toPath(), entry.toPath())
        }
        buildFile << """
            plugins {
                id("org.jetbrains.kotlin.jvm") version "$EMBEDDED_KOTLIN_VERSION"
                id "io.micronaut.application"
            }
            micronaut {
                version "$micronautVersion"
                runtime "netty"
                testRuntime "junit5"
            }
            $repositoriesBlock
            application { mainClass = "example.Application" }
            tasks.named("compileKotlin") {
                kotlinJavaToolchain.jdk.use(file("other-jdk"), JavaVersion.current())
            }
        """
        writeApplication("kotlin", "src/main/kotlin/example/Application.kt", """
            package example
            object Application {
                @JvmStatic fun main(args: Array<String>) { }
            }
        """)
        writeApplication("kotlin", "src/test/kotlin/example/ApplicationTest.kt", """
            package example
            class ApplicationTest
        """)

        when:
        build("mnDevManifest", "mnTestManifest")
        def mainOptions = file("build/micronaut-dev/kotlin-options.argfile").readLines()
        def testMainOptions = file("build/micronaut-dev/test/kotlin-options.argfile").readLines()
        def testOptions = file("build/micronaut-dev/test/test-kotlin-options.argfile").readLines()

        then: "the main compilation against that installation, in both manifests, and the tests' against the JDK the build runs on"
        new File(mainOptions[mainOptions.indexOf("-jdk-home") + 1]).canonicalPath == installation.canonicalPath
        new File(testMainOptions[testMainOptions.indexOf("-jdk-home") + 1]).canonicalPath == installation.canonicalPath
        new File(testOptions[testOptions.indexOf("-jdk-home") + 1]).canonicalPath != installation.canonicalPath
    }

    /**
     * The home of an installed JDK of a version: as CI's runners name it in the environment, or as SDKMAN installs it.
     */
    static String jdkHome(int version) {
        for (String variable : ["JAVA_HOME_${version}_X64", "JAVA_HOME_${version}_ARM64", "JAVA_HOME_${version}_AARCH64"]) {
            String home = System.getenv(variable)
            if (home && new File(home, "bin").isDirectory()) {
                return home
            }
        }
        File candidates = new File(System.getProperty("user.home"), ".sdkman/candidates/java")
        File found = candidates.listFiles()?.sort { it.name }?.find { it.name.startsWith("${version}.") && new File(it, "bin/java").exists() }
        found?.absolutePath
    }

    def "a project on a Kotlin older than the launcher compiles with has its Kotlin compiled by Gradle"() {
        given:
        settingsFile << "rootProject.name = 'hello-kotlin'"
        buildFile << """
            plugins {
                id("org.jetbrains.kotlin.jvm") version "$PRE_EMBEDDED_KOTLIN_VERSION"
                id "io.micronaut.application"
            }
            micronaut {
                version "$micronautVersion"
                runtime "netty"
            }
            $repositoriesBlock
            application { mainClass = "example.Application" }
        """
        writeApplication("kotlin", "src/main/kotlin/example/Application.kt", """
            package example
            object Application {
                @JvmStatic fun main(args: Array<String>) { }
            }
        """)

        when:
        def result = buildManifest("dependencies", "--configuration", "mnDevCompiler")

        then:
        result.task(":mnDevManifest")?.outcome == TaskOutcome.SUCCESS
        manifest()."micronaut.dev.compile.kotlin.mode" == "build-tool"
        !result.output.contains("kotlin-build-tools-impl")
    }

    def "a KAPT project has its Kotlin compiled by Gradle"() {
        given:
        settingsFile << "rootProject.name = 'hello-kapt'"
        buildFile << """
            plugins {
                id("org.jetbrains.kotlin.jvm") version "$kotlin2Version"
                id("org.jetbrains.kotlin.kapt") version "$kotlin2Version"
                id "io.micronaut.application"
            }
            micronaut {
                version "$micronautVersion"
                runtime "netty"
            }
            $repositoriesBlock
            application { mainClass = "example.Application" }
        """
        writeApplication("kotlin", "src/main/kotlin/example/Application.kt", """
            package example
            object Application {
                @JvmStatic fun main(args: Array<String>) { }
            }
        """)

        when:
        def result = buildManifest()

        then:
        result.task(":mnDevManifest").outcome == TaskOutcome.SUCCESS
        manifest()."micronaut.dev.compile.kotlin.mode" == "build-tool"
    }

    private def buildManifest(String... args) {
        def result = build("mnDevManifest", *args)
        if (result.task(":mnDevManifest")?.outcome != org.gradle.testkit.runner.TaskOutcome.SUCCESS) {
            println "MANIFEST TASK MISSING; tasks=" + result.tasks*.path + "\n" + result.output
        }
        result
    }

    private void writeApplication(String language, String path, String source) {
        File file = file(path)
        file.parentFile.mkdirs()
        file << source.stripIndent()
    }

    private static List<String> canonical(List<String> paths) {
        paths.collect { new File(it).canonicalPath }
    }

    private void writeJar(String path) {
        File jar = file(path)
        jar.parentFile.mkdirs()
        new java.util.zip.ZipOutputStream(new FileOutputStream(jar)).withCloseable { zip ->
            zip.putNextEntry(new java.util.zip.ZipEntry("META-INF/MANIFEST.MF"))
            zip.write("Manifest-Version: 1.0\n".bytes)
            zip.closeEntry()
        }
    }

    private Properties manifest() {
        Properties properties = new Properties()
        file("build/micronaut-dev/dev.properties").withInputStream { properties.load(it) }
        properties
    }
}

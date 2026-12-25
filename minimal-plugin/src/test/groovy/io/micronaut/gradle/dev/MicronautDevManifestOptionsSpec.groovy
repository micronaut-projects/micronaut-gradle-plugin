package io.micronaut.gradle.dev

import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.provider.Property
import org.gradle.testfixtures.ProjectBuilder
import spock.lang.Specification
import spock.lang.TempDir

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

class MicronautDevManifestOptionsSpec extends Specification {

    @TempDir
    Path directory

    void "options without a line break are written one per line"() {
        given:
        Map<String, String> entries = [:]

        when:
        putJavaCompilation(entries, ["-parameters", "--module-path", "/modules", "-Xlint:unchecked,deprecation"])

        then:
        entries["micronaut.dev.compile.java.options"] == "@java-options.argfile"
        Files.readAllLines(directory.resolve("java-options.argfile"), StandardCharsets.UTF_8) == ["-parameters", "--module-path", "/modules", "-Xlint:unchecked,deprecation"]
    }

    void "an option or an operand holding a line break fails the manifest, without naming it, rather than write an options file the launcher misreads"() {
        given:
        Map<String, String> entries = [:]

        when:
        putJavaCompilation(entries, options)

        then:
        GradleException e = thrown()
        e.message.contains("java compiler option holds a line break")
        !e.message.contains("secret")
        !Files.exists(directory.resolve("java-options.argfile"))

        where:
        options << [
            ["-parameters", "-Akey=first\nsecret"],
            ["-J--module-path", "-Jpath\nsecret", "-J-Dkey=value"],
            ["--module-path", "-modules\nsecret", "-parameters"],
            ["-encoding", "UTF-8", "-Akey=first\r\nsecret"]
        ]
    }

    private void putJavaCompilation(Map<String, String> entries, List<String> options) {
        Project project = ProjectBuilder.builder().build()
        File sources = Files.createDirectories(directory.resolve("src")).toFile()
        Property<String> output = project.objects.property(String).value(directory.resolve("classes").toString())
        MicronautDevManifest.putCompilation(entries, directory, MicronautDevManifest.PREFIX, "", "java", [sources] as Set, output, null, options)
    }
}

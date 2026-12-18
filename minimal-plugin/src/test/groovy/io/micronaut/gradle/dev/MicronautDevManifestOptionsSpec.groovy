package io.micronaut.gradle.dev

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

    void "an option holding a line break is left out of the options file rather than read back as two options"() {
        given:
        Project project = ProjectBuilder.builder().build()
        File sources = Files.createDirectories(directory.resolve("src")).toFile()
        Property<String> output = project.objects.property(String).value(directory.resolve("classes").toString())
        Map<String, String> entries = [:]
        List<String> options = ["-parameters", "-J-Dmultiline=first\nsecond", "-J-Dcarriage=first\r\nsecond", "-J-Dsingle=value"]

        when:
        MicronautDevManifest.putCompilation(entries, directory, MicronautDevManifest.PREFIX, "", "java", [sources] as Set, output, null, options)

        then:
        entries["micronaut.dev.compile.java.options"] == "@java-options.argfile"
        Files.readAllLines(directory.resolve("java-options.argfile"), StandardCharsets.UTF_8) == ["-parameters", "-J-Dsingle=value"]
    }

    void "no options file is written when every option holds a line break"() {
        given:
        Project project = ProjectBuilder.builder().build()
        File sources = Files.createDirectories(directory.resolve("src")).toFile()
        Property<String> output = project.objects.property(String).value(directory.resolve("classes").toString())
        Map<String, String> entries = [:]

        when:
        MicronautDevManifest.putCompilation(entries, directory, MicronautDevManifest.PREFIX, "", "java", [sources] as Set, output, null, ["-J-Dmultiline=first\nsecond"])

        then:
        !entries.containsKey("micronaut.dev.compile.java.options")
        !Files.exists(directory.resolve("java-options.argfile"))
    }

    void "a warning names a left-out option without its value"() {
        expect:
        MicronautDevManifest.optionName(option) == name

        where:
        option                                  | name
        "-J-Dkey=-----BEGIN KEY-----\nsecret"   | "-J-Dkey"
        "-Aprocessor.secret\nsecond line"       | "-Aprocessor.secret"
        "-J-Dcarriage\r\nsecond=value"          | "-J-Dcarriage"
    }
}

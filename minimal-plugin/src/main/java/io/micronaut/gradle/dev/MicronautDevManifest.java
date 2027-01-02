/*
 * Copyright 2017-2026 original authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.micronaut.gradle.dev;

import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.Classpath;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.Optional;
import org.gradle.api.tasks.OutputFile;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.TaskAction;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

/**
 * Writes the manifest {@code io.micronaut.dev.MicronautDevMain} reads: the classpaths, the roots,
 * the compiler options, and the settings of the {@code micronaut.dev} extension, as a properties file
 * beside argument files holding the long classpaths. Everything is a provider, so the task is
 * configuration-cache safe and runs nothing to describe the project.
 *
 * @since 5.2.0
 */
public abstract class MicronautDevManifest extends DefaultTask {

    /**
     * The name of the manifest file.
     */
    public static final String MANIFEST_FILE_NAME = "dev.properties";

    static final String PREFIX = "micronaut.dev.";

    /**
     * The manifest entry, and the Gradle property, of whether the application listens on {@code localhost} by default.
     */
    static final String BIND_LOOPBACK = PREFIX + "bind-loopback";

    /**
     * The argument files a path list goes to when one of its paths holds a comma or the path separator: declared as
     * outputs whether written or not.
     */
    static final List<String> PATH_LISTS = List.of("reloadable", "sources-java", "sources-kotlin", "sources-groovy",
        "resources-config", "resources-views", "resources-static", "resources-i18n", "sibling-sources");

    /**
     * @return the application's main class
     */
    @Input
    public abstract Property<String> getMainClass();

    /**
     * @return the project directory, the working directory of the launcher
     */
    @Input
    public abstract Property<String> getProjectDirectory();

    /**
     * @return the reload strategy
     */
    @Input
    public abstract Property<String> getStrategy();

    /**
     * @return the compile mode
     */
    @Input
    public abstract Property<String> getCompileMode();

    /**
     * @return the compile mode of Kotlin sources, when it differs
     */
    @Input
    @Optional
    public abstract Property<String> getKotlinCompileMode();

    /**
     * @return whether compilation is incremental
     */
    @Input
    public abstract Property<Boolean> getIncremental();

    /**
     * @return the types retained across a restart
     */
    @Input
    public abstract ListProperty<String> getRetain();

    /**
     * @return the LiveReload port
     */
    @Input
    public abstract Property<Integer> getLiveReloadPort();

    /**
     * @return whether the LiveReload script is injected
     */
    @Input
    public abstract Property<Boolean> getLiveReloadInjectScript();

    /**
     * Whether the launcher binds the application's HTTP server to {@code localhost} by default, written as
     * {@code micronaut.dev.bind-loopback}: the launcher applies it as the property source of the lowest precedence, so
     * that a {@code micronaut.server.host} of the application wins. Absent for test mode, whose tests start their own
     * servers.
     *
     * @return the flag
     * @since 5.2.0
     */
    @Input
    @Optional
    public abstract Property<Boolean> getBindLoopback();

    /**
     * The directory the launcher snapshots each generation of the reloadable tier into, written as
     * {@code micronaut.dev.generations}: {@code build/micronaut-dev/generations} for development mode and
     * {@code build/micronaut-dev/test/generations} for test mode, so that {@code mnDev} and {@code mnTest} of one
     * project, run at once, keep their generations apart wherever the build directory is.
     *
     * @return the absolute path of the directory
     * @since 5.2.0
     */
    @Input
    @Optional
    public abstract Property<String> getGenerations();

    /**
     * @return the runtime classpath: the jars of the parent loader, never the project's own outputs
     */
    @Classpath
    public abstract ConfigurableFileCollection getRuntimeClasspath();

    /**
     * @return the reloadable directories: the project's outputs and those of the projects it depends on, as
     *         paths, since the manifest names them without building them
     */
    @Input
    public abstract ListProperty<String> getReloadableRoots();

    /**
     * @return the compile classpath
     */
    @Classpath
    public abstract ConfigurableFileCollection getCompileClasspath();

    /**
     * @return the annotation and symbol processor path
     */
    @Classpath
    public abstract ConfigurableFileCollection getProcessorPath();

    /**
     * @return the Java source directories
     */
    @InputFiles
    @PathSensitive(PathSensitivity.ABSOLUTE)
    public abstract ConfigurableFileCollection getJavaSources();

    /**
     * @return the Kotlin source directories
     */
    @InputFiles
    @PathSensitive(PathSensitivity.ABSOLUTE)
    public abstract ConfigurableFileCollection getKotlinSources();

    /**
     * @return the Groovy source directories
     */
    @InputFiles
    @PathSensitive(PathSensitivity.ABSOLUTE)
    public abstract ConfigurableFileCollection getGroovySources();

    /**
     * @return the resource source directories, the configuration roots
     */
    @InputFiles
    @PathSensitive(PathSensitivity.ABSOLUTE)
    public abstract ConfigurableFileCollection getResourceSources();

    /**
     * The source directories of the projects depended on, among the sources of each language: what the launcher compiles
     * of them goes to {@link #getSiblingOutput()}, since the jar packages the application's class output as it finds it.
     *
     * @return the directories
     * @since 5.2.0
     */
    @InputFiles
    @PathSensitive(PathSensitivity.ABSOLUTE)
    public abstract ConfigurableFileCollection getSiblingSources();

    /**
     * The directory what the launcher compiles of the projects depended on goes under, as a path:
     * {@code build/micronaut-dev/siblings}, shared by {@code mnDev} and {@code mnTest} as they share the class output.
     * Named in build-tool mode too, since a system property of the launcher's JVM may have it compile a language all the
     * same; it then compiles nothing into it.
     *
     * @return the absolute path of the directory
     * @since 5.2.0
     */
    @Input
    @Optional
    public abstract Property<String> getSiblingOutput();

    /**
     * @return the class output of the Java compilation, as a path: named in the manifest, not built by it
     */
    @Input
    @Optional
    public abstract Property<String> getJavaOutput();

    /**
     * @return the generated sources output of the Java compilation, as a path
     */
    @Input
    @Optional
    public abstract Property<String> getJavaGeneratedSources();

    /**
     * @return the class output of the Kotlin compilation, as a path
     */
    @Input
    @Optional
    public abstract Property<String> getKotlinOutput();

    /**
     * @return the class output of the Groovy compilation, as a path
     */
    @Input
    @Optional
    public abstract Property<String> getGroovyOutput();

    /**
     * @return the javac options, as the build passes them
     */
    @Input
    public abstract ListProperty<String> getJavaOptions();

    /**
     * @return the kotlinc options, as the build passes them
     */
    @Input
    public abstract ListProperty<String> getKotlinOptions();

    /**
     * @return the groovyc options
     */
    @Input
    public abstract ListProperty<String> getGroovyOptions();

    /**
     * @return the file the build tool touches when it finished compiling, in build-tool mode
     */
    @Input
    public abstract Property<String> getBuildToolTrigger();

    /**
     * @return the manifest file
     */
    @OutputFile
    public abstract RegularFileProperty getManifestFile();

    /**
     * @return the argument files written beside the manifest, which it references with {@code @}
     */
    @org.gradle.api.tasks.OutputFiles
    public abstract ConfigurableFileCollection getArgumentFiles();

    /**
     * The paths of the runtime classpath, the compile classpath and the processor path, in order. The argument files
     * name them, while the classpath inputs normalize the locations away: a file of the same content moved elsewhere
     * changes these alone.
     *
     * @return the absolute paths, each classpath ended by an empty entry
     */
    @Input
    public List<String> getClasspathLocations() {
        List<String> locations = new ArrayList<>();
        for (ConfigurableFileCollection classpath : List.of(getRuntimeClasspath(), getCompileClasspath(), getProcessorPath())) {
            for (File file : classpath.getFiles()) {
                locations.add(file.getAbsolutePath());
            }
            locations.add("");
        }
        return locations;
    }

    @TaskAction
    void write() {
        File manifest = getManifestFile().get().getAsFile();
        Path directory = manifest.toPath().getParent();
        try {
            Files.createDirectories(directory);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot create " + directory, e);
        }
        Map<String, String> entries = new LinkedHashMap<>();
        // required in development mode, optional in test mode, whose manifest declares it so
        if (getMainClass().isPresent()) {
            entries.put(PREFIX + "main-class", getMainClass().get());
        }
        entries.put(PREFIX + "project-dir", getProjectDirectory().get());
        entries.put(PREFIX + "strategy", getStrategy().get());
        entries.put(PREFIX + "runtime-classpath", "@" + argfile(directory, "runtime.argfile", getRuntimeClasspath().getFiles()));
        entries.put(PREFIX + "reloadable", pathList(directory, "reloadable", getReloadableRoots().get()));
        entries.put(PREFIX + "compile-classpath", "@" + argfile(directory, "compile.argfile", getCompileClasspath().getFiles()));
        entries.put(PREFIX + "processor-path", "@" + argfile(directory, "processors.argfile", getProcessorPath().getFiles()));
        putSources(entries, directory, "java", getJavaSources().getFiles());
        putSources(entries, directory, "kotlin", getKotlinSources().getFiles());
        putSources(entries, directory, "groovy", getGroovySources().getFiles());
        Set<File> resources = existing(getResourceSources().getFiles());
        if (!resources.isEmpty()) {
            entries.put(PREFIX + "resources.config", pathList(directory, "resources-config", resources));
            // the conventional directories under the resources: typed so that a change there restarts nothing
            putResourceKind(entries, directory, "views", resources, "views");
            putResourceKind(entries, directory, "static", resources, "static", "public");
            putResourceKind(entries, directory, "i18n", resources, "i18n");
        }
        entries.put(PREFIX + "compile.mode", getCompileMode().get());
        entries.put(PREFIX + "compile.incremental", String.valueOf(getIncremental().get()));
        if (getKotlinCompileMode().isPresent()) {
            entries.put(PREFIX + "compile.kotlin.mode", getKotlinCompileMode().get());
        }
        putCompilation(entries, directory, "java", getJavaSources().getFiles(), getJavaOutput(), getJavaGeneratedSources(), getJavaOptions().get());
        putCompilation(entries, directory, "kotlin", getKotlinSources().getFiles(), getKotlinOutput(), null, getKotlinOptions().get());
        putCompilation(entries, directory, "groovy", getGroovySources().getFiles(), getGroovyOutput(), null, getGroovyOptions().get());
        Set<File> siblingSources = existing(getSiblingSources().getFiles());
        // named whatever the modes: the launcher's own system properties may override them
        if (!siblingSources.isEmpty() && getSiblingOutput().isPresent()) {
            entries.put(PREFIX + "compile.sibling-sources", pathList(directory, "sibling-sources", siblingSources));
            entries.put(PREFIX + "compile.sibling-output", getSiblingOutput().get());
        }
        entries.put(PREFIX + "build-tool", "gradle");
        entries.put(PREFIX + "build-tool.trigger", getBuildToolTrigger().get());
        List<String> retain = getRetain().get();
        if (!retain.isEmpty()) {
            entries.put(PREFIX + "retain", String.join(",", retain));
        }
        entries.put(PREFIX + "livereload.port", String.valueOf(getLiveReloadPort().get()));
        entries.put(PREFIX + "livereload.inject-script", String.valueOf(getLiveReloadInjectScript().get()));
        if (getGenerations().isPresent()) {
            entries.put(PREFIX + "generations", getGenerations().get());
        }
        if (getBindLoopback().isPresent()) {
            entries.put(BIND_LOOPBACK, String.valueOf(getBindLoopback().get()));
        }
        putEntries(entries, directory);
        Properties properties = new Properties();
        properties.putAll(entries);
        try (OutputStream out = Files.newOutputStream(manifest.toPath())) {
            properties.store(out, "Written by the Micronaut Gradle plugin for io.micronaut.dev.MicronautDevMain");
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot write " + manifest, e);
        }
    }

    /**
     * Adds the entries of a subclass, such as those of test mode, before the manifest is written.
     *
     * @param entries the entries
     * @param directory the manifest directory, where argument files go
     */
    void putEntries(Map<String, String> entries, Path directory) {
    }

    /**
     * The source directories of a language under a prefix, {@code micronaut.dev.} or {@code micronaut.dev.test.}, any
     * argument file named with another, so that the two of a language keep one file each.
     */
    static void putSources(Map<String, String> entries, Path directory, String prefix, String argfilePrefix, String language, Set<File> directories) {
        Set<File> existing = existing(directories);
        if (!existing.isEmpty()) {
            entries.put(prefix + "sources." + language, pathList(directory, argfilePrefix + "sources-" + language, existing));
        }
    }

    private static void putSources(Map<String, String> entries, Path directory, String language, Set<File> directories) {
        putSources(entries, directory, PREFIX, "", language, directories);
    }

    private static void putResourceKind(Map<String, String> entries, Path directory, String kind, Set<File> resources, String... names) {
        Set<File> found = new LinkedHashSet<>();
        for (File resourceDir : resources) {
            for (String name : names) {
                File candidate = new File(resourceDir, name);
                if (candidate.isDirectory()) {
                    found.add(candidate);
                }
            }
        }
        if (!found.isEmpty()) {
            entries.put(PREFIX + "resources." + kind, pathList(directory, "resources-" + kind, found));
        }
    }

    private static void putCompilation(Map<String, String> entries, Path directory, String language, Set<File> sources, Property<String> output, Property<String> generatedSources, List<String> options) {
        putCompilation(entries, directory, PREFIX, "", language, sources, output, generatedSources, options);
    }

    /**
     * The entries of one compilation under a prefix, {@code micronaut.dev.} or {@code micronaut.dev.test.}, with its
     * options in an argument file whose name starts with another, so that the two compilations of a language keep
     * one file each.
     */
    static void putCompilation(Map<String, String> entries, Path directory, String prefix, String argfilePrefix, String language, Set<File> sources, Property<String> output, Property<String> generatedSources, List<String> options) {
        if (existing(sources).isEmpty() || !output.isPresent()) {
            return;
        }
        entries.put(prefix + "compile." + language + ".output", output.get());
        if (generatedSources != null && generatedSources.isPresent()) {
            entries.put(prefix + "compile." + language + ".generated-sources", generatedSources.get());
        }
        checkRepresentable(language, options);
        if (!options.isEmpty()) {
            // one option per line: a comma inside an option, as in -Xlint:unchecked,deprecation, survives
            entries.put(prefix + "compile." + language + ".options", "@" + argfile(directory, argfilePrefix + language + "-options.argfile", options));
        }
    }

    /**
     * Fails unless an argument file can hold every option, rather than write one the launcher misreads: it reads one option
     * per line, so an option or an operand holding a line break would reach the compiler split in two, and leaving it
     * out could leave an option without its operand. The failure names no option: a value such as a credential stays out
     * of the build's log.
     */
    static void checkRepresentable(String language, List<String> options) {
        for (String option : options) {
            if (holdsLineBreak(option)) {
                throw new GradleException("A " + language + " compiler option holds a line break, which the options file of development mode cannot represent: give the compilation its options without one");
            }
        }
    }

    static boolean holdsLineBreak(String option) {
        return option.indexOf('\n') >= 0 || option.indexOf('\r') >= 0;
    }

    static Set<File> existing(Set<File> directories) {
        Set<File> existing = new LinkedHashSet<>();
        for (File directory : directories) {
            if (directory.isDirectory()) {
                existing.add(directory);
            }
        }
        return existing;
    }

    static String pathList(Path directory, String name, Set<File> files) {
        List<String> paths = new ArrayList<>(files.size());
        for (File file : files) {
            paths.add(file.getAbsolutePath());
        }
        return pathList(directory, name, paths);
    }

    /**
     * A list of paths as the launcher reads it: inline, joined by the path separator, unless a path holds a comma or the
     * path separator, at which the launcher splits an inline list, as in a checkout under {@code /work/apps,local}; then
     * an argument file beside the manifest, one path per line.
     */
    private static String pathList(Path directory, String name, List<String> paths) {
        for (String path : paths) {
            if (path.indexOf(',') >= 0 || path.contains(File.pathSeparator)) {
                return "@" + argfile(directory, name + ".argfile", paths);
            }
        }
        return String.join(File.pathSeparator, paths);
    }

    static String argfile(Path directory, String name, Set<File> files) {
        List<String> lines = new ArrayList<>(files.size());
        for (File file : files) {
            lines.add(file.getAbsolutePath());
        }
        return argfile(directory, name, lines);
    }

    private static String argfile(Path directory, String name, List<String> lines) {
        Path argfile = directory.resolve(name);
        try {
            Files.write(argfile, lines, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot write " + argfile, e);
        }
        return name;
    }
}

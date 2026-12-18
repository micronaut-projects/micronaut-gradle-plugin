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

import io.micronaut.gradle.MicronautKotlinSupport;
import io.micronaut.gradle.PluginsHelper;
import org.gradle.api.JavaVersion;
import org.gradle.api.Project;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.artifacts.ModuleVersionIdentifier;
import org.gradle.api.artifacts.result.ResolvedComponentResult;
import org.gradle.api.artifacts.result.ResolvedDependencyResult;
import org.gradle.api.plugins.JavaPluginExtension;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.SourceSet;
import org.gradle.api.tasks.TaskProvider;
import org.gradle.jvm.toolchain.JavaLanguageVersion;
import org.gradle.jvm.toolchain.JavaLauncher;
import org.gradle.jvm.toolchain.JavaToolchainService;
import com.google.devtools.ksp.gradle.KspExtension;
import org.jetbrains.kotlin.allopen.gradle.AllOpenExtension;
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension;
import org.jetbrains.kotlin.gradle.plugin.KotlinPluginWrapperKt;
import org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Optional;
import java.util.List;

/**
 * Development mode for a Kotlin project: the Kotlin Build Tools implementation at the project's
 * Kotlin version, and KSP's implementation at the project's KSP version, on the
 * {@code mnDevCompiler} configuration; the Kotlin roots, outputs and options in the manifest; and
 * build-tool compilation for a KAPT project, which cannot be compiled embedded.
 *
 */
final class MicronautDevKotlinSupport {

    private static final Logger LOGGER = LoggerFactory.getLogger(MicronautDevKotlinSupport.class);
    private static final String KOTLIN_GROUP = "org.jetbrains.kotlin";
    private static final List<String> COMPILER_MODULE_PREFIXES = List.of("kotlin-build-tools", "kotlin-compiler", "kotlin-daemon", "kotlin-script");
    private static final List<String> LAUNCH_CONFIGURATIONS = List.of(MicronautDevSupport.DEV_RUNTIME_CONFIGURATION, MicronautDevSupport.TEST_RUNTIME_CONFIGURATION);
    private static final String KSP_GROUP = "com.google.devtools.ksp";
    private static final String KSP_PLUGIN = "com.google.devtools.ksp";
    private static final String KOTLIN_COMPILER_ARTIFACT = "io.micronaut:micronaut-inject-kotlin";
    private static final String KSP_PROCESSORS_CONFIGURATION = "mnDevKspProcessors";
    private static final String KSP_TEST_PROCESSORS_CONFIGURATION = "mnTestKspProcessors";

    private MicronautDevKotlinSupport() {
    }

    /**
     * The Kotlin version the embedded compilation needs: the one where the Build Tools API the launcher
     * uses, {@code BaseCompilationOperation}, appeared.
     */
    static final String MINIMUM_EMBEDDED_KOTLIN = "2.4.0";

    static void configure(Project project, MicronautDevExtension dev, TaskProvider<MicronautDevManifest> manifest, TaskProvider<MicronautTestManifest> testManifest, Configuration compilers) {
        project.getPluginManager().withPlugin("org.jetbrains.kotlin.jvm", unused -> {
            if (!isKotlinPluginPresent()) {
                return;
            }
            configureKotlin(project, dev, manifest, testManifest, compilers);
        });
    }

    private static boolean isKotlinPluginPresent() {
        try {
            //noinspection ConstantConditions
            return KotlinJvmCompile.class != null;
        } catch (Throwable e) {
            return false;
        }
    }

    private static void configureKotlin(Project project, MicronautDevExtension dev, TaskProvider<MicronautDevManifest> manifest, TaskProvider<MicronautTestManifest> testManifest, Configuration compilers) {
        String kotlinVersion = KotlinPluginWrapperKt.getKotlinPluginVersion(project);
        boolean embedded = isAtLeast(kotlinVersion, MINIMUM_EMBEDDED_KOTLIN);
        if (embedded) {
            compilers.getDependencies().add(project.getDependencies().create(KOTLIN_GROUP + ":kotlin-build-tools-impl:" + kotlinVersion));
            pinCompiler(project, kotlinVersion);
        } else {
            LOGGER.info("Kotlin {} is older than {}, which the embedded compilation needs: Kotlin sources are compiled by Gradle in development mode", kotlinVersion, MINIMUM_EMBEDDED_KOTLIN);
            manifest.configure(task -> task.getKotlinCompileMode().set("build-tool"));
            testManifest.configure(task -> task.getKotlinCompileMode().set("build-tool"));
        }
        project.getPluginManager().withPlugin(KSP_PLUGIN, ksp -> {
            // ksp itself cannot be resolved: a resolvable view of it holds the processors and tells the KSP version
            Configuration kspProcessors = project.getConfigurations().create(KSP_PROCESSORS_CONFIGURATION, conf -> {
                conf.setCanBeConsumed(false);
                conf.setCanBeResolved(true);
                conf.setDescription("The symbol processors of the ksp configuration, for development mode");
                conf.extendsFrom(project.getConfigurations().getByName("ksp"));
            });
            if (embedded) {
                // the embedded KSP exists for the KSP of Kotlin 2 only: an older one compiles through Gradle anyway
                Provider<String> kspVersion = project.provider(() -> kspPluginVersion().orElse(null))
                    .orElse(kspProcessors.getIncoming().getResolutionResult().getRootComponent().map(MicronautDevKotlinSupport::kspVersionOf));
                compilers.getDependencies().addLater(kspVersion.map(version -> project.getDependencies().create(KSP_GROUP + ":symbol-processing-aa-embeddable:" + version)));
                // in the launcher's own loader, the parent of the symbol processors': the writers they use reach package-private
                // members of micronaut-inject, which a class of a child loader cannot
                compilers.getDependencies().add(project.getDependencies().create(KOTLIN_COMPILER_ARTIFACT));
            }
            manifest.configure(task -> task.getProcessorPath().from(kspProcessors));
            testManifest.configure(task -> task.getProcessorPath().from(kspProcessors));
            // the symbol processors of the tests, from kspTest, which is resolvable through a view as ksp is
            Configuration kspTestProcessors = project.getConfigurations().create(KSP_TEST_PROCESSORS_CONFIGURATION, conf -> {
                conf.setCanBeConsumed(false);
                conf.setCanBeResolved(true);
                conf.setDescription("The symbol processors of the kspTest configuration, for test mode");
                conf.extendsFrom(project.getConfigurations().getByName("kspTest"));
            });
            testManifest.configure(task -> task.getTestProcessorPath().from(kspTestProcessors));
        });
        project.getPluginManager().withPlugin("org.jetbrains.kotlin.kapt", kapt -> {
            LOGGER.info("KAPT cannot run inside the development JVM: Kotlin sources are compiled by Gradle in development mode");
            manifest.configure(task -> task.getKotlinCompileMode().set("build-tool"));
            testManifest.configure(task -> task.getKotlinCompileMode().set("build-tool"));
        });
        SourceSet main = PluginsHelper.findSourceSets(project).getByName(SourceSet.MAIN_SOURCE_SET_NAME);
        KotlinJvmProjectExtension kotlin = project.getExtensions().getByType(KotlinJvmProjectExtension.class);
        // captured while the project is still being configured: a task's configuration runs too late for afterEvaluate
        Provider<List<String>> allOpen = MicronautKotlinSupport.isKotlinAllOpenSupportPresent() ? AllOpenOptions.captured(project) : null;
        manifest.configure(task -> configureMainKotlin(project, dev, task, kotlin, main, allOpen, "developmentRuntimeClasspath"));
        SourceSet test = PluginsHelper.findSourceSets(project).getByName(SourceSet.TEST_SOURCE_SET_NAME);
        testManifest.configure(task -> {
            // the application's projects alone, as for the Java sources: a project only the tests depend on is not recompiled
            configureMainKotlin(project, dev, task, kotlin, main, allOpen, main.getRuntimeClasspathConfigurationName());
            task.getTestKotlinSources().from(MicronautDevSupport.editedDirectories(project, kotlin.getSourceSets().getByName(SourceSet.TEST_SOURCE_SET_NAME).getKotlin().getSrcDirs()));
            TaskProvider<KotlinJvmCompile> compileTestKotlin = project.getTasks().named(test.getCompileTaskName("kotlin"), KotlinJvmCompile.class);
            task.getTestKotlinOutput().set(project.provider(() -> compileTestKotlin.get().getDestinationDirectory().get().getAsFile().getAbsolutePath()));
            // the JDK first: a -jdk-home of the build's own arguments, later, wins, as it does for kotlinc
            task.getTestKotlinOptions().set(jdkHomeOptions(project, compileTestKotlin));
            task.getTestKotlinOptions().addAll(project.provider(() -> kotlincOptions(compileTestKotlin.get())));
            if (allOpen != null) {
                task.getTestKotlinOptions().addAll(allOpen);
            }
            task.getTestKotlinOptions().addAll(dev.getKotlinCompilerArgs());
            // the arguments of the symbol processors, which the launcher passes to KSP as the -A options of the language
            task.getTestKotlinOptions().addAll(project.provider(() -> kspOptions(project)));
        });
    }

    /**
     * The Kotlin sources of the application and the projects it depends on, found in a classpath, and their compilation.
     */
    private static void configureMainKotlin(Project project, MicronautDevExtension dev, MicronautDevManifest task, KotlinJvmProjectExtension kotlin, SourceSet main, Provider<List<String>> allOpen, String classpath) {
        task.getKotlinSources().from(MicronautDevSupport.editedDirectories(project, kotlin.getSourceSets().getByName(SourceSet.MAIN_SOURCE_SET_NAME).getKotlin().getSrcDirs()));
        task.getKotlinSources().from(MicronautDevSupport.dependencySourceDirectories(project, project.getConfigurations().getByName(classpath), "kotlin"));
        task.getSiblingSources().from(MicronautDevSupport.dependencySourceDirectories(project, project.getConfigurations().getByName(classpath), "kotlin"));
        TaskProvider<KotlinJvmCompile> compileKotlin = project.getTasks().named(main.getCompileTaskName("kotlin"), KotlinJvmCompile.class);
        task.getKotlinOutput().set(project.provider(() -> compileKotlin.get().getDestinationDirectory().get().getAsFile().getAbsolutePath()));
        // the JDK first: a -jdk-home of the build's own arguments, later, wins, as it does for kotlinc
        task.getKotlinOptions().set(jdkHomeOptions(project, compileKotlin));
        task.getKotlinOptions().addAll(project.provider(() -> kotlincOptions(compileKotlin.get())));
        if (allOpen != null) {
            task.getKotlinOptions().addAll(allOpen);
        }
        task.getKotlinOptions().addAll(dev.getKotlinCompilerArgs());
        // the arguments of the symbol processors, which the launcher passes to KSP as the -A options of the language
        task.getKotlinOptions().addAll(project.provider(() -> kspOptions(project)));
    }

    /**
     * Keeps the compiler on the launch classpath at the project's Kotlin version: a platform that manages a later one
     * would raise it, and the compiler plugins of the compilation, which the options name, are of the project's version
     * and do not link against another.
     */
    private static void pinCompiler(Project project, String kotlinVersion) {
        project.getConfigurations().matching(conf -> LAUNCH_CONFIGURATIONS.contains(conf.getName())).configureEach(conf ->
            conf.getResolutionStrategy().eachDependency(details -> {
                String name = details.getRequested().getName();
                if (KOTLIN_GROUP.equals(details.getRequested().getGroup()) && COMPILER_MODULE_PREFIXES.stream().anyMatch(name::startsWith)) {
                    details.useVersion(kotlinVersion);
                }
            }));
    }

    /**
     * Whether a version is at least another, by its numeric segments.
     */
    static boolean isAtLeast(String version, String minimum) {
        String[] actual = version.split("[.-]");
        String[] wanted = minimum.split("[.-]");
        for (int i = 0; i < wanted.length; i++) {
            int a = i < actual.length && actual[i].matches("\\d+") ? Integer.parseInt(actual[i]) : 0;
            int w = wanted[i].matches("\\d+") ? Integer.parseInt(wanted[i]) : 0;
            if (a != w) {
                return a > w;
            }
        }
        return true;
    }

    /**
     * The KSP version, from the name of the KSP plugin's own jar on the build classpath:
     * {@code symbol-processing-gradle-plugin-<version>.jar}. Null when the jar is not named so.
     */
    private static Optional<String> kspPluginVersion() {
        try {
            java.security.CodeSource source = KspExtension.class.getProtectionDomain().getCodeSource();
            if (source != null && source.getLocation() != null) {
                String name = new File(source.getLocation().toURI()).getName();
                String prefix = "symbol-processing-gradle-plugin-";
                if (name.startsWith(prefix) && name.endsWith(".jar")) {
                    return Optional.of(name.substring(prefix.length(), name.length() - ".jar".length()));
                }
            }
        } catch (java.net.URISyntaxException | SecurityException e) {
            LOGGER.debug("Cannot locate the KSP plugin jar: {}", e.getMessage());
        }
        return Optional.empty();
    }

    /**
     * The KSP version from what the {@code ksp} configuration resolved, any KSP module of it, when the
     * plugin jar did not say.
     */
    private static String kspVersionOf(ResolvedComponentResult root) {
        java.util.ArrayDeque<ResolvedComponentResult> queue = new java.util.ArrayDeque<>(List.of(root));
        java.util.Set<ResolvedComponentResult> seen = new java.util.HashSet<>();
        while (!queue.isEmpty()) {
            ResolvedComponentResult component = queue.poll();
            if (!seen.add(component)) {
                continue;
            }
            ModuleVersionIdentifier id = component.getModuleVersion();
            if (id != null && KSP_GROUP.equals(id.getGroup())) {
                return id.getVersion();
            }
            for (var dependency : component.getDependencies()) {
                if (dependency instanceof ResolvedDependencyResult resolved) {
                    queue.add(resolved.getSelected());
                }
            }
        }
        throw new IllegalStateException("The ksp configuration resolves no " + KSP_GROUP + " module: the KSP version cannot be determined for development mode");
    }

    /**
     * The kotlinc options as the build passes them: the module name, the JVM target, Java parameter names, the language
     * and API versions, the opt-ins, the free arguments, the compiler plugins of the compilation, the friend paths, and
     * the all-open annotations.
     */
    static List<String> kotlincOptions(KotlinJvmCompile compile) {
        List<String> options = new ArrayList<>();
        var compilerOptions = compile.getCompilerOptions();
        // internal members are mangled with the module name and visible only within the module: the classes the
        // launcher compiles must be of the module Gradle compiled, or a caller of an internal member does not compile
        if (compilerOptions.getModuleName().isPresent()) {
            options.add("-module-name");
            options.add(compilerOptions.getModuleName().get());
        }
        if (compilerOptions.getJvmTarget().isPresent()) {
            options.add("-jvm-target");
            options.add(compilerOptions.getJvmTarget().get().getTarget());
        }
        if (compilerOptions.getJavaParameters().getOrElse(false)) {
            options.add("-java-parameters");
        }
        if (compilerOptions.getLanguageVersion().isPresent()) {
            options.add("-language-version");
            options.add(compilerOptions.getLanguageVersion().get().getVersion());
        }
        if (compilerOptions.getApiVersion().isPresent()) {
            options.add("-api-version");
            options.add(compilerOptions.getApiVersion().get().getVersion());
        }
        for (String optIn : compilerOptions.getOptIn().getOrElse(List.of())) {
            options.add("-opt-in=" + optIn);
        }
        options.addAll(compilerOptions.getFreeCompilerArgs().getOrElse(List.of()));
        for (File plugin : compile.getPluginClasspath().getFiles()) {
            options.add("-Xplugin=" + plugin.getAbsolutePath());
        }
        // the outputs whose internal declarations the compilation sees, main's for the tests: Gradle passes them apart
        // from the free arguments, and kotlinc adds them to the launcher's own
        List<String> friends = new ArrayList<>();
        for (File friend : compile.getFriendPaths().getFiles()) {
            friends.add(friend.getAbsolutePath());
        }
        if (!friends.isEmpty()) {
            options.add("-Xfriend-paths=" + String.join(",", friends));
        }
        return options;
    }

    /**
     * The JDK a Kotlin compile task compiles against, as {@code -jdk-home}: the JDK Gradle's Kotlin compilation and KSP
     * resolve the JDK's classes from, and the launcher's kotlinc and KSP with it. Without it the launcher resolves them
     * from the JDK it runs on.
     *
     * <p>The installation is the one the Kotlin plugin resolved for the task: its own toolchain or JDK, given through
     * {@code kotlinJavaToolchain}, else the project's Java toolchain, else the JVM of the build. Two installations of one
     * Java version, such as a vendor's and another, are told apart so. The plugin keeps that installation internal; when
     * it cannot be read, as with a version of the plugin that names it otherwise, the JDK is told by the task's Java version:
     * the project's toolchain when the versions agree, else the toolchain of the task's version, else the project's.</p>
     */
    private static Provider<List<String>> jdkHomeOptions(Project project, TaskProvider<KotlinJvmCompile> compile) {
        JavaPluginExtension java = project.getExtensions().findByType(JavaPluginExtension.class);
        JavaToolchainService toolchains = project.getExtensions().findByType(JavaToolchainService.class);
        Provider<JavaLauncher> projectLauncher = java == null || toolchains == null ? null : toolchains.launcherFor(java.getToolchain());
        // a callable provider, evaluated when the configuration cache is stored, keeps only the path
        return project.provider(() -> {
            String effective = effectiveJdkHome(compile.get().getKotlinJavaToolchain());
            if (effective != null) {
                return List.of("-jdk-home", effective);
            }
            if (projectLauncher == null) {
                return List.of();
            }
            JavaLauncher launcher = projectLauncher.get();
            JavaVersion taskVersion = compile.get().getKotlinJavaToolchain().getJavaVersion().getOrNull();
            if (taskVersion != null) {
                JavaLanguageVersion version = JavaLanguageVersion.of(taskVersion.getMajorVersion());
                if (!version.equals(launcher.getMetadata().getLanguageVersion())) {
                    try {
                        launcher = toolchains.launcherFor(spec -> spec.getLanguageVersion().set(version)).get();
                    } catch (RuntimeException e) {
                        LOGGER.info("No Java toolchain of version {}, which {} compiles against, is known: development mode compiles it against {}", version, compile.getName(), launcher.getMetadata().getInstallationPath(), e);
                    }
                }
            }
            return List.of("-jdk-home", launcher.getMetadata().getInstallationPath().getAsFile().getAbsolutePath());
        });
    }

    /**
     * The home of the JDK the Kotlin plugin resolved for a compile task, read from its internal {@code buildJvm}, whose
     * getter Kotlin names after the plugin's module, as {@code getBuildJvm$kotlin_gradle_plugin_common}; null when there
     * is no such getter or it does not give a home.
     *
     * @param toolchain the task's {@code kotlinJavaToolchain}
     * @return the absolute path of the JDK, or null
     */
    static String effectiveJdkHome(Object toolchain) {
        try {
            for (Method method : toolchain.getClass().getMethods()) {
                if (method.getParameterCount() == 0 && method.getName().startsWith("getBuildJvm")
                    && Provider.class.isAssignableFrom(method.getReturnType())) {
                    Object jvm = ((Provider<?>) method.invoke(toolchain)).getOrNull();
                    if (jvm == null) {
                        return null;
                    }
                    Object home = jvm.getClass().getMethod("getJavaHome").invoke(jvm);
                    return home instanceof File file ? file.getAbsolutePath() : null;
                }
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            LOGGER.debug("Cannot read the JDK the Kotlin plugin resolved for a compile task: it is told by its Java version", e);
        }
        return null;
    }

    /**
     * The arguments of the symbol processors as the options the launcher passes to KSP.
     */
    private static List<String> kspOptions(Project project) {
        List<String> options = new ArrayList<>();
        if (!project.getPluginManager().hasPlugin(KSP_PLUGIN)) {
            return options;
        }
        project.getExtensions().getByType(KspExtension.class).getArguments().forEach((key, value) -> options.add("-A" + key + "=" + value));
        return options;
    }

    /**
     * The all-open options of the compilation when the all-open plugin is applied: the annotation the
     * Micronaut plugin configures, {@code io.micronaut.aop.Around}. The plugin keeps what a build adds to
     * the extension internal, so any other annotation or preset goes through {@code kotlinCompilerArgs}.
     * The all-open classes are touched by this class alone, so the outer one loads without the plugin present.
     */
    private static final class AllOpenOptions {

        private static final String AROUND = "io.micronaut.aop.Around";

        private AllOpenOptions() {
        }

        /**
         * The options as a provider that reads the extension captured once the build script ran: fit for
         * the configuration cache, since it holds no project.
         */
        static Provider<List<String>> captured(Project project) {
            java.util.concurrent.atomic.AtomicReference<AllOpenExtension> extension = new java.util.concurrent.atomic.AtomicReference<>();
            project.afterEvaluate(evaluated -> extension.set(evaluated.getExtensions().findByType(AllOpenExtension.class)));
            return project.getProviders().provider(() -> extension.get() == null
                ? List.of()
                : List.of("-P", "plugin:org.jetbrains.kotlin.allopen:annotation=" + AROUND));
        }
    }
}

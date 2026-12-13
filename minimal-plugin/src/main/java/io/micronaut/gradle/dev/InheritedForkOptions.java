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

import org.gradle.api.Project;
import org.gradle.api.Task;
import org.gradle.api.provider.Provider;
import org.gradle.api.provider.ProviderFactory;
import org.gradle.api.tasks.TaskContainer;
import org.gradle.process.JavaForkOptions;

import java.io.Serial;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * What {@code mnDev} takes from the {@code run} task, and {@code mnTest} from the {@code test} task: the JVM arguments,
 * the system properties, such as {@code micronaut.environments}, the environment variables the build adds or changes,
 * such as {@code MICRONAUT_ENVIRONMENTS}, and the heap sizes, as the build configured them. The launcher's JVM is the
 * application's, or the tests', so it runs as {@code run} or {@code test} would.
 *
 * <p>What the development task sets itself when it runs wins, whether as a system property, a JVM argument or a heap
 * size, and is not repeated. The JVM argument providers are not taken: the plugins add them, to {@code run} for its own
 * launch, and those development mode needs, such as the connection to the test resources server, to the development
 * tasks themselves. Nor are the program arguments, the working directory and the debug options, which are the
 * launcher's own.</p>
 *
 * <p>A class rather than a record: the configuration cache, which stores it as the value of the development task's
 * provider, restores a class field by field and found no canonical constructor of a record to restore it with.</p>
 */
final class InheritedForkOptions implements Serializable {

    @Serial
    private static final long serialVersionUID = 2L;
    private static final String MIN_HEAP = "-Xms";
    private static final String MAX_HEAP = "-Xmx";
    /**
     * The sizes of the JVM given as a suffix of their option, of which the JVM keeps the last.
     */
    private static final List<String> SIZE_OPTIONS = List.of(MIN_HEAP, MAX_HEAP, "-Xss", "-Xmn");
    /**
     * The {@code -XX} options the JVM adds up rather than keeping the last, each one taken as it is.
     */
    private static final Set<String> REPEATABLE_OPTIONS = Set.of("CompileCommand", "CompileOnly", "DisableIntrinsic",
        "ControlIntrinsic", "OnError", "OnOutOfMemoryError", "StartFlightRecording");
    /**
     * The garbage collectors, of which the JVM refuses to start with more than one selected.
     */
    private static final Set<String> COLLECTORS = Set.of("UseSerialGC", "UseParallelGC", "UseG1GC", "UseZGC",
        "UseShenandoahGC", "UseEpsilonGC");
    /**
     * What selecting a collector sets, whichever collector it selects.
     */
    private static final String COLLECTOR = "-XX:+Use*GC";
    private static final String PATCH_MODULE = "--patch-module";

    /**
     * The options of a path of modules, each spelling with the option it is: the JVM keeps the last path of each.
     */
    private static final Map<String, String> PATH_OPTIONS = Map.of("-p", "--module-path", "--module-path", "--module-path",
        "--upgrade-module-path", "--upgrade-module-path");
    /**
     * The options of the {@code java} launcher whose operand may be the next argument.
     */
    private static final Set<String> OPTIONS_WITH_OPERAND = Set.of("--add-opens", "--add-exports", "--add-reads",
        "--add-modules", "--patch-module", "--limit-modules", "--module-path", "-p", "--upgrade-module-path",
        "--enable-native-access", "--source");

    private final List<String> jvmArgs;
    private final Map<String, String> systemProperties;
    private final Map<String, String> environment;
    private final Map<String, String> buildEnvironment;
    private final String minHeapSize;
    private final String maxHeapSize;

    /**
     * @param jvmArgs the JVM arguments of the task taken from
     * @param systemProperties its system properties, a null value being a property without one
     * @param environment the environment variables it adds or changes
     * @param buildEnvironment the build's values of those variables, which both tasks start from, a null value being
     * one the build does not have
     * @param minHeapSize its minimum heap size, if set
     * @param maxHeapSize its maximum heap size, if set
     */
    InheritedForkOptions(List<String> jvmArgs, Map<String, String> systemProperties, Map<String, String> environment,
                         Map<String, String> buildEnvironment, String minHeapSize, String maxHeapSize) {
        this.jvmArgs = jvmArgs;
        this.systemProperties = systemProperties;
        this.environment = environment;
        this.buildEnvironment = buildEnvironment;
        this.minHeapSize = minHeapSize;
        this.maxHeapSize = maxHeapSize;
    }

    /**
     * @return the JVM arguments of the task taken from
     */
    List<String> jvmArgs() {
        return jvmArgs;
    }

    /**
     * @return its system properties, a null value being a property without one
     */
    Map<String, String> systemProperties() {
        return systemProperties;
    }

    /**
     * @return the environment variables it adds or changes
     */
    Map<String, String> environment() {
        return environment;
    }

    /**
     * @return its minimum heap size, if set
     */
    String minHeapSize() {
        return minHeapSize;
    }

    /**
     * @return its maximum heap size, if set
     */
    String maxHeapSize() {
        return maxHeapSize;
    }

    /**
     * The options of the task a development task takes from, read once the build is configured: when the configuration
     * cache stores the task, or when it runs. What the development task sets itself is compared when it runs.
     *
     * @param project the project
     * @param from the name of the task taken from, {@code run} or {@code test}
     * @return the options, none when there is no task to take from
     */
    static Provider<InheritedForkOptions> from(Project project, String from) {
        TaskContainer tasks = project.getTasks();
        ProviderFactory providers = project.getProviders();
        return project.provider(() -> {
            Task source = tasks.findByName(from);
            if (source instanceof JavaForkOptions sourceOptions) {
                return of(sourceOptions, name -> providers.environmentVariable(name).getOrNull());
            }
            return null;
        });
    }

    /**
     * @param source the options taken from
     * @param buildEnvironment the variables of the build's environment, which both tasks start from
     * @return the options of the source
     */
    static InheritedForkOptions of(JavaForkOptions source, UnaryOperator<String> buildEnvironment) {
        Map<String, String> systemProperties = new LinkedHashMap<>();
        source.getSystemProperties().forEach((key, value) -> systemProperties.put(key, text(value)));
        // what the source added or changed. The build's value of each of its variables is read, an input of the
        // configuration cache: a value the source sets to what the build has is told from one it inherits only by the
        // build's value changing, when the source's must still be taken
        Map<String, String> environment = new LinkedHashMap<>();
        Map<String, String> original = new HashMap<>();
        source.getEnvironment().forEach((key, value) -> {
            String text = text(value);
            if (text != null) {
                String build = buildEnvironment.apply(key);
                if (!text.equals(build)) {
                    environment.put(key, text);
                    original.put(key, build);
                }
            }
        });
        List<String> jvmArgs = source.getJvmArgs() == null ? List.of() : new ArrayList<>(source.getJvmArgs());
        return new InheritedForkOptions(jvmArgs, systemProperties, environment, original,
            source.getMinHeapSize(), source.getMaxHeapSize());
    }

    /**
     * What a development task takes of these options, given what it sets itself now, which wins, whether as a system
     * property, a JVM argument or a heap size.
     *
     * @param target the options of the development task
     * @return the options it takes
     */
    InheritedForkOptions remainder(JavaForkOptions target) {
        List<List<String>> targetUnits = units(target.getJvmArgs() == null ? List.of() : target.getJvmArgs());
        // what the development task sets, as a system property or a JVM argument, whichever way
        Set<String> targetProperties = new HashSet<>(target.getSystemProperties().keySet());
        Set<String> targetKeys = new HashSet<>();
        if (target.getMinHeapSize() != null) {
            targetKeys.add(MIN_HEAP);
        }
        if (target.getMaxHeapSize() != null) {
            targetKeys.add(MAX_HEAP);
        }
        for (List<String> unit : targetUnits) {
            String property = propertyName(unit.get(0));
            if (property != null) {
                targetProperties.add(property);
            }
            targetKeys.addAll(optionKeys(unit));
        }
        // the JVM keeps the last of a collector's options: a collector turned on and then off selects none, and leaves
        // the choice to the collector taken
        if (!selectsCollector(targetUnits)) {
            targetKeys.remove(COLLECTOR);
        }
        List<String> taken = new ArrayList<>();
        for (List<String> unit : units(jvmArgs)) {
            String property = propertyName(unit.get(0));
            boolean set = targetUnits.contains(unit)
                || (property != null && targetProperties.contains(property))
                || optionKeys(unit).stream().anyMatch(targetKeys::contains);
            if (!set) {
                taken.addAll(unit);
            }
        }
        Map<String, String> properties = new LinkedHashMap<>();
        systemProperties.forEach((key, value) -> {
            if (!targetProperties.contains(key)) {
                properties.put(key, value);
            }
        });
        // unless the target changed the variable from the build's value too
        Map<String, String> variables = new LinkedHashMap<>();
        environment.forEach((key, value) -> {
            String current = text(target.getEnvironment().get(key));
            if (!value.equals(current) && Objects.equals(current, buildEnvironment.get(key))) {
                variables.put(key, value);
            }
        });
        return new InheritedForkOptions(taken, properties, variables, buildEnvironment,
            targetKeys.contains(MIN_HEAP) ? null : minHeapSize,
            targetKeys.contains(MAX_HEAP) ? null : maxHeapSize);
    }

    /**
     * Applies the options to the development task, but what it sets itself when it runs.
     *
     * @param target the options of the development task
     */
    void applyTo(JavaForkOptions target) {
        InheritedForkOptions taken = remainder(target);
        target.jvmArgs(taken.jvmArgs);
        taken.systemProperties.forEach(target::systemProperty);
        taken.environment.forEach(target::environment);
        if (taken.minHeapSize != null) {
            target.setMinHeapSize(taken.minHeapSize);
        }
        if (taken.maxHeapSize != null) {
            target.setMaxHeapSize(taken.maxHeapSize);
        }
    }

    /**
     * The JVM arguments, each option with its operand when that is the next argument, such as {@code --add-opens} and
     * the package it opens.
     */
    private static List<List<String>> units(List<String> arguments) {
        List<List<String>> units = new ArrayList<>();
        for (int i = 0; i < arguments.size(); i++) {
            String argument = arguments.get(i);
            if (OPTIONS_WITH_OPERAND.contains(argument) && i + 1 < arguments.size()) {
                units.add(List.of(argument, arguments.get(i + 1)));
                i++;
            } else {
                units.add(List.of(argument));
            }
        }
        return units;
    }

    /**
     * @param unit a JVM argument, with its operand
     * @return what it sets, of which the JVM takes one: the name of a {@code -XX} option, valued or boolean, but those
     * the JVM adds up, and the choice of a collector too if it turns one on, as the JVM starts with one alone; a size
     * such as {@code -Xmx}; the module a {@code --patch-module} patches, which the JVM refuses to patch twice; a path
     * of modules, of which the JVM keeps the last, whichever way it is written, such as {@code -p} and
     * {@code --module-path=}; otherwise none
     */
    private static List<String> optionKeys(List<String> unit) {
        String argument = unit.get(0);
        for (Map.Entry<String, String> path : PATH_OPTIONS.entrySet()) {
            if (argument.equals(path.getKey()) || argument.startsWith(path.getValue() + "=")) {
                return List.of(path.getValue());
            }
        }
        if (argument.equals(PATCH_MODULE) && unit.size() == 2) {
            return List.of(patchedModule(unit.get(1)));
        }
        if (argument.startsWith(PATCH_MODULE + "=")) {
            return List.of(patchedModule(argument.substring(PATCH_MODULE.length() + 1)));
        }
        if (argument.startsWith("-XX:")) {
            String option = argument.substring(4);
            boolean enabled = option.startsWith("+");
            if (enabled || option.startsWith("-")) {
                option = option.substring(1);
            }
            int equals = option.indexOf('=');
            String name = equals < 0 ? option : option.substring(0, equals);
            if (REPEATABLE_OPTIONS.contains(name)) {
                return List.of();
            }
            // a collector turned off selects none, and leaves the choice to the other options
            return enabled && COLLECTORS.contains(name) ? List.of("-XX:" + name, COLLECTOR) : List.of("-XX:" + name);
        }
        for (String size : SIZE_OPTIONS) {
            if (argument.startsWith(size)) {
                return List.of(size);
            }
        }
        return List.of();
    }

    /**
     * @param units JVM arguments, each with its operand
     * @return whether they leave a collector selected, the last of each collector's options being the one the JVM keeps
     */
    private static boolean selectsCollector(List<List<String>> units) {
        Map<String, Boolean> collectors = new HashMap<>();
        for (List<String> unit : units) {
            String argument = unit.get(0);
            if (argument.startsWith("-XX:+") || argument.startsWith("-XX:-")) {
                String name = argument.substring(5);
                if (COLLECTORS.contains(name)) {
                    collectors.put(name, argument.charAt(4) == '+');
                }
            }
        }
        return collectors.containsValue(true);
    }

    private static String patchedModule(String operand) {
        int equals = operand.indexOf('=');
        return PATCH_MODULE + " " + (equals < 0 ? operand : operand.substring(0, equals));
    }

    private static String text(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    /**
     * @param argument a JVM argument
     * @return the name of the system property it sets, if it is {@code -Dname} or {@code -Dname=value}
     */
    private static String propertyName(String argument) {
        if (!argument.startsWith("-D") || argument.length() == 2) {
            return null;
        }
        int equals = argument.indexOf('=');
        return equals < 0 ? argument.substring(2) : argument.substring(2, equals);
    }
}

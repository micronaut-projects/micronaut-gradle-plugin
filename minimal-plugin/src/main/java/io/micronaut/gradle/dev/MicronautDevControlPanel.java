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

import org.gradle.api.Action;
import org.gradle.api.GradleException;
import org.gradle.api.Project;
import org.gradle.api.Task;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.artifacts.Dependency;
import org.gradle.api.artifacts.ExternalDependency;
import org.gradle.api.artifacts.ModuleVersionIdentifier;
import org.gradle.api.artifacts.VersionConstraint;
import org.gradle.api.artifacts.component.ComponentSelector;
import org.gradle.api.artifacts.component.ModuleComponentSelector;
import org.gradle.api.artifacts.component.ProjectComponentIdentifier;
import org.gradle.api.artifacts.dsl.DependencyHandler;
import org.gradle.api.artifacts.result.DependencyResult;
import org.gradle.api.artifacts.result.ResolvedComponentResult;
import org.gradle.api.artifacts.result.ResolvedDependencyResult;
import org.gradle.api.artifacts.result.UnresolvedDependencyResult;
import org.gradle.api.logging.Logger;
import org.gradle.api.logging.Logging;
import org.gradle.api.provider.Provider;

import java.io.File;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Micronaut Control Panel in development mode: the modules {@code mnDev} adds to the development runtime classpath,
 * the panels inferred from the modules the application uses, and the defaults the panel reads with the lowest
 * precedence, so that the application's own configuration and system properties win.
 *
 * <p>The panels mirror Pyronaut's {@code ControlPanelFeature}: a panel is added when the application resolves one of
 * the modules it inspects.</p>
 */
final class MicronautDevControlPanel {

    /**
     * The Gradle property that turns Control Panel on or off, over the {@code micronaut.dev.controlPanel} DSL.
     */
    static final String ENABLED_PROPERTY = "micronaut.dev.control-panel";

    /**
     * The group of every Control Panel module.
     */
    static final String GROUP = "io.micronaut.controlpanel";

    /**
     * The modules added whatever the application uses: the UI, the management panels and the testing panels.
     */
    static final List<String> BASE_MODULES = List.of(
        GROUP + ":micronaut-control-panel-ui",
        GROUP + ":micronaut-control-panel-management",
        GROUP + ":micronaut-control-panel-testing"
    );

    /**
     * The defaults of development mode, read by Control Panel from its {@code micronaut-control-panel.properties}
     * resources as the property source of the lowest precedence. Without Micronaut Security, which is how Control
     * Panel is open in the development environment anyway.
     */
    static final Map<String, String> DEFAULTS;

    /**
     * The defaults of development mode for an application that resolves Micronaut Security: no access setting, so that
     * the application's security decides who opens the panels.
     */
    static final Map<String, String> SECURED_DEFAULTS;

    /**
     * The resource Control Panel reads its defaults from.
     */
    static final String DEFAULTS_RESOURCE = "micronaut-control-panel/micronaut-control-panel.properties";

    /**
     * The module whose presence on the runtime classpath leaves the access to Control Panel to the application.
     */
    static final String SECURITY_MODULE = "io.micronaut.security:micronaut-security";

    /**
     * The Micronaut platform, whose resolved version decides whether development mode adds Control Panel.
     */
    static final String PLATFORM_MODULE = "io.micronaut.platform:micronaut-platform";

    /**
     * The oldest Micronaut platform development mode adds Control Panel for: Control Panel requires Micronaut
     * Platform 5.2.4 or later.
     */
    static final String MINIMUM_PLATFORM_VERSION = "5.2.4";

    private static final Pattern NUMERIC_PREFIX = Pattern.compile("^(\\d+(?:\\.\\d+)*)(.*)$");

    static {
        Map<String, String> secured = new LinkedHashMap<>();
        secured.put("micronaut.control-panel.enabled", "true");
        secured.put("micronaut.control-panel.path", "/control-panel");
        SECURED_DEFAULTS = Collections.unmodifiableMap(secured);
        Map<String, String> defaults = new LinkedHashMap<>(secured);
        defaults.put("micronaut.control-panel.security.access", "ANONYMOUS");
        DEFAULTS = Collections.unmodifiableMap(defaults);
    }

    private static final Logger LOGGER = Logging.getLogger(MicronautDevControlPanel.class);

    private MicronautDevControlPanel() {
    }

    /**
     * The optional panels, each added when the application resolves one of its trigger modules.
     */
    enum Panel {
        DATASOURCE("micronaut-control-panel-datasource", List.of("io.micronaut.sql:micronaut-jdbc")),
        HIBERNATE("micronaut-control-panel-hibernate", List.of("org.hibernate.orm:hibernate-core")),
        KAFKA("micronaut-control-panel-kafka", List.of("io.micronaut.kafka:micronaut-kafka")),
        OBJECT_STORAGE("micronaut-control-panel-object-storage", List.of("io.micronaut.objectstorage:micronaut-object-storage-core")),
        CACHE("micronaut-control-panel-cache", List.of(
            "io.micronaut.cache:micronaut-cache-caffeine",
            "io.micronaut.cache:micronaut-cache-ehcache",
            "io.micronaut.cache:micronaut-cache-hazelcast",
            "io.micronaut.cache:micronaut-cache-infinispan"
        ));

        private final String artifactId;
        private final List<String> triggers;

        Panel(String artifactId, List<String> triggers) {
            this.artifactId = artifactId;
            this.triggers = triggers;
        }

        String moduleKey() {
            return GROUP + ":" + artifactId;
        }

        List<String> triggers() {
            return triggers;
        }

        /**
         * The panels the modules of an application call for.
         *
         * @param moduleKeys the resolved modules, as {@code group:name}
         * @return the panels
         */
        static Set<Panel> detect(Collection<String> moduleKeys) {
            Set<Panel> detected = EnumSet.noneOf(Panel.class);
            for (Panel panel : values()) {
                if (panel.triggers.stream().anyMatch(moduleKeys::contains)) {
                    detected.add(panel);
                }
            }
            return detected;
        }
    }

    /**
     * Whether Control Panel is on: the Gradle property if it is set, else the DSL.
     *
     * @param project the project
     * @param dev the extension
     * @return the flag
     */
    static Provider<Boolean> enabled(Project project, MicronautDevExtension dev) {
        return project.getProviders().gradleProperty(ENABLED_PROPERTY)
            .map(value -> Boolean.parseBoolean(value.trim()))
            .orElse(dev.getControlPanel().getEnabled());
    }

    /**
     * Whether development mode adds Control Panel: when it is on, and the development runtime classpath resolves
     * Micronaut Platform {@value #MINIMUM_PLATFORM_VERSION} or later. Otherwise a single line says why it is left out.
     *
     * @param project the project
     * @param dev the extension
     * @param runtimeClasspath the application's development runtime classpath
     * @return the flag
     */
    static Provider<Boolean> active(Project project, MicronautDevExtension dev, Configuration runtimeClasspath) {
        PlatformCheck check = new PlatformCheck(runtimeClasspath);
        return enabled(project, dev).map(enabled -> Boolean.TRUE.equals(enabled) && check.supported());
    }

    /**
     * The version of the Micronaut platform a configuration resolves.
     *
     * @param configuration the configuration
     * @return the version, if the configuration resolves the platform
     */
    static Optional<String> platformVersion(Configuration configuration) {
        for (ResolvedComponentResult component : configuration.getIncoming().getResolutionResult().getAllComponents()) {
            ModuleVersionIdentifier id = component.getModuleVersion();
            if (id != null && PLATFORM_MODULE.equals(id.getGroup() + ":" + id.getName())) {
                return Optional.of(id.getVersion());
            }
        }
        return Optional.empty();
    }

    /**
     * Whether a version is the same as or later than another: the numeric segments compared as numbers, a missing
     * one counting as zero, and a version with a qualifier, such as {@code 5.2.4-SNAPSHOT}, before the release.
     *
     * @param version the version
     * @param minimum the minimum
     * @return whether the version is at least the minimum
     */
    static boolean isAtLeast(String version, String minimum) {
        Matcher v = NUMERIC_PREFIX.matcher(version.trim());
        Matcher m = NUMERIC_PREFIX.matcher(minimum.trim());
        if (!v.matches() || !m.matches()) {
            return false;
        }
        String[] vs = v.group(1).split("\\.");
        String[] ms = m.group(1).split("\\.");
        for (int i = 0; i < Math.max(vs.length, ms.length); i++) {
            long a = i < vs.length ? Long.parseLong(vs[i]) : 0;
            long b = i < ms.length ? Long.parseLong(ms[i]) : 0;
            if (a != b) {
                return a > b;
            }
        }
        return v.group(2).isEmpty() || !m.group(2).isEmpty();
    }

    /**
     * Checks the resolved platform once per project, so that the line explaining why Control Panel is left out is
     * logged once.
     */
    private static final class PlatformCheck {
        private final Configuration runtimeClasspath;
        private Boolean supported;

        private PlatformCheck(Configuration runtimeClasspath) {
            this.runtimeClasspath = runtimeClasspath;
        }

        synchronized boolean supported() {
            if (supported == null) {
                Optional<String> version = platformVersion(runtimeClasspath);
                supported = version.map(v -> isAtLeast(v, MINIMUM_PLATFORM_VERSION)).orElse(false);
                if (!supported) {
                    LOGGER.warn("Micronaut Control Panel requires Micronaut Platform {} or later; not adding it (the build uses {})",
                        MINIMUM_PLATFORM_VERSION, version.orElse("no Micronaut Platform"));
                }
            }
            return supported;
        }
    }

    /**
     * The modules Control Panel adds for an application: the base modules, then the panels of the modules on its
     * runtime classpath, without a version, which the Micronaut platform gives.
     *
     * @param moduleKeys the modules of the application, as {@code group:name}
     * @return the modules to add, as {@code group:name}
     */
    static List<String> modules(Collection<String> moduleKeys) {
        List<String> modules = new ArrayList<>(BASE_MODULES);
        for (Panel panel : Panel.detect(moduleKeys)) {
            modules.add(panel.moduleKey());
        }
        return modules;
    }

    /**
     * The defaults of development mode for the modules of an application: with Micronaut Security, none that opens
     * the panels to anonymous users.
     *
     * @param moduleKeys the modules of the application, as {@code group:name}
     * @return the defaults
     */
    static Map<String, String> defaults(Collection<String> moduleKeys) {
        return moduleKeys.contains(SECURITY_MODULE) ? SECURED_DEFAULTS : DEFAULTS;
    }

    /**
     * The modules a configuration resolves.
     *
     * @param configuration the configuration
     * @return the modules, as {@code group:name}
     */
    static Set<String> moduleKeys(Configuration configuration) {
        Set<String> moduleKeys = new HashSet<>();
        for (ResolvedComponentResult component : configuration.getIncoming().getResolutionResult().getAllComponents()) {
            ModuleVersionIdentifier id = component.getModuleVersion();
            if (id != null) {
                moduleKeys.add(id.getGroup() + ":" + id.getName());
            }
        }
        return moduleKeys;
    }

    /**
     * The dependencies on Control Panel for the modules a runtime classpath resolves.
     *
     * @param dependencies the dependency handler
     * @param runtimeClasspath the application's development runtime classpath
     * @return the dependencies
     */
    static List<Dependency> dependencies(DependencyHandler dependencies, Configuration runtimeClasspath) {
        List<Dependency> result = new ArrayList<>();
        for (String module : modules(moduleKeys(runtimeClasspath))) {
            result.add(dependencies.create(module));
        }
        return result;
    }

    /**
     * The requests development mode does without when they do not resolve: those {@code mnDevControlPanel} adds, such
     * as the testing panels before they are published, but those the application makes itself, of the same module and
     * version, which stay required. A version of a module that only {@code mnDevControlPanel} requests is optional,
     * whatever the application requests of the module's other versions, unless the application's own request selects
     * the same component, as conflict resolution may, which the classpath then requires.
     *
     * @param controlPanel the Control Panel modules of development mode
     * @param runtimeClasspath the application's development runtime classpath
     * @return the optional requests, as {@code group:name} and their versions
     */
    static Set<String> optionalModules(Configuration controlPanel, Configuration runtimeClasspath) {
        Set<String> declared = new HashSet<>();
        for (Dependency dependency : runtimeClasspath.getAllDependencies()) {
            declared.add(requestKey(dependency));
        }
        Set<String> optional = new HashSet<>();
        for (Dependency dependency : controlPanel.getAllDependencies()) {
            String key = requestKey(dependency);
            if (!declared.contains(key)) {
                optional.add(key);
            }
        }
        return optional;
    }

    private static String requestKey(Dependency dependency) {
        String module = dependency.getGroup() + ":" + dependency.getName();
        return dependency instanceof ExternalDependency external ? requestKey(module, external.getVersionConstraint()) : module;
    }

    // the version constraint in full, which a dependency and the selector of its request both carry
    private static String requestKey(String module, VersionConstraint version) {
        return module + " " + version.getStrictVersion() + "|" + version.getRequiredVersion() + "|" + version.getPreferredVersion()
            + "|" + version.getRejectedVersions();
    }

    private static boolean isOptional(ComponentSelector selector, Set<String> optional) {
        return selector instanceof ModuleComponentSelector module
            && optional.contains(requestKey(module.getGroup() + ":" + module.getModule(), module.getVersionConstraint()));
    }

    /**
     * What a classpath of development mode resolves, computed once for the failures and the files left out of it.
     *
     * @param project the project
     * @param configuration the configuration, resolved leniently by the task
     * @param controlPanel the Control Panel modules of development mode
     * @param runtimeClasspath the application's development runtime classpath
     * @return the resolution of the classpath
     */
    static ClasspathResolution resolution(Project project, Configuration configuration, Configuration controlPanel, Configuration runtimeClasspath) {
        return new ClasspathResolution(project, configuration, controlPanel, runtimeClasspath);
    }

    /**
     * The resolution of a classpath of development mode, its graph walked and its artifacts queried once, when the first
     * of its providers is read: callable providers, which the configuration cache stores as their values.
     */
    static final class ClasspathResolution {
        private final Project project;
        private final Configuration configuration;
        private final Configuration controlPanel;
        private final Configuration runtimeClasspath;
        private Resolution resolution;

        private ClasspathResolution(Project project, Configuration configuration, Configuration controlPanel, Configuration runtimeClasspath) {
            this.project = project;
            this.configuration = configuration;
            this.controlPanel = controlPanel;
            this.runtimeClasspath = runtimeClasspath;
        }

        // a configuration does not change once resolved: its resolution is kept
        private synchronized Resolution get() {
            if (resolution == null) {
                resolution = Resolution.of(configuration, optionalModules(controlPanel, runtimeClasspath));
                if (!resolution.skipped.isEmpty()) {
                    LOGGER.info("Micronaut Control Panel modules not available for {}, development mode runs without them: {}", configuration.getName(), resolution.skipped);
                }
            }
            return resolution;
        }

        /**
         * The dependencies of the classpath that do not resolve, and the artifacts of its modules that do not, but those
         * of the optional Control Panel modules, which development mode does without: the descriptions alone.
         *
         * @return the descriptions of the failures
         */
        Provider<List<String>> unresolved() {
            return project.provider(() -> new ArrayList<>(get().failures));
        }

        /**
         * The artifacts of the optional Control Panel modules left out of the classpath: those of a module that does not
         * resolve in full, whose own artifact or one of whose dependencies is missing, and of what it alone brings, which
         * a lenient view would otherwise put on the classpath without what it needs.
         *
         * @return the files to leave out
         */
        Provider<Set<File>> leftOut() {
            return project.provider(() -> {
                Set<Object> leftOut = get().leftOut;
                // a set the configuration cache stores, which an immutable one is not
                Set<File> files = new LinkedHashSet<>();
                if (!leftOut.isEmpty()) {
                    files.addAll(configuration.getIncoming().artifactView(view -> {
                        view.componentFilter(leftOut::contains);
                        view.lenient(true);
                    }).getFiles().getFiles());
                }
                return files;
            });
        }
    }

    /**
     * What a configuration resolves of what development mode requires, and of the optional Control Panel modules.
     */
    private static final class Resolution {
        private final List<String> failures = new ArrayList<>();
        private final List<String> skipped = new ArrayList<>();
        private final Set<Object> leftOut = new HashSet<>();

        static Resolution of(Configuration configuration, Set<String> optional) {
            Resolution resolution = new Resolution();
            Set<String> graphFailures = new HashSet<>();
            ResolvedComponentResult root = configuration.getIncoming().getResolutionResult().getRootComponent().get();
            // the root's dependencies on the optional modules are walked last: what the application requires, even
            // transitively, is required, and what those modules alone bring is optional. A constraint, such as one of a
            // platform on a panel's version, brings no module and is not followed
            List<ResolvedComponentResult> optionalRoots = new ArrayList<>();
            Set<Object> required = new HashSet<>();
            ArrayDeque<ResolvedComponentResult> queue = new ArrayDeque<>();
            queue.add(root);
            while (!queue.isEmpty()) {
                ResolvedComponentResult component = queue.poll();
                if (!required.add(component.getId())) {
                    continue;
                }
                for (DependencyResult dependency : component.getDependencies()) {
                    if (dependency.isConstraint()) {
                        continue;
                    }
                    boolean optionalEdge = component == root && isOptional(dependency.getRequested(), optional);
                    if (dependency instanceof UnresolvedDependencyResult unresolved) {
                        graphFailures.add(firstLine(unresolved.getFailure()));
                        if (optionalEdge) {
                            resolution.skipped.add(unresolved.getAttempted().getDisplayName());
                        } else {
                            resolution.failures.add(unresolved.getAttempted().getDisplayName() + ": " + unresolved.getFailure().getMessage());
                        }
                    } else if (dependency instanceof ResolvedDependencyResult resolved) {
                        if (optionalEdge) {
                            optionalRoots.add(resolved.getSelected());
                        } else {
                            queue.add(resolved.getSelected());
                        }
                    }
                }
            }
            // each optional module with what it alone brings: one that misses a dependency is left out with them
            Map<Object, Set<Object>> modules = new LinkedHashMap<>();
            Map<Object, String> names = new LinkedHashMap<>();
            Map<Object, List<String>> missing = new LinkedHashMap<>();
            for (ResolvedComponentResult optionalRoot : optionalRoots) {
                if (required.contains(optionalRoot.getId()) || modules.containsKey(optionalRoot.getId())) {
                    continue;
                }
                Set<Object> components = new HashSet<>();
                List<String> unavailable = new ArrayList<>();
                queue.add(optionalRoot);
                while (!queue.isEmpty()) {
                    ResolvedComponentResult component = queue.poll();
                    if (required.contains(component.getId()) || !components.add(component.getId())) {
                        continue;
                    }
                    for (DependencyResult dependency : component.getDependencies()) {
                        if (dependency.isConstraint()) {
                            continue;
                        }
                        if (dependency instanceof UnresolvedDependencyResult unresolved) {
                            graphFailures.add(firstLine(unresolved.getFailure()));
                            unavailable.add(unresolved.getAttempted().getDisplayName());
                        } else if (dependency instanceof ResolvedDependencyResult resolved) {
                            queue.add(resolved.getSelected());
                        }
                    }
                }
                modules.put(optionalRoot.getId(), components);
                names.put(optionalRoot.getId(), optionalRoot.getId().getDisplayName());
                missing.put(optionalRoot.getId(), unavailable);
            }
            Set<Object> optionalComponents = new HashSet<>();
            modules.values().forEach(optionalComponents::addAll);
            // a module whose metadata resolves and whose artifact does not is no unresolved dependency of the graph; the
            // view reports those too, with what requires them after the first line
            for (Throwable failure : artifactFailures(configuration, id -> !optionalComponents.contains(id))) {
                if (!graphFailures.contains(firstLine(failure))) {
                    resolution.failures.add(failure.getMessage());
                }
            }
            Set<Object> kept = new HashSet<>();
            Set<Object> dropped = new HashSet<>();
            modules.forEach((id, components) -> {
                List<String> unavailable = missing.get(id);
                // and the artifacts it or what it brings misses
                for (Throwable failure : artifactFailures(configuration, components::contains)) {
                    if (!graphFailures.contains(firstLine(failure))) {
                        unavailable.add(firstLine(failure));
                    }
                }
                if (unavailable.isEmpty()) {
                    kept.addAll(components);
                } else {
                    dropped.addAll(components);
                    resolution.skipped.add(names.get(id) + " " + unavailable);
                }
            });
            dropped.removeAll(kept);
            resolution.leftOut.addAll(dropped);
            return resolution;
        }
    }

    /**
     * The failures of a lenient view of the external modules of a configuration the filter accepts: those of its
     * dependencies that do not resolve, whichever they are, and those of the artifacts of the modules it selects.
     */
    private static Collection<Throwable> artifactFailures(Configuration configuration, Predicate<Object> filter) {
        return configuration.getIncoming().artifactView(view -> {
            view.componentFilter(id -> !(id instanceof ProjectComponentIdentifier) && filter.test(id));
            view.lenient(true);
        }).getArtifacts().getFailures();
    }

    private static String firstLine(Throwable failure) {
        String message = String.valueOf(failure.getMessage());
        int end = message.indexOf('\n');
        return end < 0 ? message : message.substring(0, end);
    }

    /**
     * Fails the task when a dependency or artifact of its classpath does not resolve, unless it is a Control Panel
     * module's: the classpaths of development mode are resolved leniently so that Control Panel modules may be missing.
     */
    static final class VerifyResolution implements Action<Task> {
        private final Provider<List<String>> failures;

        VerifyResolution(Provider<List<String>> failures) {
            this.failures = failures;
        }

        @Override
        public void execute(Task task) {
            List<String> failed = failures.get();
            if (!failed.isEmpty()) {
                throw new GradleException("Could not resolve the classpath of " + task.getPath() + ":\n  " + String.join("\n  ", failed));
            }
        }
    }
}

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
import org.gradle.api.Project;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.artifacts.ConfigurationContainer;
import org.gradle.api.artifacts.Dependency;
import org.gradle.api.artifacts.DependencySubstitution;
import org.gradle.api.artifacts.DependencySubstitutions;
import org.gradle.api.artifacts.ModuleDependency;
import org.gradle.api.artifacts.ModuleVersionIdentifier;
import org.gradle.api.artifacts.component.ComponentIdentifier;
import org.gradle.api.artifacts.component.ComponentSelector;
import org.gradle.api.artifacts.component.ModuleComponentIdentifier;
import org.gradle.api.artifacts.component.ModuleComponentSelector;
import org.gradle.api.artifacts.component.ProjectComponentIdentifier;
import org.gradle.api.artifacts.dsl.DependencyHandler;
import org.gradle.api.artifacts.result.DependencyResult;
import org.gradle.api.artifacts.result.ResolutionResult;
import org.gradle.api.artifacts.result.ResolvedDependencyResult;
import org.gradle.api.artifacts.result.ResolvedVariantResult;
import org.gradle.api.attributes.Attribute;
import org.gradle.api.attributes.AttributeContainer;
import org.gradle.api.capabilities.Capability;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The modules a configuration replaced by rule with other modules or with projects, such as a
 * {@code dependencySubstitution} or {@code eachDependency} rule of the development runtime classpath, replaced alike
 * on a configuration that extends it: a configuration inherits neither the resolution strategy of those it extends
 * nor their substitutions. What the rules do to the requests of the extending configuration, those its own modules add
 * too, is learned once, when the first module is requested, by resolving those requests with the source's rules: a
 * request they leave alone is left alone, a replacement keeps the capabilities of the variant it selected, such as the
 * test fixtures of a module, or the attributes it required, such as the bundling of a shaded JAR, and a request of the
 * source keeps the version a rule gives it. A configuration discards its rules
 * once it has resolved: they are kept, in a copy of the source taken as it resolves.
 */
final class MicronautDevSubstitutions implements Action<DependencySubstitution> {
    private final ConfigurationContainer configurations;
    private final DependencyHandler dependencies;
    private final Configuration configuration;
    private final Configuration source;
    private final DependencySubstitutions substitutions;
    private Configuration rules;
    private Map<ModuleComponentSelector, ComponentSelector> targets;

    private MicronautDevSubstitutions(Project project, Configuration configuration, Configuration source,
                                      DependencySubstitutions substitutions) {
        this.configurations = project.getConfigurations();
        this.dependencies = project.getDependencies();
        this.configuration = configuration;
        this.source = source;
        this.substitutions = substitutions;
    }

    /**
     * Has a configuration replace the modules the source replaced by rule, as the source does.
     *
     * @param project the project of the configurations, which detaches those it resolves to learn the rules
     * @param configuration the configuration that extends the source
     * @param source the configuration whose replacements are followed
     */
    static void follow(Project project, Configuration configuration, Configuration source) {
        DependencySubstitutions substitutions = configuration.getResolutionStrategy().getDependencySubstitution();
        MicronautDevSubstitutions follower = new MicronautDevSubstitutions(project, configuration, source, substitutions);
        source.getIncoming().beforeResolve(incoming -> follower.rules());
        substitutions.all(follower);
    }

    @Override
    public void execute(DependencySubstitution substitution) {
        if (substitution.getRequested() instanceof ModuleComponentSelector requested) {
            ComponentSelector target = targets().get(requested);
            if (target != null) {
                substitution.useTarget(target, "replaced on " + source.getName());
            }
        }
    }

    /**
     * A copy of the source, without dependencies, which has its resolution strategy, rules included, and its
     * attributes: taken before the source resolves, after which its rules are gone.
     */
    private synchronized Configuration rules() {
        if (rules == null) {
            rules = source.copyRecursive(dependency -> false);
        }
        return rules;
    }

    private synchronized Map<ModuleComponentSelector, ComponentSelector> targets() {
        if (targets == null) {
            targets = replacements();
        }
        return targets;
    }

    /**
     * The targets of the modules the source's rules replace, by the selector requested, among the requests of the
     * configuration: those of the copy of the source, holding the dependencies and constraints of the configuration.
     * The copy carries none of the configuration's own rules, this one included.
     */
    private Map<ModuleComponentSelector, ComponentSelector> replacements() {
        Configuration probe = rules();
        for (Dependency dependency : configuration.getAllDependencies()) {
            probe.getDependencies().add(dependency.copy());
        }
        probe.getDependencyConstraints().addAll(configuration.getAllDependencyConstraints());
        // the versions the source selects, as the configuration has them
        probe.shouldResolveConsistentlyWith(source);
        ResolutionResult result = probe.getIncoming().getResolutionResult();
        ResolutionResult sourceResult = source.getIncoming().getResolutionResult();
        ComponentIdentifier root = sourceResult.getRoot().getId();
        // the requests of the source itself, whose versions a rule changes for the configuration too
        Set<ModuleComponentSelector> sourceRequests = new HashSet<>();
        for (DependencyResult dependency : sourceResult.getAllDependencies()) {
            if (!dependency.isConstraint() && dependency.getRequested() instanceof ModuleComponentSelector requested) {
                sourceRequests.add(requested);
            }
        }
        List<ResolvedDependencyResult> ruled = new ArrayList<>();
        for (DependencyResult dependency : result.getAllDependencies()) {
            if (!dependency.isConstraint() && dependency instanceof ResolvedDependencyResult resolved
                && dependency.getRequested() instanceof ModuleComponentSelector
                && resolved.getSelected().getSelectionReason().isSelectedByRule()) {
                ruled.add(resolved);
            }
        }
        Map<ModuleComponentSelector, ComponentSelector> replaced = new HashMap<>();
        if (ruled.isEmpty()) {
            return replaced;
        }
        Map<VariantKey, ResolvedVariantResult> unruled = unruledVariants(ruled, root);
        for (ResolvedDependencyResult resolved : ruled) {
            ModuleComponentSelector requested = (ModuleComponentSelector) resolved.getRequested();
            ResolvedVariantResult variant = resolved.getResolvedVariant();
            Map<Attribute<Object>, Object> attributes = requiredAttributes(variant,
                unruled.get(new VariantKey(resolved.getSelected().getId(), capabilityNames(variant))));
            ComponentSelector target = target(requested, resolved, root, attributes);
            if (target != null) {
                replaced.putIfAbsent(requested, target);
            } else if (sourceRequests.contains(requested)
                && resolved.getSelected().getId() instanceof ModuleComponentIdentifier module
                && module.getGroup().equals(requested.getGroup()) && module.getModule().equals(requested.getModule())
                && !module.getVersion().equals(requested.getVersion())) {
                replaced.putIfAbsent(requested, atVersion(requested, module.getVersion()));
            }
        }
        return replaced;
    }

    /**
     * A request at another version, as it is otherwise: its attributes, such as those of a module imported as a
     * platform, and its capabilities, such as those of test fixtures. Keyed by the whole request, the version follows
     * that request alone, not another of the module that a rule replaced otherwise.
     */
    @SuppressWarnings("unchecked")
    private ComponentSelector atVersion(ModuleComponentSelector requested, String version) {
        ComponentSelector target = substitutions.module(requested.getGroup() + ":" + requested.getModule() + ":" + version);
        AttributeContainer attributes = requested.getAttributes();
        List<Capability> capabilities = requested.getRequestedCapabilities();
        if (attributes.isEmpty() && capabilities.isEmpty()) {
            return target;
        }
        return substitutions.variant(target, variant -> {
            if (!attributes.isEmpty()) {
                variant.attributes(container -> attributes.keySet().forEach(attribute ->
                    container.attribute((Attribute<Object>) attribute, attributes.getAttribute(attribute))));
            }
            if (!capabilities.isEmpty()) {
                // a capability at the version of the module, such as that of its test fixtures, moves with it; one
                // the request gives a version of its own keeps that version
                variant.capabilities(handler -> capabilities.forEach(capability -> {
                    String own = capability.getVersion();
                    handler.requireCapability(capability.getGroup() + ":" + capability.getName()
                        + (own != null && !own.equals(requested.getVersion()) ? ":" + own : ""));
                }));
            }
        });
    }

    /**
     * What a rule replaced a requested module with: another module or a project of this build, or the same module in
     * another variant, in the variant it selected. None when the module was not replaced, or only its version changed:
     * a version a rule gives a module is followed for a request of the source alone, keeping the request (the
     * configuration may resolve without the source's versions, and a request the configuration adds, as the
     * launcher's are, keeps its own).
     */
    private ComponentSelector target(ModuleComponentSelector requested, ResolvedDependencyResult resolved, ComponentIdentifier root,
                                     Map<Attribute<Object>, Object> attributes) {
        ComponentIdentifier id = resolved.getSelected().getId();
        ModuleVersionIdentifier version = resolved.getSelected().getModuleVersion();
        // the capabilities of the variant selected but the component's own, such as those of its test fixtures, which
        // a rule requires of the target: without them the target's main variant would be selected
        List<String> capabilities = resolved.getResolvedVariant().getCapabilities().stream()
            .filter(capability -> version == null || !isDefault(capability, version))
            .map(capability -> capability.getGroup() + ":" + capability.getName())
            .toList();
        ComponentSelector target;
        if (id instanceof ProjectComponentIdentifier project) {
            // a project of an included build replaces a module in every configuration alike
            boolean sameBuild = root instanceof ProjectComponentIdentifier rootProject && rootProject.getBuild().equals(project.getBuild());
            if (!sameBuild) {
                return null;
            }
            target = substitutions.project(project.getProjectPath());
        } else if (id instanceof ModuleComponentIdentifier module) {
            String selectedVersion = version != null ? version.getVersion() : module.getVersion();
            boolean sameModule = requested.getGroup().equals(module.getGroup()) && requested.getModule().equals(module.getModule());
            if (sameModule && capabilities.isEmpty() && attributes.isEmpty()) {
                return null;
            }
            target = substitutions.module(version != null ? version.getGroup() + ":" + version.getName() + ":" + selectedVersion
                : module.getGroup() + ":" + module.getModule() + ":" + selectedVersion);
        } else {
            return null;
        }
        if (capabilities.isEmpty() && attributes.isEmpty()) {
            return target;
        }
        return substitutions.variant(target, variant -> {
            if (!capabilities.isEmpty()) {
                variant.capabilities(handler -> capabilities.forEach(handler::requireCapability));
            }
            if (!attributes.isEmpty()) {
                variant.attributes(container -> attributes.forEach(container::attribute));
            }
        });
    }

    /**
     * The variants the configuration's requests, and the components the rules selected, each with the capabilities
     * of the variant selected, resolve to without the source's rules, at the versions the source selects: those
     * attribute matching alone picks, by component and capabilities.
     */
    @SuppressWarnings("unchecked")
    private Map<VariantKey, ResolvedVariantResult> unruledVariants(List<ResolvedDependencyResult> ruled, ComponentIdentifier root) {
        Configuration plain = configurations.detachedConfiguration();
        for (Dependency dependency : configuration.getAllDependencies()) {
            plain.getDependencies().add(dependency.copy());
        }
        for (ResolvedDependencyResult resolved : ruled) {
            ComponentIdentifier id = resolved.getSelected().getId();
            ModuleDependency selected;
            if (id instanceof ModuleComponentIdentifier module) {
                selected = (ModuleDependency) dependencies.create(module.getGroup() + ":" + module.getModule() + ":" + module.getVersion());
            } else if (id instanceof ProjectComponentIdentifier project && root instanceof ProjectComponentIdentifier rootProject
                && rootProject.getBuild().equals(project.getBuild())) {
                selected = (ModuleDependency) dependencies.project(Map.of("path", project.getProjectPath()));
            } else {
                continue;
            }
            List<Capability> capabilities = resolved.getResolvedVariant().getCapabilities();
            selected.capabilities(handler -> capabilities.forEach(capability ->
                handler.requireCapability(capability.getGroup() + ":" + capability.getName())));
            plain.getDependencies().add(selected);
        }
        plain.getDependencyConstraints().addAll(configuration.getAllDependencyConstraints());
        AttributeContainer attributes = source.getAttributes();
        for (Attribute<?> attribute : attributes.keySet()) {
            plain.getAttributes().attribute((Attribute<Object>) attribute, attributes.getAttribute(attribute));
        }
        plain.shouldResolveConsistentlyWith(source);
        Map<VariantKey, ResolvedVariantResult> variants = new HashMap<>();
        for (DependencyResult dependency : plain.getIncoming().getResolutionResult().getAllDependencies()) {
            if (!dependency.isConstraint() && dependency instanceof ResolvedDependencyResult resolved) {
                ResolvedVariantResult variant = resolved.getResolvedVariant();
                variants.putIfAbsent(new VariantKey(resolved.getSelected().getId(), capabilityNames(variant)), variant);
            }
        }
        return variants;
    }

    /**
     * The attributes a rule required of the variant it selected: those whose values differ from, or are absent in,
     * the variant attribute matching alone selects of the same component and capabilities, such as the bundling of a
     * module's shaded JAR. Each is the variant's own attribute and value, which select that variant again. Where
     * matching alone selects no variant of the component, which is requested by itself too, the rule's attributes
     * alone tell its variants apart, as a flavor no consumer requests does: all those of the variant selected.
     */
    @SuppressWarnings("unchecked")
    private static Map<Attribute<Object>, Object> requiredAttributes(ResolvedVariantResult selected, ResolvedVariantResult unruled) {
        Map<String, String> plainValues = new HashMap<>();
        if (unruled != null) {
            AttributeContainer plain = unruled.getAttributes();
            for (Attribute<?> attribute : plain.keySet()) {
                plainValues.put(attribute.getName(), String.valueOf(plain.getAttribute(attribute)));
            }
        }
        AttributeContainer attributes = selected.getAttributes();
        Map<Attribute<Object>, Object> required = new LinkedHashMap<>();
        for (Attribute<?> attribute : attributes.keySet()) {
            Object value = attributes.getAttribute(attribute);
            if (value != null && !String.valueOf(value).equals(plainValues.get(attribute.getName()))) {
                required.put((Attribute<Object>) attribute, value);
            }
        }
        return required;
    }

    private static Set<String> capabilityNames(ResolvedVariantResult variant) {
        Set<String> names = new HashSet<>();
        for (Capability capability : variant.getCapabilities()) {
            names.add(capability.getGroup() + ":" + capability.getName());
        }
        return names;
    }

    /**
     * A component and the capabilities of one of its variants.
     */
    private record VariantKey(ComponentIdentifier component, Set<String> capabilities) {
    }

    private static boolean isDefault(Capability capability, ModuleVersionIdentifier component) {
        return capability.getGroup().equals(component.getGroup()) && capability.getName().equals(component.getName());
    }
}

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
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.artifacts.Dependency;
import org.gradle.api.artifacts.DependencySubstitution;
import org.gradle.api.artifacts.DependencySubstitutions;
import org.gradle.api.artifacts.ModuleVersionIdentifier;
import org.gradle.api.artifacts.component.ComponentIdentifier;
import org.gradle.api.artifacts.component.ComponentSelector;
import org.gradle.api.artifacts.component.ModuleComponentIdentifier;
import org.gradle.api.artifacts.component.ModuleComponentSelector;
import org.gradle.api.artifacts.component.ProjectComponentIdentifier;
import org.gradle.api.artifacts.result.DependencyResult;
import org.gradle.api.artifacts.result.ResolutionResult;
import org.gradle.api.artifacts.result.ResolvedDependencyResult;
import org.gradle.api.capabilities.Capability;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The modules a configuration replaced by rule with other modules or with projects, such as a
 * {@code dependencySubstitution} or {@code eachDependency} rule of the development runtime classpath, replaced alike
 * on a configuration that extends it: a configuration inherits neither the resolution strategy of those it extends
 * nor their substitutions, and consistent resolution aligns versions alone. What the rules do to the requests of the
 * extending configuration, those its own modules add too, is learned once, when the first module is requested, by
 * resolving those requests with the source's rules: a request they leave alone is left alone, and a replacement keeps
 * the capabilities of the variant it selected, such as the test fixtures of a module. A configuration discards its rules
 * once it has resolved: they are kept, in a copy of the source taken as it resolves.
 */
final class MicronautDevSubstitutions implements Action<DependencySubstitution> {
    private final Configuration configuration;
    private final Configuration source;
    private final DependencySubstitutions substitutions;
    private Configuration rules;
    private Map<ModuleComponentSelector, ComponentSelector> targets;

    private MicronautDevSubstitutions(Configuration configuration, Configuration source, DependencySubstitutions substitutions) {
        this.configuration = configuration;
        this.source = source;
        this.substitutions = substitutions;
    }

    /**
     * Has a configuration replace the modules the source replaced by rule, as the source does.
     *
     * @param configuration the configuration that extends the source
     * @param source the configuration whose replacements are followed
     */
    static void follow(Configuration configuration, Configuration source) {
        DependencySubstitutions substitutions = configuration.getResolutionStrategy().getDependencySubstitution();
        MicronautDevSubstitutions follower = new MicronautDevSubstitutions(configuration, source, substitutions);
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
        ComponentIdentifier root = source.getIncoming().getResolutionResult().getRoot().getId();
        Map<ModuleComponentSelector, ComponentSelector> replaced = new HashMap<>();
        for (DependencyResult dependency : result.getAllDependencies()) {
            if (dependency.isConstraint() || !(dependency instanceof ResolvedDependencyResult resolved)
                || !(dependency.getRequested() instanceof ModuleComponentSelector requested)) {
                continue;
            }
            ComponentSelector target = target(requested, resolved, root);
            if (target != null) {
                replaced.putIfAbsent(requested, target);
            }
        }
        return replaced;
    }

    /**
     * What a rule replaced a requested module with: another module or a project of this build, in the variant it
     * selected. None when the module was not replaced, or only its version changed, which consistent resolution follows.
     */
    private ComponentSelector target(ModuleComponentSelector requested, ResolvedDependencyResult resolved, ComponentIdentifier root) {
        if (!resolved.getSelected().getSelectionReason().isSelectedByRule()) {
            return null;
        }
        ComponentIdentifier id = resolved.getSelected().getId();
        ModuleVersionIdentifier version = resolved.getSelected().getModuleVersion();
        ComponentSelector target;
        if (id instanceof ProjectComponentIdentifier project) {
            // a project of an included build replaces a module in every configuration alike
            boolean sameBuild = root instanceof ProjectComponentIdentifier rootProject && rootProject.getBuild().equals(project.getBuild());
            if (!sameBuild) {
                return null;
            }
            target = substitutions.project(project.getProjectPath());
        } else if (id instanceof ModuleComponentIdentifier module) {
            if (requested.getGroup().equals(module.getGroup()) && requested.getModule().equals(module.getModule())) {
                return null;
            }
            target = substitutions.module(version != null ? version.getGroup() + ":" + version.getName() + ":" + version.getVersion()
                : module.getGroup() + ":" + module.getModule() + ":" + module.getVersion());
        } else {
            return null;
        }
        // the capabilities of the variant selected but the component's own, such as those of its test fixtures, which
        // a rule requires of the target: without them the target's main variant would be selected
        List<String> capabilities = resolved.getResolvedVariant().getCapabilities().stream()
            .filter(capability -> version == null || !isDefault(capability, version))
            .map(capability -> capability.getGroup() + ":" + capability.getName())
            .toList();
        if (capabilities.isEmpty()) {
            return target;
        }
        return substitutions.variant(target, variant -> variant.capabilities(handler -> capabilities.forEach(handler::requireCapability)));
    }

    private static boolean isDefault(Capability capability, ModuleVersionIdentifier component) {
        return capability.getGroup().equals(component.getGroup()) && capability.getName().equals(component.getName());
    }
}

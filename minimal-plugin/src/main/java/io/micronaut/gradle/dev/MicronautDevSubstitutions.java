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
import org.gradle.api.artifacts.result.ResolvedComponentResult;
import org.gradle.api.artifacts.result.ResolvedDependencyResult;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * The modules a configuration replaced by rule with other modules or with projects, such as a
 * {@code dependencySubstitution} or {@code eachDependency} rule of the development runtime classpath, replaced alike
 * on a configuration that extends it: a configuration inherits neither the resolution strategy of those it extends
 * nor their substitutions, and consistent resolution aligns versions alone. The configuration is read when the first
 * module is requested, once.
 */
final class MicronautDevSubstitutions implements Action<DependencySubstitution> {
    private final Configuration source;
    private final DependencySubstitutions substitutions;
    private Map<String, ComponentSelector> targets;

    private MicronautDevSubstitutions(Configuration source, DependencySubstitutions substitutions) {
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
        substitutions.all(new MicronautDevSubstitutions(source, substitutions));
    }

    @Override
    public void execute(DependencySubstitution substitution) {
        if (substitution.getRequested() instanceof ModuleComponentSelector requested) {
            Map<String, ComponentSelector> replaced = targets();
            ComponentSelector target = replaced.get(requested.getGroup() + ":" + requested.getModule() + ":" + requested.getVersion());
            if (target == null) {
                // a version the source did not request, as a module the configuration adds may: replaced if the source
                // replaced the module whichever version it requested
                target = replaced.get(requested.getGroup() + ":" + requested.getModule());
            }
            if (target != null) {
                substitution.useTarget(target, "replaced on " + source.getName());
            }
        }
    }

    private synchronized Map<String, ComponentSelector> targets() {
        if (targets == null) {
            targets = replacements();
        }
        return targets;
    }

    /**
     * The targets of the modules the source replaced: by {@code group:module:version} requested, and by
     * {@code group:module} where every request of the module was replaced with the same target.
     */
    private Map<String, ComponentSelector> replacements() {
        ResolutionResult result = source.getIncoming().getResolutionResult();
        ComponentIdentifier root = result.getRoot().getId();
        Map<String, ComponentSelector> replaced = new HashMap<>();
        Map<String, ComponentSelector> byModule = new HashMap<>();
        Set<String> mixed = new HashSet<>();
        for (DependencyResult dependency : result.getAllDependencies()) {
            if (dependency.isConstraint() || !(dependency instanceof ResolvedDependencyResult resolved)
                || !(dependency.getRequested() instanceof ModuleComponentSelector requested)) {
                continue;
            }
            String module = requested.getGroup() + ":" + requested.getModule();
            ComponentSelector target = target(requested, resolved.getSelected(), root);
            if (target == null) {
                mixed.add(module);
                continue;
            }
            replaced.put(module + ":" + requested.getVersion(), target);
            ComponentSelector previous = byModule.putIfAbsent(module, target);
            if (previous != null && !previous.getDisplayName().equals(target.getDisplayName())) {
                mixed.add(module);
            }
        }
        byModule.keySet().removeAll(mixed);
        byModule.forEach(replaced::putIfAbsent);
        return replaced;
    }

    /**
     * What a rule replaced a requested module with: another module or a project of this build. None when the module was
     * not replaced, or only its version changed, which consistent resolution follows.
     */
    private ComponentSelector target(ModuleComponentSelector requested, ResolvedComponentResult selected, ComponentIdentifier root) {
        if (!selected.getSelectionReason().isSelectedByRule()) {
            return null;
        }
        ComponentIdentifier id = selected.getId();
        if (id instanceof ProjectComponentIdentifier project) {
            // a project of an included build replaces a module in every configuration alike
            boolean sameBuild = root instanceof ProjectComponentIdentifier rootProject && rootProject.getBuild().equals(project.getBuild());
            return sameBuild ? substitutions.project(project.getProjectPath()) : null;
        }
        if (id instanceof ModuleComponentIdentifier module) {
            ModuleVersionIdentifier version = selected.getModuleVersion();
            if (requested.getGroup().equals(module.getGroup()) && requested.getModule().equals(module.getModule())) {
                return null;
            }
            String notation = version != null ? version.getGroup() + ":" + version.getName() + ":" + version.getVersion()
                : module.getGroup() + ":" + module.getModule() + ":" + module.getVersion();
            return substitutions.module(notation);
        }
        return null;
    }
}

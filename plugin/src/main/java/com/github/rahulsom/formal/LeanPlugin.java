package com.github.rahulsom.formal;

import org.gradle.api.Project;

/** Registers Lean source verification. */
public class LeanPlugin extends VerificationPlugin {
    /** Creates the Lean plugin. */
    public LeanPlugin() {
        super("lean", "leanCheck", "Checks Lean specifications.", "**/*.lean", VerificationTask.Tool.LEAN);
    }

    @Override
    public void apply(Project project) {
        super.apply(project);
    }
}

package com.github.rahulsom.formal;

/** Registers Lean source verification and Java test binding generation. */
public class LeanPlugin extends VerificationPlugin {
    /** Creates the Lean plugin. */
    public LeanPlugin() {
        super("lean", "leanCheck", "Checks Lean specifications.", "**/*.lean", VerificationTask.Tool.LEAN);
    }
}

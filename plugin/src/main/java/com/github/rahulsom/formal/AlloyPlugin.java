package com.github.rahulsom.formal;

/**
 * Registers the {@code alloy} extension, {@code alloyTool} configuration, and {@code alloyCheck} task.
 * The task executes Alloy files recursively under {@code src/main/alloy} by default and participates in {@code check}.
 */
public class AlloyPlugin extends VerificationPlugin {
    /** Creates the plugin for Alloy model execution. */
    public AlloyPlugin() {
        super("alloy", "alloyCheck", "Executes commands in Alloy models.", "**/*.als",
            VerificationTask.Tool.ALLOY);
    }
}

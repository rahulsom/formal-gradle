package com.github.rahulsom.formal;

/**
 * Registers the {@code allium} extension, {@code alliumTool} configuration, and {@code alliumCheck} task.
 * The task checks Allium files recursively under {@code src/main/allium} by default and participates in {@code check}.
 */
public class AlliumPlugin extends VerificationPlugin {
    /** Creates the plugin for Allium specification checks. */
    public AlliumPlugin() {
        super("allium", "alliumCheck", "Checks Allium specifications.", "**/*.allium",
            VerificationTask.Tool.ALLIUM);
    }
}

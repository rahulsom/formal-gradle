package com.github.rahulsom.formal;

/**
 * Registers the {@code allium} extension, {@code alliumTool} configuration, and Allium command tasks.
 * {@code alliumCheck} checks files recursively under {@code src/main/allium} and participates in {@code check}.
 * {@code alliumAnalyse}, {@code alliumPlan}, and {@code alliumParse} run their named commands independently.
 */
public class AlliumPlugin extends VerificationPlugin {
    /** Creates the plugin for Allium specification checks. */
    public AlliumPlugin() {
        super("allium", "alliumCheck", "Checks Allium specifications.", "**/*.allium", VerificationTask.Tool.ALLIUM);
    }
}

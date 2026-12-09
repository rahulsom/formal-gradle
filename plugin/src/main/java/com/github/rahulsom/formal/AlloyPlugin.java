package com.github.rahulsom.formal;

public class AlloyPlugin extends VerificationPlugin {
    public AlloyPlugin() {
        super("alloy", "alloyCheck", "Executes commands in Alloy models.", "**/*.als",
            VerificationTask.Tool.ALLOY);
    }
}

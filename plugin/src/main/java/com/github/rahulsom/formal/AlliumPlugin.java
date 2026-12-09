package com.github.rahulsom.formal;

public class AlliumPlugin extends VerificationPlugin {
    public AlliumPlugin() {
        super("allium", "alliumCheck", "Checks Allium specifications.", "**/*.allium",
            VerificationTask.Tool.ALLIUM);
    }
}

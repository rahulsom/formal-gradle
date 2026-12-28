package com.github.rahulsom.formal;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;

final class OpenJmlRuntimeLauncher {
    private OpenJmlRuntimeLauncher() {}

    public static void main(String[] arguments) throws Throwable {
        var values = Files.readAllLines(Path.of(arguments[0]), StandardCharsets.UTF_8).stream()
                .map(value -> new String(Base64.getDecoder().decode(value), StandardCharsets.UTF_8))
                .toList();
        var moduleName = values.get(0);
        var application = moduleName.isBlank()
                ? Class.forName(values.get(1))
                : Class.forName(ModuleLayer.boot().findModule(moduleName).orElseThrow(), values.get(1));
        if (application == null) throw new ClassNotFoundException(values.get(1));
        // Module-aware lookup does not initialize the selected class when main is inherited.
        Class.forName(application.getName(), true, application.getClassLoader());
        var main = MethodHandles.privateLookupIn(application, MethodHandles.lookup())
                .findStatic(application, "main", MethodType.methodType(void.class, String[].class));
        main.invokeExact(values.subList(2, values.size()).toArray(String[]::new));
    }
}

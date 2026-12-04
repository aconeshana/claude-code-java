package com.claudecode.tools;

import com.claudecode.core.tool.LegacyToolNames;
import com.claudecode.permissions.PermissionDecision;
import com.claudecode.permissions.PermissionEngine;
import com.claudecode.permissions.PermissionMode;
import com.claudecode.permissions.ToolPermissionContext;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.io.File;
import java.lang.reflect.Field;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.apache.commons.lang3.Strings;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies that {@link PermissionEngine}'s mode-classification tool tables stay in lockstep
 * with canonical {@link BuiltInTool} names and {@link LegacyToolNames} normalization.
 */
class PermissionToolCatalogContractTest {

    private static final Set<String> UPSTREAM_COMPATIBILITY_TOOL_NAMES = Set.of("REPL", "Sleep");

    @Test
    void autoModeAllowsCanonicalMcpResourceListingTools() {
        PermissionEngine engine = new PermissionEngine();
        ToolPermissionContext autoCtx = ToolPermissionContext.builder()
            .mode(PermissionMode.AUTO)
            .workingDirectory(Path.of("."))
            .build();

        assertInstanceOf(PermissionDecision.Allow.class,
            engine.evaluateDetailed("ListMcpResourcesTool", JsonNodeFactory.instance.objectNode(), autoCtx).decision(),
            "ListMcpResourcesTool must be auto-allowed in PermissionMode.AUTO");
        assertInstanceOf(PermissionDecision.Allow.class,
            engine.evaluateDetailed("ListMcpResources", JsonNodeFactory.instance.objectNode(), autoCtx).decision(),
            "Legacy alias ListMcpResources must also be auto-allowed in PermissionMode.AUTO");
        assertInstanceOf(PermissionDecision.Allow.class,
            engine.evaluateDetailed("ReadMcpResourceDirTool", JsonNodeFactory.instance.objectNode(), autoCtx).decision(),
            "ReadMcpResourceDirTool must be auto-allowed in PermissionMode.AUTO");
    }

    @Test
    void permissionEngineToolSetsUseCanonicalRegisteredNames() throws Exception {
        Set<String> builtInNames = discoverBuiltInToolNames();
        assertFalse(builtInNames.isEmpty(), "expected @BuiltInTool declarations on the classpath");

        for (String fieldName : List.of(
                "WRITE_TOOLS",
                "WORKING_DIR_ELIGIBLE_TOOLS",
                "READ_ONLY_WORKING_DIR_TOOLS",
                "AUTO_SAFE_TOOLS")) {
            Field field = PermissionEngine.class.getDeclaredField(fieldName);
            field.setAccessible(true);
            @SuppressWarnings("unchecked")
            Collection<String> names = (Collection<String>) field.get(null);
            for (String name : names) {
                assertEquals(LegacyToolNames.normalize(name), name,
                    () -> "PermissionEngine." + fieldName + " contains non-canonical legacy alias '" + name + "'");
                assertTrue(builtInNames.contains(name) || UPSTREAM_COMPATIBILITY_TOOL_NAMES.contains(name),
                    () -> "PermissionEngine." + fieldName + " references unknown tool '" + name
                        + "' (registered @BuiltInTool names: " + builtInNames + ")");
            }
        }
    }

    private static Set<String> discoverBuiltInToolNames() throws Exception {
        Set<String> names = new LinkedHashSet<>();
        ClassLoader loader = PermissionToolCatalogContractTest.class.getClassLoader();
        Enumeration<URL> roots = loader.getResources("com/claudecode/tools");
        while (roots.hasMoreElements()) {
            URL url = roots.nextElement();
            if (!Strings.CS.equals("file", url.getProtocol())) continue;
            Path dir = new File(url.toURI()).toPath();
            if (!Files.isDirectory(dir)) continue;
            try (Stream<Path> walk = Files.walk(dir)) {
                List<Path> classFiles = walk
                    .filter(p -> Strings.CS.endsWith(p.toString(), ".class"))
                    .toList();
                for (Path classFile : classFiles) {
                    String rel = dir.relativize(classFile).toString().replace(File.separatorChar, '.');
                    String fqcn = "com.claudecode.tools." + rel.substring(0, rel.length() - ".class".length());
                    Class<?> clazz = Class.forName(fqcn, false, loader);
                    BuiltInTool ann = clazz.getAnnotation(BuiltInTool.class);
                    if (ann != null) {
                        names.add(ann.name());
                    }
                }
            }
        }
        return names;
    }
}

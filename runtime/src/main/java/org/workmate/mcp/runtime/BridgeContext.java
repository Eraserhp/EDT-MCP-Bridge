package org.workmate.mcp.runtime;

import java.nio.file.Path;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;

/** Filesystem roots are supplied by EDT, never by Git discovery. */
public record BridgeContext(Path workspace, Path project) {
    public BridgeContext {
        if (!workspace.isAbsolute() || (project != null && !project.isAbsolute()))
            throw new ServerRegistry.Fault("invalid_context");
    }
    public static BridgeContext resolve(Path workspace, Collection<Path> projects, Path directory, boolean explicit) {
        if (directory == null || directory.equals(workspace)) return new BridgeContext(workspace, null);
        Path project = projects.stream().filter(directory::startsWith)
            .max(Comparator.comparingInt(Path::getNameCount)).orElse(null);
        if (project == null) throw new ServerRegistry.Fault(explicit ? "project_context_unavailable" : "workspace_context_required");
        return new BridgeContext(workspace, project);
    }
    public Map<String, Object> view() {
        var result = new LinkedHashMap<String, Object>();
        result.put("workspace", workspace.toString());
        result.put("project_directory", project == null ? null : project.toString());
        return result;
    }
}

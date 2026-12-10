package org.workmate.mcp.runtime;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

public record ResolvedConfiguration(BridgeContext context, String mode,
        Map<String, ServerConfig.Server> servers, Map<String, Source> sources,
        List<Map<String, Object>> paths, BridgeSettings settings) {
    public record Source(String scope, Path path, boolean overridden, String description) { }
}

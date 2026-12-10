package org.workmate.mcp.runtime;

import java.nio.file.Path;
import java.util.List;

@FunctionalInterface
public interface ProjectProvider {
    List<Path> projects();
}

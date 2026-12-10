package org.workmate.mcp.runtime;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

public final class ServerLists {
    public enum Priority { LOW, MEDIUM, HIGH }

    public record Entry(String path, Priority priority) {
        public Entry {
            if (priority == null) throw new IllegalArgumentException("Missing list priority");
            if (path != null && !path.isEmpty()) Path.of(path);
        }
    }

    public record Source(String scope, Path path, Priority priority, boolean required) {}

    // Compatibility with bridge settings written before the flat list was introduced.
    private record Legacy(Entry user, Map<String, Entry> projects, List<Entry> other) {
        Legacy {
            projects = projects == null ? Map.of() : Map.copyOf(projects);
            other = other == null ? List.of() : List.copyOf(other);
            validate(other);
        }
    }

    private final List<Entry> files;
    private final Legacy legacy;

    public ServerLists(List<Entry> files) {
        this.files = List.copyOf(files);
        validate(this.files);
        legacy = null;
    }

    private ServerLists(Legacy legacy) {
        this.legacy = legacy;
        files = List.of();
    }

    private static void validate(List<Entry> entries) {
        for (Entry entry : entries) {
            if (entry.path() == null || entry.path().isEmpty()) throw new IllegalArgumentException("Missing list path");
        }
    }

    static ServerLists read(JsonNode value, JsonMapper json) {
        if (value.isObject()) return new ServerLists(json.treeToValue(value, Legacy.class));
        if (value.isArray()) {
            var entries = new ArrayList<Entry>();
            for (JsonNode entry : value) entries.add(json.treeToValue(entry, Entry.class));
            return new ServerLists(entries);
        }
        throw new IllegalArgumentException("Expected list of files");
    }

    public static ServerLists legacy(String explicit) {
        return new ServerLists(new Legacy(null, Map.of(), explicit.isEmpty()
            ? List.of() : List.of(new Entry(explicit, Priority.HIGH))));
    }

    public boolean needsMigration() { return legacy != null; }

    public List<Entry> files() { return files; }

    public ServerLists forWorkspace(Path userHome, Collection<Path> openProjects) {
        if (legacy == null) return this;
        var entries = new ArrayList<Entry>();
        addExisting(entries, "user", userHome, legacy.user(), Priority.LOW);
        var projects = new LinkedHashSet<Path>();
        for (Path project : openProjects) projects.add(project.toAbsolutePath().normalize());
        for (String project : legacy.projects().keySet()) projects.add(Path.of(project));
        for (Path project : projects.stream().sorted().toList()) {
            addExisting(entries, "project", project, legacy.projects().get(project.toString()), Priority.MEDIUM);
        }
        entries.addAll(legacy.other());
        return new ServerLists(entries);
    }

    private static void addExisting(List<Entry> entries, String scope, Path root, Entry configured, Priority fallback) {
        var sources = new ArrayList<Source>();
        addLegacy(sources, scope, root, configured, fallback);
        for (Source source : sources) {
            if (source.required() || Files.exists(source.path())) {
                entries.add(new Entry(source.path().toString(), source.priority()));
            }
        }
    }

    public List<Source> sources(BridgeContext context, Path userHome) {
        var sources = new ArrayList<Source>();
        if (legacy != null) {
            addLegacy(sources, "user", userHome, legacy.user(), Priority.LOW);
            if (context.project() != null) {
                String key = context.project().toAbsolutePath().normalize().toString();
                addLegacy(sources, "project", context.project(), legacy.projects().get(key), Priority.MEDIUM);
            }
            for (Entry entry : legacy.other()) add(sources, "explicit", context.workspace(), entry);
        } else {
            for (Entry entry : files) add(sources, "file", context.workspace(), entry);
        }
        sources.sort(Comparator.comparing(Source::priority));
        return sources;
    }

    private static void addLegacy(List<Source> sources, String scope, Path root, Entry entry, Priority fallback) {
        Entry value = entry == null ? new Entry(null, fallback) : entry;
        if ("".equals(value.path())) return;
        if (value.path() == null) {
            sources.add(new Source(scope, ConfigurationResolver.serverList(root), value.priority(), false));
        } else {
            add(sources, scope, root, value);
        }
    }

    private static void add(List<Source> sources, String scope, Path root, Entry entry) {
        sources.add(new Source(scope, root.resolve(entry.path()), entry.priority(), true));
    }
}

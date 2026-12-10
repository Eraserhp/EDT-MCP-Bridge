package org.workmate.mcp.bridge;

import java.nio.file.Path;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.resources.IResourceChangeListener;
import org.eclipse.core.resources.IResourceChangeEvent;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.Platform;
import org.eclipse.core.runtime.Status;
import org.eclipse.core.runtime.jobs.Job;
import org.eclipse.core.runtime.preferences.InstanceScope;
import org.osgi.framework.BundleActivator;
import org.osgi.framework.BundleContext;
import org.workmate.mcp.runtime.ConfigurationFiles;
import org.workmate.mcp.runtime.LocalService;

public final class BridgePlugin implements BundleActivator {
    private static BridgePlugin active;
    private BundleContext context;
    private Job startup;
    private LocalService service;
    private boolean stopping;
    private Path state;
    private long startedAt;
    private final org.eclipse.core.runtime.preferences.IEclipsePreferences preferences =
        InstanceScope.INSTANCE.getNode(RuntimeIdentity.BUNDLE_ID);
    private final org.eclipse.core.runtime.preferences.IEclipsePreferences.IPreferenceChangeListener configListener = event -> {
        if ("configPath".equals(event.getKey())) {
            synchronized (this) {
                if (service != null) service.setConfigPath(configPath());
            }
        }
    };
    private Path configPath() {
        String value = preferences.get("configPath", "");
        return value.isEmpty() ? null : Path.of(value);
    }
    private boolean listening;
    private final IResourceChangeListener projectListener = event -> {
        Job job = Job.create("Updating Workmate MCP project roots", monitor -> {
            synchronized (BridgePlugin.this) { if (!stopping && service != null) service.publishIndex(); }
        });
        job.setSystem(true); job.schedule();
    };
    private static java.util.List<Path> projectRoots() {
        return java.util.Arrays.stream(ResourcesPlugin.getWorkspace().getRoot().getProjects())
            .filter(p -> p.isOpen() && p.isAccessible() && p.getLocation() != null)
            .map(p -> p.getLocation().toFile().toPath()).toList();
    }

    @Override public synchronized void start(BundleContext context) {
        this.context = context;
        synchronized (BridgePlugin.class) { active = this; }
    }
    static synchronized void requestStartup() {
        if (active != null) active.scheduleStartup();
    }
    private synchronized void scheduleStartup() {
        if (startup != null || stopping) return;
        startup = Job.create("Preparing Workmate MCP Bridge", monitor -> {
            synchronized (BridgePlugin.this) {
                if (stopping || monitor.isCanceled()) return;
                try {
                    Path workspace = ResourcesPlugin.getWorkspace().getRoot().getLocation().toFile().toPath();
                    preferences.addPreferenceChangeListener(configListener);
                    state = Platform.getStateLocation(context.getBundle()).toFile().toPath();
                    startedAt = System.currentTimeMillis();
                    startupState("starting");
                    try {
                        UserSkill.install(Path.of(System.getProperty("user.home")));
                    } catch (java.io.IOException | SecurityException ex) {
                        Platform.getLog(context.getBundle()).log(new Status(IStatus.WARNING, RuntimeIdentity.BUNDLE_ID,
                            "Could not install the mcp-servers skill. Check access to the user Workmate directory."));
                    }
                    try {
                        ConfigurationFiles.prepareUserServers(Path.of(System.getProperty("user.home")));
                    } catch (java.io.IOException | SecurityException ex) {
                        Platform.getLog(context.getBundle()).log(new Status(IStatus.WARNING, RuntimeIdentity.BUNDLE_ID,
                            "Could not create the user MCP server examples."));
                    }
                    ConfigurationFiles.prepareSettings(workspace);
                    service = new LocalService(workspace, state, configPath(),
                        new EclipseOperationScheduler(), Path.of(System.getProperty("user.home")), BridgePlugin::projectRoots);
                    service.diagnostics(ConfigurationErrors::report);
                    ResourcesPlugin.getWorkspace().addResourceChangeListener(projectListener,
                        IResourceChangeEvent.POST_CHANGE);
                    listening = true;
                    startupState("ready");
                } catch (Exception ex) {
                    try { startupState("failed"); } catch (Exception ignored) { }
                    // Raw SDK/configuration exceptions must not enter Eclipse logs.
                    Platform.getLog(context.getBundle()).log(new Status(IStatus.ERROR, RuntimeIdentity.BUNDLE_ID,
                        "MCP Bridge startup failed (" + ex.getClass().getSimpleName() + "). Check workspace configuration and state-directory access."));
                }
            }
        });
        startup.setSystem(true);
        startup.schedule();
    }
    private void startupState(String value) throws java.io.IOException {
        if (state == null) return;
        java.nio.file.Files.createDirectories(state);
        org.workmate.mcp.runtime.PrivateFiles.restrict(state);
        org.workmate.mcp.runtime.PrivateFiles.publish(state.resolve("startup.json"),
            io.modelcontextprotocol.json.McpJsonDefaults.getMapper().writeValueAsBytes(java.util.Map.of(
                "state", value, "started_at_ms", startedAt)));
    }
    @Override public void stop(BundleContext context) throws Exception {
        synchronized (BridgePlugin.class) { if (active == this) active = null; }
        synchronized (this) {
            stopping = true;
            preferences.removePreferenceChangeListener(configListener);
            if (listening) { ResourcesPlugin.getWorkspace().removeResourceChangeListener(projectListener); listening = false; }
            if (startup != null) startup.cancel();
            if (service != null) { service.close(); service = null; }
            startupState("stopped");
        }
    }
}

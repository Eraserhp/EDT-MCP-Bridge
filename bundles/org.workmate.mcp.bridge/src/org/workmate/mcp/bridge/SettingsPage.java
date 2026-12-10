package org.workmate.mcp.bridge;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.preferences.InstanceScope;
import org.eclipse.jface.preference.PreferencePage;
import org.eclipse.jface.layout.TableColumnLayout;
import org.eclipse.jface.viewers.ColumnWeightData;
import org.eclipse.jface.viewers.ColumnPixelData;
import org.eclipse.swt.SWT;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.*;
import org.eclipse.ui.IWorkbench;
import org.eclipse.ui.IWorkbenchPreferencePage;
import org.workmate.mcp.runtime.ConfigurationResolver;
import org.workmate.mcp.runtime.BridgeContext;
import org.workmate.mcp.runtime.ServerLists;
import org.workmate.mcp.runtime.ServerLists.Source;
import java.util.LinkedHashMap;
import java.util.Map;
import org.workmate.mcp.runtime.SettingsFile;
import org.workmate.mcp.runtime.ServerDocument;
import org.workmate.mcp.runtime.ServerConfig;
import tools.jackson.databind.json.JsonMapper;

public final class SettingsPage extends PreferencePage implements IWorkbenchPreferencePage {
    private static final int STATUS_COLUMN = 3;
    private final List<Path> projects = new ArrayList<>();
    private final Path workspace = ResourcesPlugin.getWorkspace().getRoot().getLocation().toFile().toPath();
    private final org.eclipse.core.runtime.preferences.IEclipsePreferences preferences =
        InstanceScope.INSTANCE.getNode(RuntimeIdentity.BUNDLE_ID);
    private Combo project;
    private final Path userHome = Path.of(System.getProperty("user.home"));
    private ServerListsTab lists;
    private boolean migrateLists;
    private Table servers;
    private final Map<String,Source> winners = new LinkedHashMap<>();
    private record Row(Source source,String id) {}
    private final Map<Path,SettingsFile> files = new LinkedHashMap<>();
    private final Map<Path,ServerDocument> documents = new LinkedHashMap<>();
    private final java.util.Set<Path> dirty = new java.util.LinkedHashSet<>();
    private final List<Source> visible = new ArrayList<>();
    private Composite buttons;
    private WorkspaceOptions options;
    private TabFolder tabs;

    @Override public void init(IWorkbench workbench) { noDefaultButton(); }

    @Override protected Control createContents(Composite parent) {
        tabs=new TabFolder(parent,SWT.NONE);
        Composite panel = new Composite(tabs, SWT.NONE);
        TabItem serverTab=new TabItem(tabs,SWT.NONE);
        serverTab.setText("Серверы MCP"); serverTab.setControl(panel);
        panel.setLayout(new GridLayout(2, false));
        options=new WorkspaceOptions(tabs,workspace,this::setErrorMessage);
        project = options.project;
        project.add("Без проекта");
        int defaultProject = 0;
        for (IProject item : ResourcesPlugin.getWorkspace().getRoot().getProjects()) {
            if (item.isAccessible() && item.getLocation() != null) {
                projects.add(item.getLocation().toFile().toPath());
                project.add(item.getName());
                if (defaultProject == 0 && item.getFile("src/Configuration/Configuration.mdo").exists()) {
                    defaultProject = projects.size();
                }
            }
        }
        project.select(defaultProject);
        lists = new ServerListsTab(tabs, workspace, this::reload);
        loadLists();
        var tablePanel = new Composite(panel, SWT.NONE);
        tablePanel.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
        var columns = new TableColumnLayout(true);
        tablePanel.setLayout(columns);
        servers = new Table(tablePanel, SWT.BORDER | SWT.FULL_SELECTION | SWT.CHECK);
        servers.setHeaderVisible(true);
        var name = new TableColumn(servers, SWT.NONE);
        name.setText("Наименование");
        columns.setColumnData(name, new ColumnWeightData(30, 110));
        var priority = new TableColumn(servers, SWT.NONE);
        priority.setText("Приоритет");
        columns.setColumnData(priority, new ColumnPixelData(90));
        var fileColumn = new TableColumn(servers, SWT.NONE);
        fileColumn.setText("Файл");
        columns.setColumnData(fileColumn, new ColumnWeightData(70, 160));
        var status = new TableColumn(servers, SWT.NONE);
        status.setText("Действует сейчас");
        columns.setColumnData(status, new ColumnPixelData(185));
        buttons = new Composite(panel,SWT.NONE);
        var actionLayout = new GridLayout();
        actionLayout.marginWidth = actionLayout.marginHeight = 0;
        buttons.setLayout(actionLayout);
        buttons.setLayoutData(new GridData(SWT.FILL, SWT.TOP, false, false));
        button("Добавить",() -> edit(null));
        button("Изменить",() -> { if (selected()!=null) edit(selected()); });
        button("Удалить",() -> {
            Row row=selected();
            if (row!=null) {
                documents.get(row.source.path()).rows().remove(row.id);
                dirty.add(row.source.path());
                render();
            }
        });
        button("Открыть файл",this::openFile);
        button("Перечитать",() -> {
            if ((!dirty.isEmpty() || options.hasChanges() || lists.hasChanges()) && !org.eclipse.jface.dialogs.MessageDialog.openQuestion(getShell(),
                    "Перечитать файлы","Перечитать файлы настроек? Несохранённые изменения будут сброшены.")) return;
            dirty.clear();
            options.load();
            loadLists();
            reload();
        });
        servers.addListener(SWT.DefaultSelection,e -> { if(selected()!=null) edit(selected()); });
        servers.addListener(SWT.Selection,e -> {
            if (e.detail == SWT.CHECK && e.item instanceof TableItem item && item.getData() instanceof Row row) {
                var value=(tools.jackson.databind.node.ObjectNode)documents.get(row.source.path()).rows().get(row.id);
                value.put("enabled",item.getChecked());
                dirty.add(row.source.path());
                item.setText(STATUS_COLUMN, status(row.source, winners.get(row.id), item.getChecked()));
                if (row.source.equals(winners.get(row.id))) options.updateTools(row.id, activeServer(row.id, row.source));
            }
        });
        project.addListener(SWT.Selection, event -> updateTools());
        var display=tabs.getDisplay();
        java.util.function.Consumer<Path> listener=path->display.asyncExec(()->{
            if (!tabs.isDisposed() && (visible.stream().anyMatch(src->src.path().equals(path)) || options.path().equals(path)))
                showErrors();
        });
        ConfigurationErrors.listeners.add(listener);
        tabs.addDisposeListener(e->ConfigurationErrors.listeners.remove(listener));
        reload();
        return tabs;
    }

    private Path selectedProject() {
        int index = project.getSelectionIndex();
        return index > 0 ? projects.get(index - 1) : null;
    }

    private void loadLists() {
        ServerLists saved = options.serverLists();
        if (saved == null) saved = ServerLists.legacy(preferences.get("configPath", ""));
        migrateLists = saved.needsMigration();
        lists.load(saved.forWorkspace(userHome, projects));
    }

    private void openFile() {
        Row row = selected();
        Source source = row == null ? null : row.source;
        if (source == null) {
            var choose = new org.eclipse.ui.dialogs.ElementListSelectionDialog(getShell(), new org.eclipse.jface.viewers.LabelProvider() {
                @Override public String getText(Object element) { return ((Source) element).path().toString(); }
            });
            choose.setTitle("Открыть список серверов");
            choose.setElements(visible.toArray());
            if (choose.open() != org.eclipse.jface.window.Window.OK) return;
            source = (Source) choose.getFirstResult();
        }
        try {
            var file=files.get(source.path());
            if(file==null) SettingsFile.openServers(source.path());
            else file.createForEditor();
            var store=org.eclipse.core.filesystem.EFS.getLocalFileSystem().getStore(source.path().toUri());
            org.eclipse.ui.ide.IDE.openEditorOnFileStore(org.eclipse.ui.PlatformUI.getWorkbench().getActiveWorkbenchWindow().getActivePage(),store);
        } catch (Exception ex) { setErrorMessage("Ошибка открытия файла "+source.path()+" ("+ex.getClass().getSimpleName()+")"); }
    }

    private void button(String text,Runnable action) {
        var b=new Button(buttons,SWT.PUSH);
        b.setText(text);
        b.setLayoutData(new GridData(SWT.FILL, SWT.TOP, true, false));
        b.addListener(SWT.Selection,e -> action.run());
    }

    private Row selected() {
        return servers.getSelectionCount()==0 ? null : (Row)servers.getSelection()[0].getData();
    }

    private void edit(Row row) {
        if (!isValid()) return;
        if (visible.isEmpty()) {
            org.eclipse.jface.dialogs.MessageDialog.openInformation(getShell(), "Добавить сервер",
                "Сначала добавьте файл на вкладке «Файлы списков серверов».");
            return;
        }
        Map<String,ServerDocument> destinations=new LinkedHashMap<>();
        for (Source s:visible) destinations.put(s.path().toString(),documents.get(s.path()));
        var dialog=new ServerDialog(getShell(), row==null ? "" : row.id,
            row==null ? visible.get(0).path().toString() : row.source.path().toString(),
            row==null ? new JsonMapper().createObjectNode() : documents.get(row.source.path()).rows().get(row.id),destinations);
        if (dialog.open()!=org.eclipse.jface.window.Window.OK) return;
        Source dest=visible.stream().filter(s->s.path().toString().equals(dialog.file)).findFirst().orElseThrow();
        if (row!=null) documents.get(row.source.path()).rows().remove(row.id);
        documents.get(dest.path()).rows().put(dialog.id,dialog.definition);
        dirty.add(dest.path());
        if (row!=null) dirty.add(row.source.path());
        render();
    }

    private void reload() {
        visible.clear();
        setErrorMessage(null);
        setValid(true);
        try {
            for (Source source : lists.value().sources(new BridgeContext(workspace, null), userHome)) {
                addSource(source);
            }
        } catch (Exception ex) {
            setErrorMessage(ex instanceof java.nio.file.InvalidPathException ? "Проверьте путь к списку серверов"
                : "Ошибка конфигурации ("+ex.getClass().getSimpleName()+")");
            setValid(false);
            render();
            return;
        }
        showErrors();
        render();
    }

    private void showErrors() {
        for (var s:visible) { String msg=ConfigurationErrors.message(s.path()); if(msg!=null){ setErrorMessage(msg); return; } }
        setErrorMessage(ConfigurationErrors.message(options.path()));
    }

    private void addSource(Source configured) throws java.io.IOException {
        Path path = configured.path().toAbsolutePath().normalize();
        if (java.nio.file.Files.exists(path)) path = path.toRealPath();
        for (var it = visible.iterator(); it.hasNext();) {
            var existing = it.next();
            if (existing.path().equals(path) || (java.nio.file.Files.exists(path)
                    && java.nio.file.Files.exists(existing.path()) && java.nio.file.Files.isSameFile(existing.path(), path))) {
                path = existing.path();
                it.remove();
            }
        }
        visible.add(new Source(configured.scope(), path, configured.priority(), configured.required()));
        if (dirty.contains(path)) return;
        documents.remove(path);
        try {
            var file = SettingsFile.load(path);
            files.put(path, file);
            documents.put(path, file.servers());
            boolean missing = configured.required() && file.bytes() == null;
            ConfigurationErrors.report(configured.scope(), path, missing ? "missing" : null);
            if (missing) setValid(false);
        } catch (Exception ex) {
            ConfigurationErrors.report(configured.scope(), path, ConfigurationErrors.reason(ex));
            setValid(false);
        }
    }

    private String status(Source source, Source winner, boolean enabled) {
        if (!winner.equals(source)) return "Переопределён другим файлом";
        return enabled ? "Действует" : "Выключен";
    }

    private void render() {
        winners.clear();
        for (Source source : visible) {
            var document = documents.get(source.path());
            if (document != null) ConfigurationResolver.overlay(winners, document.rows(), (value, overridden) -> source);
        }
        servers.setRedraw(false);
        try {
            servers.removeAll();
            for (Source source : visible) {
                var document = documents.get(source.path());
                if (document == null) continue;
                document.rows().forEach((id, value) -> {
                    TableItem item = new TableItem(servers, SWT.NONE);
                    boolean enabled = ServerConfig.enabled(value);
                    item.setData(new Row(source, id));
                    item.setText(new String[] {id, ServerListsTab.label(source.priority()), source.path().toString(),
                        status(source, winners.get(id), enabled)});
                    item.setChecked(enabled);
                });
            }
        } finally {
            servers.setRedraw(true);
        }
        updateTools();
    }

    private void updateTools() {
        var active = new LinkedHashMap<String,ToolPermissions.Server>();
        winners.forEach((id, source) -> {
            var server = activeServer(id, source);
            if (server != null) active.put(id, server);
        });
        options.updateTools(active);
    }

    private ToolPermissions.Server activeServer(String id, Source source) {
        var value = documents.get(source.path()).rows().get(id);
        return ServerConfig.enabled(value)
            ? new ToolPermissions.Server(source.path(), value.deepCopy(), workspace, selectedProject()) : null;
    }

    @Override public boolean performOk() {
        if (!isValid()) return false;
        try {
            options.validateChanges(lists.value(), lists.hasChanges() || migrateLists);
            var changes=new LinkedHashMap<SettingsFile,ServerDocument>();
            for (Path path:dirty) changes.put(files.get(path),documents.get(path));
            ServerDocument.saveChanges(changes);
            dirty.clear();
            options.save();
            lists.saved();
            migrateLists = false;
            reload();
        } catch (Exception ex) {
            setErrorMessage(ex instanceof ServerConfig.InvalidConfig invalid ? "Проверьте поле "+invalid.field : "Ошибка сохранения ("+ex.getClass().getSimpleName()+")");
            return false;
        }
        return true;
    }
}

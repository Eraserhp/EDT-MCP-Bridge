package org.workmate.mcp.bridge;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.preferences.InstanceScope;
import org.eclipse.jface.preference.PreferencePage;
import org.eclipse.swt.SWT;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.*;
import org.eclipse.ui.IWorkbench;
import org.eclipse.ui.IWorkbenchPreferencePage;
import org.workmate.mcp.runtime.ConfigurationResolver;
import java.util.LinkedHashMap;
import java.util.Map;
import org.workmate.mcp.runtime.SettingsFile;
import org.workmate.mcp.runtime.ServerDocument;
import org.workmate.mcp.runtime.ServerConfig;
import tools.jackson.databind.json.JsonMapper;

public final class SettingsPage extends PreferencePage implements IWorkbenchPreferencePage {
    private final List<Path> projects = new ArrayList<>();
    private final Path workspace = ResourcesPlugin.getWorkspace().getRoot().getLocation().toFile().toPath();
    private final org.eclipse.core.runtime.preferences.IEclipsePreferences preferences =
        InstanceScope.INSTANCE.getNode(RuntimeIdentity.BUNDLE_ID);
    private Combo project;
    private Text configPath;
    private Table servers;

    private record Source(String level, Path path) {}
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
        panel.setLayout(new GridLayout(3, false));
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
        new Label(panel, SWT.NONE).setText("Отдельный файл (configPath)");
        configPath = new Text(panel, SWT.BORDER);
        configPath.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        configPath.setMessage("Выберите файл или введите путь");
        configPath.setText(preferences.get("configPath", ""));
        Button browse = new Button(panel, SWT.PUSH);
        browse.setText("Обзор…");
        browse.addListener(SWT.Selection, event -> {
            FileDialog dialog = new FileDialog(getShell(), SWT.OPEN);
            dialog.setText("Выбрать файл настроек MCP");
            dialog.setFilterNames(new String[] { "Файлы JSON (*.json)", "Все файлы (*)" });
            dialog.setFilterExtensions(new String[] { "*.json", "*" });
            dialog.setFilterIndex(0);
            String selectedPath = dialog.open();
            if (selectedPath != null) {
                configPath.setText(selectedPath);
            }
        });
        servers = new Table(panel, SWT.BORDER | SWT.FULL_SELECTION | SWT.CHECK);
        servers.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true, 3, 1));
        servers.setHeaderVisible(true);
        for (String title : List.of("Наименование", "Транспорт", "Уровень", "Файл", "Действует сейчас")) {
            new TableColumn(servers, SWT.NONE).setText(title);
        }
        buttons = new Composite(panel,SWT.NONE);
        buttons.setLayout(new org.eclipse.swt.layout.RowLayout());
        buttons.setLayoutData(new GridData(SWT.FILL,SWT.CENTER,true,false,3,1));
        button("Добавить",() -> edit(null));
        button("Изменить",() -> { if (selected()!=null) edit(selected()); });
        button("Удалить",() -> {
            Row row=selected();
            if (row!=null) {
                documents.get(row.source.path).rows().remove(row.id);
                dirty.add(row.source.path);
                render();
            }
        });
        button("Открыть файл",this::openFile);
        button("Перечитать",() -> {
            if ((!dirty.isEmpty() || options.hasChanges()) && !org.eclipse.jface.dialogs.MessageDialog.openQuestion(getShell(),
                    "Перечитать файлы","Перечитать файлы настроек? Несохранённые изменения будут сброшены.")) return;
            dirty.clear();
            options.load();
            reload();
        });
        servers.addListener(SWT.MouseDown,e -> {
            var item=servers.getItem(new org.eclipse.swt.graphics.Point(e.x,e.y));
            if (item!=null && item.getData() instanceof Row row && item.getBounds(2).contains(e.x,e.y))
                selectLevel(item,row);
        });
        servers.addListener(SWT.DefaultSelection,e -> { if(selected()!=null) edit(selected()); });
        servers.addListener(SWT.Selection,e -> {
            if (e.detail == SWT.CHECK && e.item instanceof TableItem item && item.getData() instanceof Row row) {
                var value=(tools.jackson.databind.node.ObjectNode)documents.get(row.source.path).rows().get(row.id);
                value.put("enabled",item.getChecked());
                dirty.add(row.source.path);
                render();
            }
        });
        project.addListener(SWT.Selection, event -> reload());
        configPath.addModifyListener(event -> reload());
        var display=tabs.getDisplay();
        java.util.function.Consumer<Path> listener=path->display.asyncExec(()->{
            if (!tabs.isDisposed() && (visible.stream().anyMatch(src->src.path.equals(path)) || options.path().equals(path)))
                showErrors();
        });
        ConfigurationErrors.listeners.add(listener);
        tabs.addDisposeListener(e->ConfigurationErrors.listeners.remove(listener));
        reload();
        return tabs;
    }

    private void selectLevel(TableItem item,Row row) {
        var box=new Combo(servers,SWT.READ_ONLY);
        box.setItems(visible.stream().map(Source::level).toArray(String[]::new));
        box.select(box.indexOf(row.source.level));
        var editor=new org.eclipse.swt.custom.TableEditor(servers);
        editor.grabHorizontal=true;
        editor.setEditor(box,item,2);
        box.addListener(SWT.Dispose,e -> editor.dispose());
        box.addListener(SWT.FocusOut,e -> { if (!box.isDisposed()) box.dispose(); });
        box.addListener(SWT.Selection,e -> {
            Source target=visible.get(box.getSelectionIndex());
            if (!target.equals(row.source)) {
                if (documents.get(target.path).rows().containsKey(row.id)) {
                    setErrorMessage("На этом уровне уже есть сервер с таким наименованием");
                } else {
                    documents.get(target.path).rows().put(row.id,documents.get(row.source.path).rows().remove(row.id));
                    dirty.add(target.path); dirty.add(row.source.path);
                    setErrorMessage(null);
                }
            }
            box.dispose(); render();
        });
        box.setFocus(); box.setListVisible(true);
    }

    private void openFile() {
        Source source = null;
        if (servers.getSelectionCount()>0) {
            var selected = servers.getSelection()[0];
            source = visible.stream().filter(s -> s.path.toString().equals(selected.getText(3))).findFirst().orElse(null);
        }
        if (source==null) {
            var choose=new org.eclipse.ui.dialogs.ElementListSelectionDialog(getShell(),new org.eclipse.jface.viewers.LabelProvider());
            choose.setTitle("Открыть файл уровня");
            choose.setElements(visible.stream().map(Source::level).toArray());
            if (choose.open()!=org.eclipse.jface.window.Window.OK) return;
            source=visible.stream().filter(s -> s.level.equals(choose.getFirstResult())).findFirst().orElseThrow();
        }
        try {
            var file=files.get(source.path);
            if(file==null) SettingsFile.openServers(source.path);
            else file.createForEditor();
            var store=org.eclipse.core.filesystem.EFS.getLocalFileSystem().getStore(source.path.toUri());
            org.eclipse.ui.ide.IDE.openEditorOnFileStore(org.eclipse.ui.PlatformUI.getWorkbench().getActiveWorkbenchWindow().getActivePage(),store);
        } catch (Exception ex) { setErrorMessage("Ошибка открытия файла "+source.path+" ("+ex.getClass().getSimpleName()+")"); }
    }

    private void button(String text,Runnable action) {
        var b=new Button(buttons,SWT.PUSH);
        b.setText(text);
        b.addListener(SWT.Selection,e -> action.run());
    }

    private Row selected() {
        return servers.getSelectionCount()==0 ? null : (Row)servers.getSelection()[0].getData();
    }

    private void edit(Row row) {
        if (!isValid() || visible.isEmpty()) return;
        Map<String,ServerDocument> levels=new LinkedHashMap<>();
        for (Source s:visible) levels.put(s.level,documents.get(s.path));
        var dialog=new ServerDialog(getShell(), row==null ? "" : row.id,
            row==null ? visible.get(0).level : row.source.level,
            row==null ? new JsonMapper().createObjectNode() : documents.get(row.source.path).rows().get(row.id),levels);
        if (dialog.open()!=org.eclipse.jface.window.Window.OK) return;
        Source dest=visible.stream().filter(s->s.level.equals(dialog.level)).findFirst().orElseThrow();
        if (row!=null) documents.get(row.source.path).rows().remove(row.id);
        documents.get(dest.path).rows().put(dialog.id,dialog.definition);
        dirty.add(dest.path);
        if (row!=null) dirty.add(row.source.path);
        render();
    }

    private void reload() {
        visible.clear();
        setErrorMessage(null);
        setValid(true);
        try {
            addSource("Пользовательский",ConfigurationResolver.serverList(Path.of(System.getProperty("user.home"))));
            if (project.getSelectionIndex()>0)
                addSource("Проектный",ConfigurationResolver.serverList(projects.get(project.getSelectionIndex()-1)));
            if (!configPath.getText().isEmpty()) addSource("Отдельный",workspace.resolve(configPath.getText()));
        } catch (Exception ex) {
            setErrorMessage("Ошибка конфигурации ("+ex.getClass().getSimpleName()+")");
            setValid(false);
            render();
            return;
        }
        showErrors();
        render();
    }

    private void showErrors() {
        for (var s:visible) { String msg=ConfigurationErrors.message(s.path); if(msg!=null){ setErrorMessage(msg); return; } }
        setErrorMessage(ConfigurationErrors.message(options.path()));
    }

    private void addSource(String level,Path path) throws java.io.IOException {
        path=path.toAbsolutePath().normalize();
        if (java.nio.file.Files.exists(path)) path=path.toRealPath();
        Source source=new Source(level,path);
        for (var it=visible.iterator();it.hasNext();) {
            var existing=it.next();
            if (existing.path.equals(path) || (java.nio.file.Files.exists(path)
                    && java.nio.file.Files.exists(existing.path) && java.nio.file.Files.isSameFile(existing.path,path))) {
                source=new Source(level,existing.path);
                path=existing.path;
                it.remove();
            }
        }
        visible.add(source);
        String scope=switch(level) {
            case "Пользовательский" -> "user";
            case "Проектный" -> "project";
            default -> "explicit";
        };
        if (!dirty.contains(path)) {
            documents.remove(path);
            try {
                var file=SettingsFile.load(path);
                files.put(path,file);
                documents.put(path,file.servers());
                ConfigurationErrors.report(scope,path,level.equals("Отдельный") && file.bytes()==null ? "missing" : null);
            } catch (Exception ex) {
                ConfigurationErrors.report(scope,path,ConfigurationErrors.reason(ex));
                setValid(false);
            }
        }
    }

    private void render() {
        servers.removeAll();
        Map<String,Source> winners=new LinkedHashMap<>();
        for (Source source:visible) {
            var document=documents.get(source.path);
            if (document!=null) ConfigurationResolver.overlay(winners,document.rows(),(value,overridden)->source);
        }
        for (Source s:visible) {
            var doc=documents.get(s.path);
            if (doc == null) continue;
            doc.rows().forEach((id,value)->{
                TableItem item=new TableItem(servers,SWT.NONE);
                item.setData(new Row(s,id));
                Source winner=winners.get(id);
                String status=winner.equals(s) ? (ServerConfig.enabled(value) ? "Действует" : "Выключен")
                    : winner.level.equals("Отдельный") ? "Переопределен отдельным файлом" : "Переопределен проектным файлом";
                item.setText(new String[]{id,value.has("command")?"stdio":"http",s.level,s.path.toString(),status});
                item.setChecked(ServerConfig.enabled(value));
            });
        }
        if (options!=null) {
            var active=new LinkedHashMap<String,ToolPermissions.Server>();
            winners.forEach((id,source)->{
                var value=documents.get(source.path).rows().get(id);
                if (ServerConfig.enabled(value)) active.put(id,new ToolPermissions.Server(source.path,value.deepCopy(),workspace,
                    project.getSelectionIndex()>0 ? projects.get(project.getSelectionIndex()-1) : null));
            });
            options.updateTools(active);
        }
        for(var col:servers.getColumns()) col.pack();
    }

    @Override public boolean performOk() {
        if (!isValid()) return false;
        try {
            options.validateChanges();
            var changes=new LinkedHashMap<SettingsFile,ServerDocument>();
            for (Path path:dirty) changes.put(files.get(path),documents.get(path));
            ServerDocument.saveChanges(changes);
            dirty.clear();
            options.save();
            reload();
        } catch (Exception ex) {
            setErrorMessage(ex instanceof ServerConfig.InvalidConfig invalid ? "Проверьте поле "+invalid.field : "Ошибка сохранения ("+ex.getClass().getSimpleName()+")");
            return false;
        }
        preferences.put("configPath", configPath.getText());
        try { preferences.flush(); return true; }
        catch (org.osgi.service.prefs.BackingStoreException ex) {
            setErrorMessage("Ошибка сохранения configPath");
            return false;
        }
    }
}

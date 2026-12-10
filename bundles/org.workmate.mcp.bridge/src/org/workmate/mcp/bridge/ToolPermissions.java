package org.workmate.mcp.bridge;

import java.nio.file.Path;
import java.util.*;
import java.util.List;
import org.eclipse.core.runtime.jobs.Job;
import org.eclipse.jface.dialogs.InputDialog;
import org.eclipse.swt.SWT;
import org.eclipse.swt.layout.*;
import org.eclipse.swt.widgets.*;
import org.workmate.mcp.runtime.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

final class ToolPermissions {
    record Server(Path file,JsonNode definition,Path workspace,Path project) {}
    private static final JsonMapper JSON=new JsonMapper();
    private final WorkspaceOptions options;
    private final Tree tree;
    private final Label description;
    private final Combo presets;
    private final Map<String,Server> servers = new LinkedHashMap<>();
    private final Map<String,TreeItem> roots = new LinkedHashMap<>();
    private final Map<String,List<String>> rules=new LinkedHashMap<>();
    private final Map<String,Map<String,List<String>>> named=new LinkedHashMap<>();

    ToolPermissions(TabFolder tabs,WorkspaceOptions options) {
        this.options=options;
        var tab=new TabItem(tabs,SWT.NONE);
        tab.setText("Разрешённые инструменты");
        var panel=new Composite(tabs,SWT.NONE);
        tab.setControl(panel); panel.setLayout(new GridLayout(2,false));
        presets=new Combo(panel,SWT.READ_ONLY);
        presets.setLayoutData(new GridData(SWT.FILL,SWT.CENTER,true,false));
        var save=new Button(panel,SWT.PUSH);save.setText("Сохранить пресет…");
        tree=new Tree(panel,SWT.BORDER|SWT.CHECK);
        tree.setLayoutData(new GridData(SWT.FILL,SWT.FILL,true,true,2,1));
        description=new Label(panel,SWT.WRAP);
        description.setLayoutData(new GridData(SWT.FILL,SWT.CENTER,true,false,2,1));
        tree.addListener(SWT.Expand,e->expand((TreeItem)e.item));
        tree.addListener(SWT.Selection,e->select((TreeItem)e.item,e.detail==SWT.CHECK));
        presets.addListener(SWT.Selection,e->{
            var preset=named.get(presets.getText());
            rules.clear();rules.putAll(preset);
            checks();options.changed();
        });
        save.addListener(SWT.Selection,e->{
            var dialog=new InputDialog(tree.getShell(),"Сохранить пресет","Имя пресета",presets.getText(),
                name->name.isBlank()?"Введите имя":null);
            if(dialog.open()!=org.eclipse.jface.window.Window.OK)return;
            named.put(dialog.getValue(),Map.copyOf(rules));
            presets.setItems(named.keySet().toArray(String[]::new));presets.select(presets.indexOf(dialog.getValue()));
            options.changed();
        });
    }

    void load(BridgeSettings settings) {
        rules.clear();rules.putAll(settings.allowedTools());
        named.clear();named.putAll(settings.toolPresets());
        presets.setItems(named.keySet().toArray(String[]::new));checks();
    }

    void store(ObjectNode document) {
        document.set("allowed_tools",JSON.valueToTree(rules));
        if(!named.isEmpty() || document.has("tool_presets")) document.set("tool_presets",JSON.valueToTree(named));
    }

    void update(Map<String,Server> current) {
        if (servers.equals(current)) return;
        tree.setRedraw(false);
        try {
            for (String id : List.copyOf(servers.keySet())) {
                if (!current.containsKey(id)) update(id, null);
            }
            current.forEach(this::update);
        } finally {
            tree.setRedraw(true);
        }
    }

    void update(String id, Server server) {
        if (Objects.equals(servers.get(id), server)) return;
        TreeItem previous = roots.remove(id);
        int index = tree.getItemCount();
        if (previous != null) {
            index = tree.indexOf(previous);
            for (TreeItem item : tree.getSelection()) {
                if (item == previous || item.getParentItem() == previous) description.setText("");
            }
            previous.dispose();
        }
        if (server == null) {
            servers.remove(id);
            return;
        }
        servers.put(id, server);
        var root = new TreeItem(tree, SWT.NONE, index);
        roots.put(id, root);
        root.setText(id);
        new TreeItem(root, SWT.NONE);
        checks(root);
    }

    private void expand(TreeItem root) {
        if(root.getParentItem()!=null || root.getData()!=null)return;
        String id=root.getText();Server server=servers.get(id);
        if(server==null)return;
        var settings=options.settings(); var display=tree.getDisplay();
        root.setData(Boolean.TRUE);
        Job job=Job.create("Загрузка инструментов "+id,monitor->{
            try {
                byte[] bytes=JSON.writeValueAsBytes(Map.of("servers",Map.of(id,server.definition)));
                var resolved=ServerConfig.parse(bytes,server.file,server.workspace,server.project,System.getenv()).get(id);
                var catalog=ServerRegistry.settingsCatalog(resolved,settings);
                display.asyncExec(()->{
                    if(root.isDisposed())return;
                    root.removeAll();
                    catalog.forEach((name,tool)->{
                        var item=new TreeItem(root,SWT.NONE);
                        item.setText(name);item.setData(tool.path("description").stringValue(""));
                    });
                    checks(root); root.setExpanded(true);
                });
            } catch(RuntimeException ex) {
                display.asyncExec(()->{if(!root.isDisposed()){root.setData(null);options.report("Ошибка загрузки инструментов "+id);}});
            }
        });
        job.setSystem(true);job.schedule();
    }

    private void checks() { roots.values().forEach(this::checks); }

    private void checks(TreeItem root) {
        var allowed = rules.get(root.getText());
        root.setChecked(allowed == null || !allowed.isEmpty());
        root.setGrayed(allowed != null && !allowed.isEmpty());
        for (var item : root.getItems()) {
            if (item.getData() != null) item.setChecked(allowed == null || allowed.contains(item.getText()));
        }
    }

    private void select(TreeItem item,boolean toggle) {
        var root=item.getParentItem();
        description.setText(root!=null && item.getData() instanceof String text ? text : "");
        if(!toggle)return;
        if(root==null) {
            if(item.getChecked())rules.remove(item.getText());
            else rules.put(item.getText(),List.of());
        } else {
            if(item.getData()==null)return;
            String id=root.getText();
            var allowed=new LinkedHashSet<String>();
            if(rules.containsKey(id))allowed.addAll(rules.get(id));
            else for(var child:root.getItems()) allowed.add(child.getText());
            if(item.getChecked())allowed.add(item.getText());else allowed.remove(item.getText());
            rules.put(id,List.copyOf(allowed));
        }
        checks(root == null ? item : root);
        options.changed();
    }
}

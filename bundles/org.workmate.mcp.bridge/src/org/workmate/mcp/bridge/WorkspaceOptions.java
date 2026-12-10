package org.workmate.mcp.bridge;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;
import org.eclipse.swt.SWT;
import org.eclipse.swt.layout.*;
import org.eclipse.swt.widgets.*;
import org.workmate.mcp.runtime.*;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

final class WorkspaceOptions {
    private static final JsonMapper JSON=new JsonMapper();
    private final Map<String,Text> numbers=new LinkedHashMap<>();
    private final Path path;
    private SettingsFile file;
    private ObjectNode values;
    private boolean changed;
    final Combo project;
    private ToolPermissions tools;
    private final Consumer<String> error;

    WorkspaceOptions(TabFolder tabs,Path workspace,Consumer<String> error) {
        this.error=error;
        path=workspace.resolve(".workmate/mcp-bridge.json");
        var tab=new TabItem(tabs,SWT.NONE);
        tab.setText("Настройки моста");
        var panel=new Composite(tabs,SWT.NONE);
        panel.setLayout(new GridLayout(2,false)); tab.setControl(panel);
        new Label(panel,SWT.NONE).setText("Проект EDT");
        project = new Combo(panel,SWT.DROP_DOWN | SWT.READ_ONLY);
        project.setToolTipText("Проект для подстановки переменной ${projectFolder} при загрузке дерева разрешённых инструментов.");
        field(panel,"discovery_timeout_seconds","Тайм-аут обнаружения, с");
        field(panel,"tool_timeout_seconds","Тайм-аут инструмента, с");
        field(panel,"inline_limit_bytes","Порог включения в ответ, байт");
        field(panel,"result_limit_bytes","Предельный размер результата, байт");
        field(panel,"retention_seconds","Срок хранения, с");
        tools=new ToolPermissions(tabs,this);
        load();
    }

    private void field(Composite parent,String key,String label) {
        new Label(parent,SWT.NONE).setText(label);
        Text field=new Text(parent,SWT.BORDER);
        var layout = new GridData(SWT.LEFT,SWT.CENTER,false,false);
        layout.widthHint = 100;
        field.setLayoutData(layout);
        numbers.put(key,field);
        field.addModifyListener(e->changed=true);
    }

    boolean hasChanges() { return changed; }

    void changed() { changed=true; }

    ServerLists serverLists() { return values == null ? null : settings().serverLists(); }

    void updateTools(String id, ToolPermissions.Server server) { tools.update(id, server); }

    void updateTools(Map<String,ToolPermissions.Server> servers) { tools.update(servers); }

    void report(String message) { error.accept(message); }

    BridgeSettings settings() { return BridgeSettings.parse(JSON.writeValueAsBytes(values)); }

    Path path() { return path; }

    void load() {
        try {
            file=SettingsFile.load(path);
            byte[] bytes=file.bytes();
            if (bytes==null) bytes=ConfigurationFiles.SETTINGS.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            var settings=BridgeSettings.parse(bytes);
            values=(ObjectNode)JSON.readTree(bytes);
            long[] current={settings.discoverySeconds(),settings.toolSeconds(),settings.inlineBytes(),
                settings.resultBytes(),settings.retentionSeconds()};
            int i=0;
            for (Text field:numbers.values()) field.setText(Long.toString(current[i++]));
            tools.load(settings);
            changed=false;
            ConfigurationErrors.report("workspace",path,null);
        } catch (Exception ex) {
            values=null;
            ConfigurationErrors.report("workspace",path,ConfigurationErrors.reason(ex));
            error.accept(ConfigurationErrors.message(path));
        }
    }

    void validateChanges(ServerLists lists, boolean listsChanged) throws java.io.IOException {
        if (values==null) throw new java.io.IOException("Invalid settings");
        if (!changed && !listsChanged) return;
        ObjectNode candidate=values.deepCopy();
        if (listsChanged) candidate.set("server_lists", JSON.valueToTree(lists.files()));
        changed = true;
        for(var entry:numbers.entrySet()) {
            try { candidate.put(entry.getKey(),Long.parseLong(entry.getValue().getText())); }
            catch(NumberFormatException ex) { throw new ServerConfig.InvalidConfig(entry.getKey(),"expected integer"); }
        }
        tools.store(candidate);
        BridgeSettings.parse(JSON.writeValueAsBytes(candidate));
        file.verify();
        values=candidate;
    }

    void save() throws java.io.IOException {
        if(!changed) return;
        file.save(JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(values));
        changed=false;
    }
}

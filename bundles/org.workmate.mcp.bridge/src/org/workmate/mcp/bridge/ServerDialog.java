package org.workmate.mcp.bridge;

import java.util.List;
import java.util.Map;
import org.eclipse.jface.dialogs.TitleAreaDialog;
import org.eclipse.swt.SWT;
import org.eclipse.swt.layout.*;
import org.eclipse.swt.widgets.*;
import org.workmate.mcp.runtime.ServerDocument;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

final class ServerDialog extends TitleAreaDialog {
    private static final JsonMapper JSON = new JsonMapper();
    private final String initialId, initialLevel;
    private final JsonNode initial;
    private final Map<String,ServerDocument> levels;
    String id, level;
    JsonNode definition;
    private Text name, address, headers, command, args, cwd, env;
    private Combo transport, target;
    private Button enabled;

    ServerDialog(Shell shell, String id, String level, JsonNode definition, Map<String,ServerDocument> levels) {
        super(shell);
        this.initialId = id;
        this.initialLevel = level;
        this.initial = definition;
        this.levels = levels;
    }

    private Text field(Composite parent, String label, String key, boolean structured) {
        new Label(parent,SWT.NONE).setText(label);
        Text text = new Text(parent,SWT.BORDER);
        var data = new GridData(SWT.FILL,SWT.CENTER,true,false);
        data.widthHint = 360;
        text.setLayoutData(data);
        if (initial.has(key)) text.setText(structured ? initial.get(key).toString() : initial.get(key).stringValue());
        return text;
    }

    private Combo combo(Composite parent, String label, String[] choices, String selected) {
        new Label(parent,SWT.NONE).setText(label);
        Combo box = new Combo(parent,SWT.READ_ONLY);
        box.setItems(choices);
        box.select(Math.max(0,box.indexOf(selected)));
        return box;
    }

    @Override protected Control createDialogArea(Composite parent) {
        Composite panel = (Composite)super.createDialogArea(parent);
        Composite fields = new Composite(panel,SWT.NONE);
        fields.setLayout(new GridLayout(2,false));
        fields.setLayoutData(new GridData(SWT.FILL,SWT.FILL,true,true));
        setTitle("Параметры MCP-сервера");
        name = field(fields,"ID","",false);
        name.setText(initialId);
        target = combo(fields,"Уровень",levels.keySet().toArray(String[]::new),initialLevel);
        transport = combo(fields,"Транспорт",new String[]{"http","stdio"},initial.has("command") ? "stdio" : "http");
        address = field(fields,"URL","url",false);
        headers = field(fields,"Заголовки (объект JSON)","headers",true);
        command = field(fields,"Команда","command",false);
        args = field(fields,"Аргументы (массив JSON)","args",true);
        cwd = field(fields,"Рабочий каталог","cwd",false);
        env = field(fields,"Переменные среды (объект JSON)","env",true);
        enabled = new Button(fields,SWT.CHECK);
        enabled.setText("Включён");
        enabled.setSelection(!initial.has("enabled") || initial.get("enabled").booleanValue());
        transport.addListener(SWT.Selection,e -> updateTransport());
        updateTransport();
        return panel;
    }

    private void updateTransport() {
        boolean http = transport.getSelectionIndex()==0;
        for (Text t : List.of(address,headers)) t.setEnabled(http);
        for (Text t : List.of(command,args,cwd,env)) t.setEnabled(!http);
    }

    @Override protected void okPressed() {
        try {
            id = name.getText();
            level = target.getText();
            if ((!id.equals(initialId) || !level.equals(initialLevel)) && levels.get(level).rows().containsKey(id)) {
                setErrorMessage("Этот ID уже занят на выбранном уровне");
                return;
            }
            var value = JSON.createObjectNode();
            value.put("type",transport.getText());
            value.put("enabled",enabled.getSelection());
            if (transport.getSelectionIndex()==0) {
                value.put("url",address.getText());
                if (!headers.getText().isBlank()) value.set("headers",JSON.readTree(headers.getText()));
            } else {
                value.put("command",command.getText());
                if (!cwd.getText().isEmpty()) value.put("cwd",cwd.getText());
                if (!env.getText().isBlank()) value.set("env",JSON.readTree(env.getText()));
                if (!args.getText().isBlank()) value.set("args",JSON.readTree(args.getText()));
            }
            var check = ServerDocument.empty();
            check.rows().put(id,value);
            check.serialize();
            definition = value;
            super.okPressed();
        } catch (RuntimeException ex) { setErrorMessage("Проверьте ID и параметры транспорта"); }
    }
}

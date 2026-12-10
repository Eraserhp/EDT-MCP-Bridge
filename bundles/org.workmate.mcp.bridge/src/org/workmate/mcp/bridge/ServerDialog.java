package org.workmate.mcp.bridge;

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
    private final String initialId, initialFile;
    private final JsonNode initial;
    private final Map<String,ServerDocument> files;
    String id, file;
    JsonNode definition;
    private Text name, description, address, headers, command, args, cwd, env;
    private Combo transport, target;
    private Button enabled;
    private Composite httpFields, stdioFields;

    ServerDialog(Shell shell, String id, String file, JsonNode definition, Map<String,ServerDocument> files) {
        super(shell);
        this.initialId = id;
        this.initialFile = file;
        this.initial = definition;
        this.files = files;
    }

    private Text field(Composite parent, String label, String key, boolean structured, String example, String hint) {
        new Label(parent,SWT.NONE).setText(label);
        Text text = new Text(parent,SWT.BORDER);
        var data = new GridData(SWT.FILL,SWT.CENTER,true,false);
        data.widthHint = 360;
        text.setLayoutData(data);
        text.setData("label",label);
        text.setMessage(example);
        text.setToolTipText(hint + " Например: " + example);
        if (initial.has(key)) text.setText(structured ? initial.get(key).toString() : initial.get(key).stringValue());
        return text;
    }

    private Combo combo(Composite parent, String label, String[] choices, String selected) {
        new Label(parent,SWT.NONE).setText(label);
        Combo box = new Combo(parent,SWT.READ_ONLY);
        box.setLayoutData(new GridData(SWT.LEFT,SWT.CENTER,false,false,2,1));
        box.setItems(choices);
        box.select(Math.max(0,box.indexOf(selected)));
        return box;
    }

    @Override protected Control createDialogArea(Composite parent) {
        Composite panel = (Composite)super.createDialogArea(parent);
        Composite fields = new Composite(panel,SWT.NONE);
        fields.setLayout(new GridLayout(3,false));
        fields.setLayoutData(new GridData(SWT.FILL,SWT.FILL,true,true));
        setTitle(initialId.isEmpty() ? "Добавить MCP-сервер" : "Изменить MCP-сервер");
        setMessage("Укажите наименование, выберите файл списка и заполните параметры подключения.");
        name = field(fields,"Наименование","",false,"my-server","Уникальное имя сервера в выбранном файле.");
        name.setText(initialId);
        enabled = new Button(fields,SWT.CHECK);
        enabled.setText("Включён");
        enabled.setToolTipText("Разрешить Напарнику подключаться к этому серверу.");
        enabled.setSelection(!initial.has("enabled") || initial.get("enabled").booleanValue());
        new Label(fields, SWT.NONE).setText("Описание");
        description = new Text(fields, SWT.BORDER | SWT.MULTI | SWT.WRAP | SWT.V_SCROLL);
        var descriptionLayout = new GridData(SWT.FILL, SWT.CENTER, true, false, 2, 1);
        descriptionLayout.widthHint = 360;
        descriptionLayout.heightHint = description.getLineHeight() * 3;
        description.setLayoutData(descriptionLayout);
        description.setToolTipText("Необязательно. Укажите, для каких задач предназначен сервер.");
        description.setText(initial.path("description").stringValue(""));
        target = combo(fields,"Файл списка",files.keySet().toArray(String[]::new),initialFile);
        var targetLayout = (GridData) target.getLayoutData();
        targetLayout.widthHint = 360;
        target.setToolTipText(target.getText());
        target.addListener(SWT.Selection, event -> target.setToolTipText(target.getText()));
        String http = "По URL (HTTP)";
        String stdio = "Запуск команды (stdio)";
        transport = combo(fields, "Подключение", new String[] {http, stdio}, initial.has("command") ? stdio : http);
        httpFields = transportFields(fields);
        address = field(httpFields,"URL","url",false,"https://example.org/mcp","Адрес MCP-сервера по HTTP или HTTPS.");
        headers = field(httpFields,"Заголовки","headers",true,"{\"X-Client\": \"workmate\"}",
            "Необязательно. Введите имена и значения HTTP-заголовков в формате JSON.");
        stdioFields = transportFields(fields);
        command = field(stdioFields,"Команда","command",false,"python","Имя или путь к исполняемому файлу без аргументов.");
        args = field(stdioFields,"Аргументы","args",true,"[\"-m\", \"my_mcp_server\"]",
            "Необязательно. Перечислите аргументы команды в порядке передачи, каждый как отдельный элемент массива JSON.");
        cwd = field(stdioFields,"Рабочий каталог","cwd",false,"${projectFolder}",
            "Необязательно. Укажите каталог, из которого будет запущена команда.");
        env = field(stdioFields,"Переменные среды","env",true,"{\"LOG_LEVEL\": \"info\"}",
            "Необязательно. Введите имена переменных и их значения в формате JSON.");
        transport.addListener(SWT.Selection,e -> {
            updateTransport();
            setErrorMessage(null);
            getShell().pack();
        });
        updateTransport();
        return panel;
    }

    private Composite transportFields(Composite parent) {
        Composite group = new Composite(parent,SWT.NONE);
        GridLayout layout = new GridLayout(2,false);
        layout.marginWidth = layout.marginHeight = 0;
        group.setLayout(layout);
        group.setLayoutData(new GridData(SWT.FILL,SWT.TOP,true,false,3,1));
        return group;
    }

    private void updateTransport() {
        boolean http = transport.getSelectionIndex()==0;
        ((GridData)httpFields.getLayoutData()).exclude = !http;
        ((GridData)stdioFields.getLayoutData()).exclude = http;
        httpFields.setVisible(http);
        stdioFields.setVisible(!http);
        httpFields.getParent().layout(true,true);
    }

    private static final class FieldError extends IllegalArgumentException {
        FieldError(String message) { super(message); }
    }

    private void structured(tools.jackson.databind.node.ObjectNode value, String key, Text input, boolean array) {
        if (input.getText().isBlank()) return;
        try {
            JsonNode parsed = JSON.reader().with(tools.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .readTree(input.getText());
            if (parsed == null || !(array ? parsed.isArray() : parsed.isObject())) throw new IllegalArgumentException();
            for (JsonNode child : parsed) if (!child.isString()) throw new IllegalArgumentException();
            value.set(key,parsed);
        } catch (RuntimeException ex) {
            input.setFocus();
            throw new FieldError("Проверьте поле «" + input.getData("label")
                + "». Пример: " + input.getMessage());
        }
    }

    @Override protected void okPressed() {
        try {
            id = name.getText();
            file = target.getText();
            if (id.isBlank()) { name.setFocus(); setErrorMessage("Введите наименование сервера."); return; }
            if ((!id.equals(initialId) || !file.equals(initialFile)) && files.get(file).rows().containsKey(id)) {
                setErrorMessage("В этом файле уже есть сервер с таким наименованием");
                return;
            }
            var value = JSON.createObjectNode();
            value.put("enabled",enabled.getSelection());
            String note = description.getText();
            if (!note.isBlank()) {
                String original = initial.path("description").stringValue("");
                // SWT uses the platform line delimiter for multiline text.
                String normalized = note.replace("\r\n", "\n").replace('\r', '\n');
                String normalizedOriginal = original.replace("\r\n", "\n").replace('\r', '\n');
                value.put("description", normalized.equals(normalizedOriginal) ? original : normalized);
            }
            if (transport.getSelectionIndex()==0) {
                if (address.getText().isBlank()) { address.setFocus(); setErrorMessage("Введите URL сервера."); return; }
                value.put("url",address.getText());
                structured(value,"headers",headers,false);
            } else {
                if (command.getText().isBlank()) { command.setFocus(); setErrorMessage("Введите команду запуска сервера."); return; }
                value.put("command",command.getText());
                if (!cwd.getText().isEmpty()) value.put("cwd",cwd.getText());
                structured(value,"env",env,false);
                structured(value,"args",args,true);
            }
            var check = ServerDocument.empty();
            check.rows().put(id,value);
            check.serialize();
            definition = value;
            super.okPressed();
        } catch (FieldError ex) {
            setErrorMessage(ex.getMessage());
        } catch (RuntimeException ex) {
            setErrorMessage("Проверьте наименование и параметры подключения.");
        }
    }
}

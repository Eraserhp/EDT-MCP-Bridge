package org.workmate.mcp.bridge;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.eclipse.jface.dialogs.MessageDialog;
import org.eclipse.jface.layout.TableColumnLayout;
import org.eclipse.jface.viewers.ColumnPixelData;
import org.eclipse.jface.viewers.ColumnWeightData;
import org.eclipse.swt.SWT;
import org.eclipse.swt.custom.TableEditor;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.*;
import org.workmate.mcp.runtime.ConfigurationFiles;
import org.workmate.mcp.runtime.ServerLists;
import org.workmate.mcp.runtime.ServerLists.Entry;
import org.workmate.mcp.runtime.ServerLists.Priority;

final class ServerListsTab {
    private static final String[] PRIORITIES = {"Низкий", "Средний", "Высокий"};
    private final Table table;
    private final Button remove;
    private final Path workspace;
    private final Runnable refresh;
    private final List<Entry> files = new ArrayList<>();
    private Combo priorityEditor;
    private boolean changed;

    ServerListsTab(TabFolder tabs, Path workspace, Runnable refresh) {
        this.workspace = workspace;
        this.refresh = refresh;
        var tab = new TabItem(tabs, SWT.NONE);
        tab.setText("Файлы списков серверов");
        var panel = new Composite(tabs, SWT.NONE);
        panel.setLayout(new GridLayout(2, false));
        tab.setControl(panel);
        var tablePanel = new Composite(panel, SWT.NONE);
        tablePanel.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
        var columns = new TableColumnLayout(true);
        tablePanel.setLayout(columns);
        table = new Table(tablePanel, SWT.BORDER | SWT.FULL_SELECTION);
        table.setHeaderVisible(true);
        table.setLinesVisible(true);
        var path = new TableColumn(table, SWT.NONE);
        path.setText("Путь");
        columns.setColumnData(path, new ColumnWeightData(100, 160));
        var priority = new TableColumn(table, SWT.NONE);
        priority.setText("Приоритет");
        columns.setColumnData(priority, new ColumnPixelData(110));
        var actions = new Composite(panel, SWT.NONE);
        var layout = new GridLayout();
        layout.marginWidth = layout.marginHeight = 0;
        actions.setLayout(layout);
        actions.setLayoutData(new GridData(SWT.FILL, SWT.TOP, false, false));
        button(actions, "Добавить", this::add);
        button(actions, "Создать", this::create);
        remove = button(actions, "Удалить", this::remove);
        remove.setEnabled(false);
        table.addListener(SWT.Selection, event -> remove.setEnabled(table.getSelectionIndex() >= 0));
        table.addListener(SWT.MouseDoubleClick, event -> {
            TableItem item = table.getItem(new org.eclipse.swt.graphics.Point(event.x, event.y));
            if (item != null && item.getBounds(1).contains(event.x, event.y)) editPriority(item);
        });
        table.addListener(SWT.KeyDown, event -> {
            if (event.keyCode == SWT.F2 && table.getSelectionIndex() >= 0) editPriority(table.getSelection()[0]);
        });
    }

    static String label(Priority priority) { return PRIORITIES[priority.ordinal()]; }

    private Button button(Composite parent, String title, Runnable action) {
        var button = new Button(parent, SWT.PUSH);
        button.setText(title);
        button.setLayoutData(new GridData(SWT.FILL, SWT.TOP, true, false));
        button.addListener(SWT.Selection, event -> action.run());
        return button;
    }

    void load(ServerLists lists) {
        closeEditor();
        files.clear();
        files.addAll(lists.files());
        table.removeAll();
        for (Entry entry : files) addRow(entry);
        remove.setEnabled(false);
        changed = false;
    }

    private void add() {
        String selected = fileDialog(SWT.OPEN, "Выбрать список MCP-серверов").open();
        if (selected != null) include(selected);
    }

    private void create() {
        var dialog = fileDialog(SWT.SAVE, "Сохранить новый список MCP-серверов");
        dialog.setFileName("mcp.json");
        String selected = dialog.open();
        if (selected == null) return;
        try {
            if (!ConfigurationFiles.createServerTemplate(workspace.resolve(selected))) {
                MessageDialog.openError(table.getShell(), "Создать список MCP-серверов",
                    "Файл уже существует. Чтобы подключить его, нажмите «Добавить».");
                return;
            }
        } catch (IOException | SecurityException ex) {
            MessageDialog.openError(table.getShell(), "Создать список MCP-серверов",
                "Не удалось создать файл " + selected + " (" + ex.getClass().getSimpleName() + ").");
            return;
        }
        include(selected);
    }

    private FileDialog fileDialog(int style, String title) {
        var dialog = new FileDialog(table.getShell(), style);
        dialog.setText(title);
        dialog.setFilterNames(new String[] {"Файлы JSON (*.json)", "Все файлы (*)"});
        dialog.setFilterExtensions(new String[] {"*.json", "*"});
        return dialog;
    }

    private void include(String selected) {
        Path path = workspace.resolve(selected).normalize();
        for (int i = 0; i < files.size(); i++) {
            if (workspace.resolve(files.get(i).path()).normalize().equals(path)) {
                select(i);
                refresh.run();
                return;
            }
        }
        var entry = new Entry(selected, Priority.HIGH);
        files.add(entry);
        addRow(entry);
        select(files.size() - 1);
        changed();
    }

    private void remove() {
        int index = table.getSelectionIndex();
        if (index < 0) return;
        closeEditor();
        files.remove(index);
        table.remove(index);
        if (files.isEmpty()) remove.setEnabled(false);
        else select(Math.min(index, files.size() - 1));
        changed();
    }

    private void select(int index) {
        table.setSelection(index);
        table.showSelection();
        remove.setEnabled(true);
    }

    private void addRow(Entry entry) {
        var item = new TableItem(table, SWT.NONE);
        item.setText(new String[] {entry.path(), label(entry.priority())});
    }

    private void editPriority(TableItem item) {
        closeEditor();
        int index = table.indexOf(item);
        Entry entry = files.get(index);
        var combo = new Combo(table, SWT.READ_ONLY);
        priorityEditor = combo;
        combo.setItems(PRIORITIES);
        combo.select(entry.priority().ordinal());
        var editor = new TableEditor(table);
        editor.grabHorizontal = editor.grabVertical = true;
        editor.setEditor(combo, item, 1);
        combo.addDisposeListener(event -> {
            editor.dispose();
            priorityEditor = null;
        });
        combo.addListener(SWT.FocusOut, event -> closeEditor());
        combo.addListener(SWT.Selection, event -> {
            Priority priority = Priority.values()[combo.getSelectionIndex()];
            closeEditor();
            if (priority != entry.priority()) {
                files.set(index, new Entry(entry.path(), priority));
                item.setText(1, label(priority));
                changed();
            }
        });
        combo.setFocus();
        combo.setListVisible(true);
    }

    private void closeEditor() {
        if (priorityEditor != null && !priorityEditor.isDisposed()) priorityEditor.dispose();
    }

    private void changed() {
        changed = true;
        refresh.run();
    }

    boolean hasChanges() { return changed; }
    void saved() { changed = false; }
    ServerLists value() { return new ServerLists(files); }
}

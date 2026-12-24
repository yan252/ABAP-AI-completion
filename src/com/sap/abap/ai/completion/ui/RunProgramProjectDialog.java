package com.sap.abap.ai.completion.ui;

import java.util.ArrayList;
import java.util.List;

import org.eclipse.core.resources.IProject;
import org.eclipse.jface.dialogs.Dialog;
import org.eclipse.swt.SWT;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Combo;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.Shell;

/**
 * F8 运行时弹出的 SAP 项目选择对话框。
 *
 * <p>下拉框只列出"服务地址与当前 SAP 项目相同"的 SAP 项目（可用同一个系统的
 * 另一个 Client 项目运行程序）。默认选中当前项目：</p>
 * <ul>
 *   <li>保持当前项目 → 使用当前连接标准运行（等同 ADT 原生 F8）；</li>
 *   <li>选择其它项目 → 使用该项目的连接运行程序。</li>
 * </ul>
 */
final class RunProgramProjectDialog extends Dialog {

    private final String programName;
    private final List<IProject> projects;
    private final String defaultProjectName;

    private Combo comboProject;
    private String selectedProjectName;

    RunProgramProjectDialog(Shell parentShell, String programName, List<IProject> projects,
            String defaultProjectName) {
        super(parentShell);
        this.programName = programName == null ? "" : programName;
        this.projects = projects == null ? new ArrayList<>() : projects;
        this.defaultProjectName = defaultProjectName == null ? "" : defaultProjectName;
        setShellStyle(getShellStyle() | SWT.RESIZE);
    }

    @Override
    protected void configureShell(Shell newShell) {
        super.configureShell(newShell);
        newShell.setText(Messages.get("runClient.dialog.title"));
    }

    @Override
    protected Control createDialogArea(Composite parent) {
        Composite area = (Composite) super.createDialogArea(parent);
        Composite composite = new Composite(area, SWT.NONE);
        composite.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
        composite.setLayout(new GridLayout(2, false));

        Label header = new Label(composite, SWT.WRAP);
        GridData headerData = new GridData(SWT.FILL, SWT.TOP, true, false);
        headerData.horizontalSpan = 2;
        headerData.widthHint = convertWidthInCharsToPixels(52);
        header.setLayoutData(headerData);
        header.setText(Messages.format("runClient.dialog.message", programName));

        Label projectLabel = new Label(composite, SWT.NONE);
        projectLabel.setText(Messages.get("runClient.field.project"));

        comboProject = new Combo(composite, SWT.DROP_DOWN | SWT.READ_ONLY);
        GridData comboData = new GridData(SWT.FILL, SWT.CENTER, true, false);
        comboData.widthHint = convertWidthInCharsToPixels(40);
        comboProject.setLayoutData(comboData);
        int defaultIndex = 0;
        for (int i = 0; i < projects.size(); i++) {
            String name = projects.get(i).getName();
            comboProject.add(name);
            if (name.equals(defaultProjectName)) {
                defaultIndex = i;
            }
        }
        if (!projects.isEmpty()) {
            comboProject.select(defaultIndex);
        }

        Label hint = new Label(composite, SWT.WRAP);
        GridData hintData = new GridData(SWT.FILL, SWT.TOP, true, false);
        hintData.horizontalSpan = 2;
        hintData.widthHint = convertWidthInCharsToPixels(52);
        hint.setLayoutData(hintData);
        hint.setText(Messages.get("runClient.dialog.hint"));

        return area;
    }

    @Override
    protected void okPressed() {
        int index = comboProject == null ? -1 : comboProject.getSelectionIndex();
        if (index < 0 || index >= projects.size()) {
            return;
        }
        selectedProjectName = projects.get(index).getName();
        super.okPressed();
    }

    /** 用户选择的项目名（对话框取消时为 null）。 */
    String getSelectedProjectName() {
        return selectedProjectName;
    }
}

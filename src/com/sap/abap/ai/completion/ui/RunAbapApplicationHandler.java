package com.sap.abap.ai.completion.ui;

import org.eclipse.core.commands.AbstractHandler;
import org.eclipse.core.commands.ExecutionEvent;
import org.eclipse.core.commands.ExecutionException;
import org.eclipse.ui.IEditorPart;
import org.eclipse.ui.handlers.HandlerUtil;

/**
 * ADT 运行命令（{@code com.sap.adt.sapgui.ui.runApplication.run}）的 handler。
 *
 * <p>F8 键绑定、工具栏 / 菜单的 Run 都会执行该命令。接管后：</p>
 * <ul>
 *   <li>ABAP 程序：先弹出连接信息对话框，Client 未改则调用 ADT 原生启动快捷键
 *       （与标准 F8 完全一致），Client 已改则用新登录信息在嵌入式 SAP GUI 中运行；</li>
 *   <li>其它对象：直接调用 ADT 原生启动快捷键，保持原行为。</li>
 * </ul>
 */
public class RunAbapApplicationHandler extends AbstractHandler {

    @Override
    public Object execute(ExecutionEvent event) throws ExecutionException {
        IEditorPart editor = HandlerUtil.getActiveEditor(event);
        AbapRunClientHook.handleRunCommand(editor);
        return null;
    }
}

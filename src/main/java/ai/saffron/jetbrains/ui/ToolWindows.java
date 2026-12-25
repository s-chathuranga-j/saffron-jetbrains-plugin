package ai.saffron.jetbrains.ui;

import com.intellij.openapi.wm.ToolWindowAnchor;
import com.intellij.openapi.wm.ToolWindowFactory;
import com.intellij.openapi.wm.ToolWindowManager;
import javax.swing.Icon;
import kotlin.Unit;

/**
 * Registers a tool window on the right through the platform's public method. In Java on purpose: that method is inline in
 * Kotlin, so a Kotlin caller ends up calling the platform-only one inside it, which the plugin verifier refuses.
 */
final class ToolWindows {
    private ToolWindows() {}

    static void register(ToolWindowManager manager, String id, Icon icon, ToolWindowFactory factory) {
        manager.registerToolWindow(id, task -> {
            task.anchor = ToolWindowAnchor.RIGHT;
            task.icon = icon;
            task.stripeTitle = () -> id;
            task.contentFactory = factory;
            // As plugin.xml declares it: the tabs are the tool window's, not closable.
            task.canCloseContent = false;
            return Unit.INSTANCE;
        });
    }
}

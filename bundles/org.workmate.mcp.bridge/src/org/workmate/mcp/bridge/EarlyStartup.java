package org.workmate.mcp.bridge;

import org.eclipse.ui.IStartup;

public final class EarlyStartup implements IStartup {
    @Override public void earlyStartup() { BridgePlugin.requestStartup(); }
}

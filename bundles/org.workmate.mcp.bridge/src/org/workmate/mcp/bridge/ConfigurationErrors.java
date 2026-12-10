package org.workmate.mcp.bridge;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import org.eclipse.core.runtime.*;

final class ConfigurationErrors {
    private static final HashMap<Path,String> active=new HashMap<>();
    static final CopyOnWriteArrayList<Consumer<Path>> listeners=new CopyOnWriteArrayList<>();

    static synchronized void report(String scope,Path path,String reason) {
        path=path.toAbsolutePath().normalize();
        String detail=reason==null ? null : scope+" / "+reason;
        String previous=detail==null ? active.remove(path) : active.put(path,detail);
        if(java.util.Objects.equals(previous,detail))return;
        if(reason!=null) Platform.getLog(Platform.getBundle(RuntimeIdentity.BUNDLE_ID)).log(
            new Status(IStatus.ERROR,RuntimeIdentity.BUNDLE_ID,message(path)));
        for(var listener:listeners) listener.accept(path);
    }

    static synchronized String message(Path path) {
        String reason=active.get(path.toAbsolutePath().normalize());
        return reason==null ? null : "Ошибка конфигурации "+path+" ("+reason+")";
    }

    static String reason(Exception ex) {
        if(ex instanceof java.nio.file.AccessDeniedException)return "access_denied";
        if(ex instanceof java.nio.file.NoSuchFileException)return "missing";
        if(ex instanceof java.io.IOException)return "io_error";
        return ex instanceof org.workmate.mcp.runtime.ServerConfig.InvalidConfig invalid ? invalid.reasonCode : "invalid_configuration";
    }
}

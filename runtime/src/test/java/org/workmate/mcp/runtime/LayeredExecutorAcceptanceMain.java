package org.workmate.mcp.runtime;

import java.nio.file.*;
import java.nio.charset.Charset;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Native CLI acceptance, distinct from a Naparnik chat return_value. */
public final class LayeredExecutorAcceptanceMain {
    static final Path executable=Path.of(System.getProperty("user.home"),".workmate/Executor/bin/executor-x.exe");
    static Path script, home;
    static String run(Path cwd,String method,String...args) throws Exception {
        String javaCommand=System.getProperty("workmate.executor.java");
        var command=new ArrayList<String>();
        if(javaCommand==null) {
            command.addAll(List.of(executable.toString(),"-Dfile.encoding=UTF-8","-Duser.home="+home,
                "-Dexecutor.location="+executable.getParent().getParent()));
        } else {
            Path dist=Path.of(System.getProperty("user.home"),".workmate","executor");
            command.addAll(List.of(javaCommand,"--add-opens","java.base/java.lang=ALL-UNNAMED","--add-opens",
                "java.base/java.nio=ALL-UNNAMED","-Dfile.encoding=UTF-8","-Duser.home="+home,
                "-Dexecutor.location="+dist,"-Dlogs.root="+home,"-Dlogback.configurationFile="+dist.resolve("config/logback.xml"),
                "-cp",dist.resolve("lib")+java.io.File.separator+"*","com.e1c.g5rt.executor.boot.ExecutorBootstrap"));
        }
        command.add(script+"::"+method);
        command.addAll(List.of(args));
        var process=new ProcessBuilder(command).directory(cwd.toFile()).start();
        var out=java.util.concurrent.CompletableFuture.supplyAsync(()->{
            try { return process.getInputStream().readAllBytes(); } catch(Exception ex) {throw new RuntimeException(ex);}
        });
        var err=java.util.concurrent.CompletableFuture.supplyAsync(()->{
            try { return process.getErrorStream().readAllBytes(); } catch(Exception ex) {throw new RuntimeException(ex);}
        });
        if(!process.waitFor(30,TimeUnit.SECONDS)) {process.destroyForcibly();throw new AssertionError("Executor timeout");}
        String text=new String(out.get(),Charset.forName(javaCommand==null?"windows-1251":"UTF-8"));
        if(process.exitValue()!=0) throw new AssertionError(text+new String(err.get(),Charset.forName(javaCommand==null?"windows-1251":"UTF-8")));
        return text;
    }
    static void require(boolean b,String message) {if(!b)throw new AssertionError(message);}
    static String encoded(String action,Map<String,Object> payload,BridgeContext context) {
        var envelope=new LinkedHashMap<String,Object>(Map.of("action",action,"payload",payload));
        if(context!=null)envelope.put("context",context.view());
        return Base64.getEncoder().encodeToString(FixtureProtocol.JSON.writeValueAsBytes(envelope));
    }
    public static void main(String[]args) throws Exception {
        Path root=Files.createTempDirectory("workmate-layered-native-").toRealPath();
        script=root.resolve("mcp_bridge.sbsl");Files.copy(Path.of(args[0]),script);
        home=Files.createDirectory(root.resolve("home"));
        Path a=Files.createDirectory(root.resolve("workspace-A")),b=Files.createDirectory(root.resolve("workspace-B"));
        Path project=Files.createDirectory(root.resolve("внешний проект_1")),nested=Files.createDirectory(project.resolve("src"));
        Path unrelated=Files.createDirectory(root.resolve("unrelated"));
        Path sa=a.resolve(".metadata/.plugins/org.workmate.mcp.bridge"),sb=b.resolve(".metadata/.plugins/org.workmate.mcp.bridge");
        try(var fixture=new HttpFixture("native")) {
            var server=Map.of("url",fixture.uri().toString());
            Files.write(Files.createDirectories(home.resolve(".workmate")).resolve("mcp.json"),
                FixtureProtocol.JSON.writeValueAsBytes(Map.of("servers",Map.of("userOnly",server,"native",server))));
            Files.write(Files.createDirectories(project.resolve(".workmate")).resolve("mcp.json"),
                FixtureProtocol.JSON.writeValueAsBytes(Map.of("servers",Map.of("projectOnly",server,"native",server))));
            Path explicit=a.resolve("chosen.json");
            Files.write(explicit,FixtureProtocol.JSON.writeValueAsBytes(Map.of("servers",Map.of("fileOnly",server,"native",server))));
            try(var service=new LocalService(a,sa,explicit,OperationScheduler.forTests(),home,()->List.of(project))) {
                require(run(a,"Health").contains("ready=true"),"workspace health");
                String health=run(nested,"Health");
                require(health.contains("project_directory="+project),"external nested project: "+health);
                require(run(project,"Configuration").contains("paths="),"diagnostic contains checked paths");
                String servers=run(project,"Servers");
                for(String marker:List.of("source_scope=explicit","userOnly","projectOnly","fileOnly"))
                    require(servers.contains(marker),"merged list: "+marker);
                require(run(nested,"Describe","native","echo").contains("inputSchema="),"describe");
                require(run(unrelated,"Health").contains("workspace_context_required"),"unrelated cwd");
                String id=UUID.randomUUID().toString();
                var context=new BridgeContext(a,project);
                String payload=encoded("tools.start",Map.of("operation_id",id,"server_id","native","tool_name","echo",
                    "arguments_json","{\"path\":\"D:\\\\Пример\\\\MCP\\\\_Каталог\"}"),context);
                require(run(unrelated,"RequestBase64",payload).contains("ok=true"),"explicit start");
                long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);String result="";
                while(System.nanoTime()<until) {
                    result=run(a,"Get",id);if(result.contains("state=completed"))break;
                }
                require(result.contains("state=completed")&&result.contains("project_directory="+project),"poll original context");
                require(run(unrelated,"RequestBase64",payload).contains("state=completed"),"dedupe");
                require(run(a,"Cancel",id).contains("state=completed"),"cancel lookup keeps original operation");
                require(fixture.calls.get()==1,"exactly one call");
                Path indexDir=home.resolve(".workmate/mcp-bridge/instances");
                var acl=Files.getFileAttributeView(indexDir,java.nio.file.attribute.AclFileAttributeView.class);
                if(acl!=null) {
                    var original=acl.getAcl();
                    try {
                        var deny=java.nio.file.attribute.AclEntry.newBuilder().setType(java.nio.file.attribute.AclEntryType.DENY)
                            .setPrincipal(acl.getOwner()).setPermissions(java.nio.file.attribute.AclEntryPermission.LIST_DIRECTORY).build();
                        var entries=new ArrayList<java.nio.file.attribute.AclEntry>();entries.add(deny);entries.addAll(original);acl.setAcl(entries);
                        String blocked=run(project,"Health");
                        require(blocked.contains("instance_index_unavailable"),"index permission error: "+blocked);
                    } finally {acl.setAcl(original);}
                }
                Path request=root.resolve("request.json");
                Files.write(request,FixtureProtocol.JSON.writeValueAsBytes(Map.of("action","configuration.inspect","payload",Map.of(),"context",context.view())));
                require(run(unrelated,"RequestFile",request.toString()).contains("project_directory="+project),"request file context");
                try(var second=new LocalService(b,sb,null,OperationScheduler.forTests(),home,()->List.of(project))) {
                    require(run(project,"Health").contains("workspace_ambiguous"),"ambiguous live instances");
                    require(run(project,"RequestBase64",encoded("health",Map.of(),context)).contains("workspace="+a),"explicit workspace");
                }
                require(run(project,"Health").contains("ready=true"),"other instance survived shutdown");
                Path stale=home.resolve(".workmate/mcp-bridge/instances/stale.json");
                Files.write(stale,FixtureProtocol.JSON.writeValueAsBytes(Map.of("workspace",a.toString(),"instance_id","stale",
                    "projects",List.of(project.toString()),"descriptor_path",root.resolve("missing.json").toString())));
                require(run(project,"Health").contains("ready=true"),"stale does not mask live");
            }
        }
        System.out.println("LAYERED_EXECUTOR_ACCEPTANCE_OK external_project subdirectory explicit_context ambiguity stale dedupe");
    }
}

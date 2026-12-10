package org.workmate.mcp.runtime;

import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.util.*;
import tools.jackson.databind.JsonNode;

/** Checks old -> new -> old runtime without touching an installed EDT. */
public final class LayeredRollbackAcceptanceMain {
    static Path workspace,state;
    static JsonNode rpc(String action,Map<String,Object> payload) throws Exception {
        var descriptor=FixtureProtocol.JSON.readTree(Files.readAllBytes(state.resolve("connection.json")));
        var request=HttpRequest.newBuilder(URI.create(descriptor.path("endpoint").stringValue()))
            .header("Authorization","Bearer "+descriptor.path("token").stringValue())
            .POST(HttpRequest.BodyPublishers.ofByteArray(FixtureProtocol.JSON.writeValueAsBytes(
                Map.of("api_version",1,"action",action,"payload",payload)))).build();
        return FixtureProtocol.JSON.readTree(HttpClient.newHttpClient().send(request,HttpResponse.BodyHandlers.ofByteArray()).body());
    }
    static AutoCloseable legacy(ClassLoader loader) throws Exception {
        Thread thread=Thread.currentThread();ClassLoader previous=thread.getContextClassLoader();
        try {
            thread.setContextClassLoader(loader);
            return (AutoCloseable)loader.loadClass("org.workmate.mcp.runtime.LocalService")
                .getConstructor(Path.class,Path.class).newInstance(workspace,state);
        } finally {thread.setContextClassLoader(previous);}
    }
    static void require(boolean condition,String message) {if(!condition)throw new AssertionError(message);}
    public static void main(String[]args) throws Exception {
        workspace=Files.createTempDirectory("workmate-layered-rollback-").toRealPath();state=workspace.resolve("state");
        Path config=workspace.resolve("mcp.json");
        String id=UUID.randomUUID().toString();
        Map<String,Object> payload=Map.of("operation_id",id,"server_id","legacy","tool_name","echo","arguments_json","{}");
        try(var fixture=new HttpFixture("rollback");
            var loader=new URLClassLoader(new URL[]{Path.of(args[0]).toUri().toURL()},ClassLoader.getPlatformClassLoader())) {
            Files.write(config,FixtureProtocol.JSON.writeValueAsBytes(Map.of("servers",Map.of("legacy",Map.of("url",fixture.uri().toString())))));
            byte[] original=Files.readAllBytes(config);
            try(var service=legacy(loader)) {
                require(rpc("tools.start",payload).path("ok").booleanValue(),"legacy start");
                long until=System.nanoTime()+5_000_000_000L;
                while(!rpc("operations.get",Map.of("operation_id",id)).path("data").path("state").stringValue().equals("completed")&&System.nanoTime()<until)Thread.sleep(10);
                require(fixture.calls.get()==1,"one legacy effect");
            }
            try(var service=new LocalService(workspace,state,config)) {
                require(rpc("tools.start",payload).path("data").path("state").stringValue().equals("completed"),"new runtime preserves legacy repeat");
                require(fixture.calls.get()==1,"no replay on update");
                require(Arrays.equals(original,Files.readAllBytes(config)),"config unchanged on update");
            }
            try(var service=legacy(loader)) {
                require(rpc("tools.start",payload).path("data").path("state").stringValue().equals("completed"),"legacy runtime preserves legacy repeat after rollback");
                require(fixture.calls.get()==1,"no replay on rollback");
                require(Arrays.equals(original,Files.readAllBytes(config)),"config unchanged on rollback");
            }
        }
        System.out.println("LAYERED_ROLLBACK_ACCEPTANCE_OK legacy_journal config_bytes no_replay");
    }
}

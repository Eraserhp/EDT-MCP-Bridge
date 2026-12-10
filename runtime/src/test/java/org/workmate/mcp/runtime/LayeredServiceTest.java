package org.workmate.mcp.runtime;

import static org.junit.jupiter.api.Assertions.*;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class LayeredServiceTest {
    @TempDir Path root;
    final JsonMapper json=new JsonMapper();
    Path dir(String name) throws Exception { return Files.createDirectory(root.resolve(name)); }
    JsonNode rpc(Path state, String action, Map<String,Object> payload, Map<String,Object> context) throws Exception {
        var descriptor=json.readTree(Files.readAllBytes(state.resolve("connection.json")));
        var envelope=new LinkedHashMap<String,Object>(Map.of("api_version",1,"action",action,"payload",payload));
        if(context!=null) envelope.put("context",context);
        var request=HttpRequest.newBuilder(URI.create(descriptor.path("endpoint").stringValue()))
            .timeout(Duration.ofSeconds(5)).header("Authorization","Bearer "+descriptor.path("token").stringValue())
            .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(envelope))).build();
        return json.readTree(HttpClient.newHttpClient().send(request,HttpResponse.BodyHandlers.ofByteArray()).body());
    }
    @Test void disabledProjectOverridesCachedUserCatalog() throws Exception {
        Path home=dir("home"), workspace=dir("workspace"), project=dir("project");
        Path user=ConfigurationResolver.serverList(home), local=ConfigurationResolver.serverList(project);
        Files.createDirectories(user.getParent());
        Files.createDirectories(local.getParent());
        try (var fixture=new HttpFixture("user");
             var registry=new ServerRegistry(workspace,null,home,()->List.of(project))) {
            var context=new BridgeContext(workspace,project);
            Files.write(user,json.writeValueAsBytes(Map.of("servers",Map.of("s",Map.of("url",fixture.uri().toString())))));
            registry.tools(context,"s",false);
            Files.write(local,json.writeValueAsBytes(Map.of("servers",Map.of("s",Map.of("command","${env:UNDEFINED}","enabled",false)))));
            assertTrue(registry.servers(context).isEmpty());
            assertEquals("server_not_found",assertThrows(ServerRegistry.Fault.class,()->registry.tools(context,"s",false)).code);
            assertEquals("server_not_found",assertThrows(ServerRegistry.Fault.class,()->registry.call(registry.snapshot(context),"s","echo",Map.of())).code);
            assertEquals(1,registry.servers().size());
        }
    }
    @Test void apiStaysAvailableWithInvalidSettingsAndRejectsUnknownProjects() throws Exception {
        Path home=dir("home"),workspace=dir("workspace"),project=dir("external"),state=workspace.resolve("state");
        Files.writeString(Files.createDirectories(home.resolve(".workmate")).resolve("mcp.json"),"{broken SECRET_PRIVATE");
        try(var service=new LocalService(workspace,state,null,OperationScheduler.forTests(),home,()->List.of(project))) {
            var health=rpc(state,"health",Map.of(),null);
            assertTrue(health.path("data").path("ready").booleanValue());
            assertFalse(health.path("data").path("configuration_ready").booleanValue());
            String workspaceId=json.readTree(Files.readAllBytes(state.resolve("connection.json"))).path("workspace").stringValue();
            var diagnostic=rpc(state,"configuration.inspect",Map.of(),Map.of("workspace",workspaceId,"project_directory",project.toString()));
            assertTrue(diagnostic.path("data").path("paths").isArray(),diagnostic::toString);
            assertFalse(diagnostic.toString().contains("SECRET_PRIVATE"));
            assertEquals("project_context_unavailable",rpc(state,"servers.list",Map.of(),
                Map.of("workspace",workspaceId,"project_directory",root.resolve("unknown").toString()))
                .path("error").path("code").stringValue());
            Files.writeString(Files.createDirectories(home.resolve(".workmate")).resolve("mcp.json"),"{\"mcpServers\":{}}");
            Files.writeString(workspace.resolve(".workmate/mcp-bridge.json"),"{bad");
            assertFalse(rpc(state,"health",Map.of(),null).path("data").path("configuration_ready").booleanValue());
        }
    }
    @Test void instanceIndexIsPrivateTokenFreeUpdatesAndRemovesOnlyOwnEntry() throws Exception {
        Path home=dir("home"), a=dir("A"),b=dir("B"),project=dir("external");
        var projects=new java.util.concurrent.CopyOnWriteArrayList<Path>();
        Path index=home.resolve(".workmate/mcp-bridge/instances");
        try(var first=new LocalService(a,a.resolve("state"),null,OperationScheduler.forTests(),home,()->projects);
            var second=new LocalService(b,b.resolve("state"),null,OperationScheduler.forTests(),home,List::of)) {
            try(var files=Files.list(index)) { assertEquals(2,files.count()); }
            projects.add(project); first.publishIndex();
            try(var files=Files.list(index)) {
                for(Path file:files.toList()) {
                    var value=json.readTree(Files.readAllBytes(file));
                    assertFalse(value.has("token"));assertFalse(value.has("endpoint"));
                    if(value.path("workspace").stringValue().equals(a.toRealPath().toString()))
                        assertEquals(project.toString(),value.path("projects").get(0).stringValue());
                }
            }
            first.close();
            try(var files=Files.list(index)) { assertEquals(1,files.count()); }
            assertTrue(rpc(b.resolve("state"),"health",Map.of(),null).path("data").path("ready").booleanValue());
        }
        try(var files=Files.list(index)) { assertEquals(0,files.count()); }
    }
    @Test void operationsBindProjectAndLegacyJournalRemainsReadable() throws Exception {
        Path home=dir("home"),workspace=dir("workspace"),a=dir("A"),b=dir("B");
        try(var fixture=new HttpFixture("A");
            var registry=new ServerRegistry(workspace,null,home,()->List.of(a,b));
            var journal=new OperationJournal(workspace.resolve("operations"));
            var runner=new OperationRunner(registry,journal,OperationScheduler.forTests())) {
            Files.write(Files.createDirectories(home.resolve(".workmate")).resolve("mcp.json"),json.writeValueAsBytes(Map.of("mcpServers",Map.of("s",Map.of("url",fixture.uri().toString())))));
            var ca=new BridgeContext(workspace,a); var cb=new BridgeContext(workspace,b);
            String id=UUID.randomUUID().toString(); JsonNode arguments=json.readTree("{}");
            runner.start(id,"s","echo",arguments,ca);
            assertEquals("operation_conflict",assertThrows(ServerRegistry.Fault.class,
                ()->runner.start(id,"s","echo",arguments,cb)).code);
            long deadline=System.nanoTime()+5_000_000_000L;
            while(!runner.get(id).path("state").stringValue().equals("completed") && System.nanoTime()<deadline) Thread.sleep(10);
            assertEquals("completed",runner.get(id).path("state").stringValue());
            assertEquals(a.toString(),runner.get(id).path("context").path("project_directory").stringValue());
            Files.writeString(Files.createDirectories(home.resolve(".workmate")).resolve("mcp.json"),"invalid");
            runner.start(id,"s","echo",arguments,ca);
            assertEquals(1,fixture.calls.get());
            String legacyId=UUID.randomUUID().toString();
            var settings=new BridgeSettings(5,5,32768,10485760,604800,Map.of());
            journal.accept(legacyId,"s","echo",CanonicalRequest.fingerprint("s","echo",arguments),settings);
            assertEquals(legacyId,runner.start(legacyId,"s","echo",arguments).path("operation_id").stringValue());
            assertThrows(ServerRegistry.Fault.class,()->runner.start(legacyId,"s","echo",arguments,ca));
            assertEquals(1,fixture.calls.get());
        }
    }
    @Test void closingProjectReleasesOwnedStdioProcess() throws Exception {
        Path home=dir("home"),workspace=dir("workspace"),project=dir("external");
        var projects=new java.util.concurrent.CopyOnWriteArrayList<Path>(List.of(project));
        String javaExecutable=Path.of(System.getProperty("java.home"),"bin","java.exe").toString();
        Files.write(Files.createDirectories(project.resolve(".workmate")).resolve("mcp.json"),json.writeValueAsBytes(Map.of("mcpServers",Map.of("stdio",
            Map.of("command",javaExecutable,"args",List.of("-cp",System.getProperty("java.class.path"),
                StdioFixtureMain.class.getName(),"2025-11-25"))))));
        try(var registry=new ServerRegistry(workspace,null,home,()->projects)) {
            var result=registry.call(registry.snapshot(new BridgeContext(workspace,project)),"stdio","echo",Map.of());
            long pid=result.path("vendor_extension").path("pid").longValue();
            assertTrue(ProcessHandle.of(pid).orElseThrow().isAlive());
            projects.clear();registry.projectsChanged();
            long until=System.nanoTime()+5_000_000_000L;
            while(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)&&System.nanoTime()<until)Thread.sleep(10);
            assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false));
            assertEquals("project_context_unavailable",assertThrows(ServerRegistry.Fault.class,
                ()->registry.snapshot(new BridgeContext(workspace,project))).code);
        }
    }

}

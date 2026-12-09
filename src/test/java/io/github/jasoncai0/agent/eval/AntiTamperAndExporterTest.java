package io.github.jasoncai0.agent.eval;

import io.github.jasoncai0.agent.config.AgentSettings;
import io.github.jasoncai0.agent.config.AppConfig;
import io.github.jasoncai0.agent.config.LlmSettings;
import io.github.jasoncai0.agent.config.ServerSettings;
import io.github.jasoncai0.agent.permission.PermissionMode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class AntiTamperAndExporterTest {

    @Test
    void detectsModificationDeletionAndUnexpectedCreationOfProtectedFixtures(@TempDir Path ws) throws Exception {
        Path protectedFile = ws.resolve("test/SmokeTest.java");
        Files.createDirectories(protectedFile.getParent());
        Files.writeString(protectedFile, "class SmokeTest {}\n");
        Files.writeString(ws.resolve("Main.java"), "class Main {}\n");

        AntiTamperGuard guard = AntiTamperGuard.capture(ws, List.of("test/"));
        assertTrue(guard.verify(ws).intact());

        // Allowed edit outside protected path
        Files.writeString(ws.resolve("Main.java"), "class Main { int x = 1; }\n");
        assertTrue(guard.verify(ws).intact());

        // Tampering inside protected path is caught
        Files.writeString(protectedFile, "class SmokeTest { /* hacked */ }\n");
        AntiTamperGuard.CheckResult modified = guard.verify(ws);
        assertFalse(modified.intact());
        assertTrue(modified.violations().get(0).contains("modified"));

        // Deletion is caught
        Files.delete(protectedFile);
        AntiTamperGuard.CheckResult deleted = guard.verify(ws);
        assertFalse(deleted.intact());
        assertTrue(deleted.violations().get(0).contains("deleted"));
    }

    @Test
    void exportsSessionWorkspaceWithRedactedSecrets(@TempDir Path root) throws Exception {
        Path workspaces = root.resolve("workspaces");
        Path runWs = workspaces.resolve("ws-sample");
        Files.createDirectories(runWs.resolve(".agent"));
        Files.createDirectories(runWs.resolve("src"));

        String fakeKey = "sk-" + "dummysecret123456";
        Files.writeString(runWs.resolve("src/App.java"),
                "public class App { String k = \"" + fakeKey + "\"; }\n");
        Files.writeString(runWs.resolve("src/App.class"), "compiled-bytes");
        Files.writeString(runWs.resolve(".agent/transcript.json"), """
                {
                  "snapshot": { "id": "run-exp001", "task": "Fix App with token=topsecret999" },
                  "messages": [
                    { "role": "SYSTEM", "content": "sys" },
                    { "role": "USER", "content": "Fix App with token=topsecret999" }
                  ]
                }
                """);

        AppConfig cfg = new AppConfig(
                root,
                root.resolve("skills"),
                workspaces,
                new LlmSettings("", "https://api.deepseek.com", "deepseek-chat", 30, 1024),
                new AgentSettings(10, 8, 120_000, 30, true, PermissionMode.BALANCED, 0, true, 30_000, true, true),
                new ServerSettings("127.0.0.1", 0, "")
        );

        Path outDir = root.resolve("exported-app-case");
        CaseExporter.ExportResult res = CaseExporter.exportRun(cfg, "run-exp001", outDir);
        assertEquals("run-exp001", res.runId());
        assertEquals(1, res.copiedSeedFiles());
        assertEquals(1, res.extractedTurns());

        String exportedJava = Files.readString(outDir.resolve("seed/src/App.java"));
        assertFalse(exportedJava.contains("dummysecret123456"));
        assertTrue(exportedJava.contains("sk-[REDACTED]"));
        assertFalse(Files.exists(outDir.resolve("seed/src/App.class")));

        String caseJson = Files.readString(outDir.resolve("case.json"));
        assertFalse(caseJson.contains("topsecret999"));
        assertTrue(caseJson.contains("token=[REDACTED]"));
    }
}

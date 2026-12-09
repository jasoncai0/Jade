package io.github.jasoncai0.agent.eval;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.jasoncai0.agent.agent.AgentService;
import io.github.jasoncai0.agent.cli.CliOptions;
import io.github.jasoncai0.agent.config.AgentSettings;
import io.github.jasoncai0.agent.config.AppConfig;
import io.github.jasoncai0.agent.config.LlmSettings;
import io.github.jasoncai0.agent.config.ServerSettings;
import io.github.jasoncai0.agent.permission.PermissionMode;
import io.github.jasoncai0.agent.web.WebServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class EvalRunnerAndWebApiTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void parsesEvalCliFlagsAndLoadsAllSixteenGoldenCases() {
        CliOptions evalOpts = CliOptions.parse(new String[]{
                "--eval", "--suite", "t0", "--trials", "3",
                "--eval-mode", "replay", "--label", "ci-check", "--baseline", "latest"
        });
        assertEquals(CliOptions.Mode.EVAL, evalOpts.mode());
        assertEquals("t0", evalOpts.evalSuite());
        assertEquals(3, evalOpts.evalTrials());
        assertEquals("replay", evalOpts.evalMode());
        assertEquals("ci-check", evalOpts.evalLabel());
        assertEquals("latest", evalOpts.evalBaseline());

        CliOptions expOpts = CliOptions.parse(new String[]{
                "--eval-export-run", "run-12345678", "--out", "eval/cases/bugfix-regression/custom"
        });
        assertEquals(CliOptions.Mode.EVAL_EXPORT, expOpts.mode());
        assertEquals("run-12345678", expOpts.evalExportRun());

        Path projectRoot = Path.of("").toAbsolutePath().normalize();
        List<EvalCase> allCases = EvalSuiteLoader.load(projectRoot.resolve("eval/cases"), "all", null);
        assertEquals(16, allCases.size(), "Expected 16 golden benchmark cases");
        for (EvalCase c : allCases) {
            assertTrue(Files.isRegularFile(c.cassettePath()),
                    "Missing golden cassette for case " + c.id() + ": " + c.cassettePath());
            LlmCassette cassette = LlmCassette.load(c.cassettePath());
            assertFalse(cassette.steps().isEmpty(), "Empty cassette for " + c.id());
        }
    }

    @Test
    void executesMultiDimensionalReplayCasesAndServesReadOnlyEvalRestApi(@TempDir Path tempDir) throws Exception {
        Path projectRoot = Path.of("").toAbsolutePath().normalize();
        Path workspacesDir = tempDir.resolve("workspaces");
        AppConfig config = new AppConfig(
                projectRoot,
                projectRoot.resolve("skills"),
                workspacesDir,
                new LlmSettings("", "https://api.deepseek.com", "deepseek-chat", 60, 2048),
                new AgentSettings(20, 8, 120_000, 60, true, PermissionMode.BALANCED, 250_000, true, 30_000, true, true),
                new ServerSettings("127.0.0.1", 0, "")
        );

        FileEvalStore fileStore = new FileEvalStore(workspacesDir);
        EvalRunner runner = new EvalRunner(config, fileStore);

        // Run representative cases across bugfix, spill recovery, loop guard, 2-session memory, and subagent+team
        List<String> caseIds = List.of(
                "java-off-by-one-paginator",
                "large-output-spill-recovery",
                "no-progress-loop-termination",
                "two-session-style-and-secret-filter",
                "delegate-and-scoped-team-build"
        );

        String firstEvalId = null;
        String lastEvalId = null;
        for (String id : caseIds) {
            EvalRunner.ExecutionResult res = runner.run(new EvalRunner.Options(
                    "t0", id, 1, EvalMode.REPLAY, "unit-" + id, "", "local"));
            assertTrue(res.passedGate(),
                    () -> "Expected case " + id + " to pass in replay mode, got: " + res.trials());
            assertEquals(1.0, res.summary().passAt1(), 1e-4);
            assertTrue(Files.isRegularFile(res.archiveDir().resolve("report.json")));
            assertTrue(Files.isRegularFile(res.archiveDir().resolve("report.md")));
            if (firstEvalId == null) firstEvalId = res.summary().evalId();
            lastEvalId = res.summary().evalId();
        }

        // Verify read-only REST endpoints /api/evals and /api/evals/{evalId}?baseline=...
        try (AgentService service = new AgentService(config);
             WebServer web = new WebServer(service, config.server())) {
            web.start();
            HttpClient http = HttpClient.newHttpClient();

            HttpResponse<String> listResp = http.send(
                    HttpRequest.newBuilder(URI.create(web.url() + "/api/evals?limit=10")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, listResp.statusCode());
            JsonNode listJson = JSON.readTree(listResp.body());
            assertEquals(0, listJson.path("code").asInt(-1));
            assertEquals(caseIds.size(), listJson.path("data").size());

            HttpResponse<String> detailResp = http.send(
                    HttpRequest.newBuilder(URI.create(
                            web.url() + "/api/evals/" + lastEvalId + "?baseline=" + firstEvalId)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, detailResp.statusCode());
            JsonNode detailData = JSON.readTree(detailResp.body()).path("data");
            assertEquals(lastEvalId, detailData.path("summary").path("evalId").asText());
            assertEquals(1, detailData.path("trials").size());
            assertTrue(detailData.path("trials").get(0).path("passed").asBoolean());

            HttpResponse<String> missingResp = http.send(
                    HttpRequest.newBuilder(URI.create(web.url() + "/api/evals/eval-does-not-exist")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(404, missingResp.statusCode());
        }
    }
}

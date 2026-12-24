package com.pab.ficc.ibp.modelgate.server.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pab.ficc.ibp.modelgate.server.domain.vo.PayloadDetailVO;
import com.pab.ficc.ibp.modelgate.server.service.ModelService;
import com.pab.ficc.ibp.modelgate.server.service.evaluation.EvaluationExcel;
import com.pab.ficc.ibp.modelgate.server.service.evaluation.EvaluationModelScoring;
import com.pab.ficc.ibp.modelgate.server.service.evaluation.EvaluationRunner;
import com.pab.ficc.ibp.modelgate.server.service.evaluation.EvaluationService;
import com.pab.ficc.ibp.modelgate.server.service.evaluation.EvaluationStore;
import com.pab.ficc.ibp.modelgate.server.service.evaluation.EvaluationWorker;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(classes = PersonalAccessIntegrationTest.Config.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.config.location=classpath:/personal-access/sandbox.properties")
@Import({EvaluationController.class, EvaluationStore.class, EvaluationService.class, EvaluationRunner.class,
        EvaluationExcel.class, EvaluationModelScoring.class})
class EvaluationIntegrationTest {
    private static final String BASE = "/modelgate/evaluation";
    @LocalServerPort int port;
    @Autowired DataSource source;
    @Autowired DisposableServer upstream;
    @Autowired ObjectMapper mapper;
    @Autowired EvaluationStore store;
    @Autowired EvaluationRunner runner;
    @Autowired ModelService models;

    @Test
    void replayUsesSourceStartOrderAndKeepsBaselineMetrics() throws Exception {
        var jdbc = new JdbcTemplate(source);
        String model = "paced-" + UUID.randomUUID().toString().substring(0, 8);
        jdbc.update("INSERT INTO mg_model(model_id,model_name,provider,upstream_url) VALUES(?,?,?,?)",
                model, "间隔回放测试模型", "openai", "http://127.0.0.1:" + upstream.port());
        long origin = System.currentTimeMillis() - 600_000;
        for (int i = 0; i < 2; i++) {
            String trace = UUID.randomUUID().toString();
            jdbc.update("INSERT INTO mg_request_payload(trace_id,app_id,model_id,request_body,response_text) VALUES(?,'eval_app',?,?,'历史回复')",
                    trace, model, "{\"messages\":[{\"role\":\"user\",\"content\":\"fixture\"}]}");
            jdbc.update("INSERT INTO mg_audit_log(trace_id,app_id,model_id,model_call_started_ms,latency_ms,input_tokens,output_tokens,token_source)"
                            + " VALUES(?,'eval_app',?,?,?,7,8,'usage')", trace, model, origin + (1 - i) * 3000, 510 + i);
        }
        var ids = jdbc.queryForList("SELECT id FROM mg_request_payload WHERE model_id=? ORDER BY id", Long.class, model);
        String dataset = value(client().post().uri(BASE + "/create-dataset").bodyValue(Map.of("name", "频率样本", "payloadIds", ids))
                .exchange().expectStatus().isOk());
        String task = value(client().post().uri(BASE + "/create-task").bodyValue(
                Map.of("name", "回放测试", "datasetId", dataset, "modelId", model, "concurrency", 2, "replayTiming", true))
                .exchange().expectStatus().isOk());
        var earliest = store.claim(task, "node-a", 45);
        assertEquals(0, ((Number) earliest.get("replayOffsetMs")).longValue());
        var wait = new java.util.concurrent.atomic.AtomicLong();
        assertNull(store.claim(task, "node-b", 45, wait::set));
        assertTrue(wait.get() > 0 && wait.get() <= 3000);
        jdbc.update("UPDATE mg_eval_task SET replay_last_at_ms=? WHERE id=?", System.currentTimeMillis() - 3100, task);
        var next = store.claim(task, "node-b", 45);
        assertEquals(3000, ((Number) next.get("replayOffsetMs")).longValue());
        client().get().uri(BASE + "/results?taskId=" + task).exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.data.items[0].baseline.latencyMs").isEqualTo(510)
                .jsonPath("$.data.items[0].baseline.inputTokens").isEqualTo(7)
                .jsonPath("$.data.items[0].baseline.outputTokens").isEqualTo(8);
    }

    @Test
    @SuppressWarnings("unchecked")
    void snapshotsSurviveCleanupAndTaskAttemptsAreDurable() throws Exception {
        var jdbc = new JdbcTemplate(source);
        String model = "eval-" + UUID.randomUUID().toString().substring(0, 8);
        jdbc.update("INSERT INTO mg_model(model_id,model_name,provider,upstream_url) VALUES(?,?,?,?)",
                model, "评测测试模型", "openai", "http://127.0.0.1:" + upstream.port());
        String body = "{\"model\":\"" + model + "\",\"messages\":[{\"role\":\"user\",\"content\":\"fixture\"}],\"stream\":false}";
        String trace = UUID.randomUUID().toString();
        for (int i = 0; i < 2; i++) jdbc.update("INSERT INTO mg_request_payload(trace_id,app_id,model_id,request_body,response_raw,response_text,request_headers)"
                + " VALUES(?,'eval_app',?,?,?,?,'{\"Authorization\":\"secret-must-not-copy\"}')",
                trace, model, body, "{\"choices\":[{\"message\":{\"content\":\"before\"}}]}", "before");
        var ids = jdbc.queryForList("SELECT id FROM mg_request_payload WHERE model_id=? ORDER BY id", Long.class, model);
        client().post().uri(BASE + "/validate").bodyValue(Map.of("payloadIds", ids))
                .exchange().expectStatus().isOk().expectBody().jsonPath("$.data[0].usable").isEqualTo(true);
        client().post().uri(BASE + "/validate-personal").bodyValue(Map.of("payloadIds", ids))
                .exchange().expectStatus().isOk().expectBody().jsonPath("$.data[0].usable").isEqualTo(false);
        String dataset = value(client().post().uri(BASE + "/create-dataset")
                .bodyValue(Map.of("name", "固定样本", "payloadIds", ids)).exchange().expectStatus().isOk());
        assertNotNull(store.one("SELECT create_time FROM mg_eval_dataset WHERE id=?", dataset).get("createTime"));
        var cases = store.rows("SELECT * FROM mg_eval_case WHERE dataset_id=? ORDER BY ordinal_no", dataset);
        assertEquals(2, cases.size());
        assertFalse(String.valueOf(cases.get(0).get("snapshotJson")).contains("secret-must-not-copy"));
        client().get().uri(BASE + "/dataset?id=" + dataset).exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.data.cases[0].referenceText").isEqualTo("before")
                .jsonPath("$.data.cases[0].traceId").isEqualTo(trace)
                .jsonPath("$.data.cases[0].payloadId").isEqualTo(ids.get(0).intValue());
        jdbc.update("DELETE FROM mg_request_payload WHERE model_id=?", model);
        client().get().uri(BASE + "/sample?id=" + cases.get(0).get("id")).exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.data.snapshotJson.responseText").isEqualTo("before");
        String revision = value(client().post().uri(BASE + "/revise-dataset").bodyValue(Map.of("datasetId", dataset,
                "cases", List.of(Map.of("caseId", cases.get(0).get("id"), "referenceText", "expected"))))
                .exchange().expectStatus().isOk());
        assertEquals(2, store.count("SELECT version FROM mg_eval_dataset WHERE id=?", revision));
        assertNotNull(store.one("SELECT create_time FROM mg_eval_dataset WHERE id=?", revision).get("createTime"));

        String task = value(client().post().uri(BASE + "/create-task").bodyValue(Map.of("name", "执行测试",
                "datasetId", dataset, "modelId", model, "overrides", Map.of("temperature", 0.2), "concurrency", 1))
                .exchange().expectStatus().isOk());
        var taskTimes = store.one("SELECT create_time,update_time FROM mg_eval_task WHERE id=?", task);
        assertNotNull(taskTimes.get("createTime"));
        assertEquals(taskTimes.get("createTime"), taskTimes.get("updateTime"));
        var first = store.claim(task, "node-a", 45);
        assertNotNull(first);
        assertNull(store.claim(task, "node-b", 45), "任务并发由数据库在实例间约束");
        String resultId = String.valueOf(first.get("id"));
        var taskSnapshot = (Map<String, Object>) first.get("task");
        var sample = (Map<String, Object>) first.get("sample");
        var outcome = runner.run(taskSnapshot, store.read(sample.get("snapshotJson"), PayloadDetailVO.class),
                String.valueOf(first.get("requestJson")), request -> store.saveRequest(resultId, "node-a", request))
                .block(Duration.ofSeconds(10));
        assertNotNull(outcome);
        assertEquals("SUCCESS", outcome.status());
        assertEquals("ok", outcome.responseText());
        assertEquals(12, outcome.inputTokens());
        jdbc.update("UPDATE mg_model SET upstream_url=? WHERE model_id=?", "http://127.0.0.1:1", model);
        var drift = assertThrows(com.pab.ficc.ibp.modelgate.server.common.BusinessException.class, () ->
                runner.run(taskSnapshot, store.read(sample.get("snapshotJson"), PayloadDetailVO.class),
                        String.valueOf(first.get("requestJson")), request -> fail("变更后不得发送评测请求"))
                        .block(Duration.ofSeconds(10)));
        assertTrue(drift.getMessage().contains("连接配置已变更"));
        jdbc.update("UPDATE mg_model SET upstream_url=? WHERE model_id=?", "http://127.0.0.1:" + upstream.port(), model);
        store.finish(task, resultId, "node-a", outcome.status(), outcome);
        var second = store.claim(task, "node-b", 45);
        assertNotNull(second);
        store.update("UPDATE mg_eval_result SET lease_until=? WHERE id=?", LocalDateTime.now().minusMinutes(1), second.get("id"));
        store.recover();
        assertEquals("UNCERTAIN", store.one("SELECT status FROM mg_eval_result WHERE id=?", second.get("id")).get("status"));
        assertEquals("PARTIAL", store.one("SELECT status FROM mg_eval_task WHERE id=?", task).get("status"));
        client().post().uri(BASE + "/score").bodyValue(Map.of("resultId", resultId, "verdict", "PASS", "score", 90, "note", "reviewed"))
                .exchange().expectStatus().isOk();
        client().get().uri(BASE + "/export?taskId=" + task).exchange().expectStatus().isOk()
                .expectBody(String.class).value(csv -> assertTrue(csv.contains("PASS")));
        client().get().uri(BASE + "/export?taskId=" + task + "&format=jsonl").exchange().expectStatus().isOk()
                .expectBody(String.class).value(json -> { assertTrue(json.contains("before")); assertTrue(json.contains("expected") == false); });

        String retryId = String.valueOf(second.get("id"));
        client().post().uri(BASE + "/retry").bodyValue(Map.of("taskId", task, "resultIds", List.of(retryId)))
                .exchange().expectStatus().isOk();
        var retry = store.claim(task, "node-c", 45);
        assertEquals(2, ((Number) retry.get("attempt")).intValue());
        client().post().uri(BASE + "/cancel?id=" + task).exchange().expectStatus().isOk();
        assertFalse(store.saveRequest(String.valueOf(retry.get("id")), "node-c", "not-sent"));
        store.finish(task, String.valueOf(retry.get("id")), "node-c", "SUCCESS", outcome);
        assertEquals("CANCELLED", store.one("SELECT status FROM mg_eval_result WHERE id=?", retry.get("id")).get("status"));
        assertEquals(3, store.count("SELECT COUNT(*) FROM mg_eval_result WHERE task_id=?", task));
        client().post().uri(BASE + "/retry").bodyValue(Map.of("taskId", task, "resultIds", List.of(retry.get("id"))))
                .exchange().expectStatus().isOk();
        try (var worker = new EvaluationWorker(store, runner, 1, true)) {
            worker.tick();
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
                while (!"COMPLETED".equals(store.one("SELECT status FROM mg_eval_task WHERE id=?", task).get("status")))
                    Thread.sleep(30);
            });
        }
        client().post().uri(BASE + "/delete-dataset?id=" + dataset).exchange().expectStatus().isBadRequest();
        client().post().uri(BASE + "/delete-task?id=" + task).exchange().expectStatus().isOk();
        client().post().uri(BASE + "/delete-dataset?id=" + revision).exchange().expectStatus().isOk();
        client().post().uri(BASE + "/delete-dataset?id=" + dataset).exchange().expectStatus().isOk();
        jdbc.update("DELETE FROM mg_model WHERE model_id=?", model);
    }

    @Test
    @SuppressWarnings("unchecked")
    void importsAndRevisionsKeepDifficultyAndRunWithoutBusinessAudit() throws Exception {
        var jdbc = new JdbcTemplate(source);
        long auditCount = store.count("SELECT COUNT(*) FROM mg_audit_log");
        long payloadCount = store.count("SELECT COUNT(*) FROM mg_request_payload");
        long datasetCount = store.count("SELECT COUNT(*) FROM mg_eval_dataset");
        var item = Map.of("title", "自建基础问答", "prompt", "fixture", "referenceText", "expected", "difficulty", "EASY");
        client().post().uri(BASE + "/import-dataset").bodyValue(Map.of("name", "无效导入",
                "cases", List.of(item, Map.of("prompt", "other", "difficulty", "INVALID"))))
                .exchange().expectStatus().isBadRequest();
        assertEquals(datasetCount, store.count("SELECT COUNT(*) FROM mg_eval_dataset"));
        String dataset = value(client().post().uri(BASE + "/import-dataset")
                .bodyValue(Map.of("name", "自建样本", "cases", List.of(item))).exchange().expectStatus().isOk());
        var original = store.one("SELECT * FROM mg_eval_case WHERE dataset_id=?", dataset);
        assertNull(original.get("payloadId"));
        assertEquals("EASY", original.get("difficulty"));
        assertEquals("expected", original.get("referenceText"));
        String revision = value(client().post().uri(BASE + "/revise-dataset").bodyValue(Map.of("datasetId", dataset,
                "cases", List.of(Map.of("caseId", original.get("id"), "referenceText", "", "difficulty", "HARD"))))
                .exchange().expectStatus().isOk());
        client().get().uri(BASE + "/dataset?id=" + revision).exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.data.version").isEqualTo(2).jsonPath("$.data.name").isEqualTo("自建样本")
                .jsonPath("$.data.cases[0].referenceText").isEqualTo("")
                .jsonPath("$.data.cases[0].difficulty").isEqualTo("HARD");
        assertEquals("EASY", store.one("SELECT difficulty FROM mg_eval_case WHERE dataset_id=?", dataset).get("difficulty"));
        String model = "eval-import-" + UUID.randomUUID().toString().substring(0, 8);
        jdbc.update("INSERT INTO mg_model(model_id,model_name,provider,upstream_url) VALUES(?,?,?,?)",
                model, "评测导入模型", "openai", "http://127.0.0.1:" + upstream.port());
        String task = value(client().post().uri(BASE + "/create-task").bodyValue(Map.of("name", "自建样本 v2 评测",
                "datasetId", revision, "modelId", model)).exchange().expectStatus().isOk());
        try (var worker = new EvaluationWorker(store, runner, 1, true)) {
            worker.tick();
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
                while (!"COMPLETED".equals(store.one("SELECT status FROM mg_eval_task WHERE id=?", task).get("status")))
                    Thread.sleep(30);
            });
        }
        client().get().uri(BASE + "/results?taskId=" + task).exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.data.items[0].difficulty").isEqualTo("HARD")
                .jsonPath("$.data.items[0].status").isEqualTo("SUCCESS")
                .jsonPath("$.data.items[0].inputTokens").isEqualTo(12);
        client().get().uri(BASE + "/export?taskId=" + task).exchange().expectStatus().isOk()
                .expectBody(String.class).value(csv -> assertTrue(csv.contains("HARD")));
        assertEquals(auditCount, store.count("SELECT COUNT(*) FROM mg_audit_log"));
        assertEquals(payloadCount, store.count("SELECT COUNT(*) FROM mg_request_payload"));
        client().post().uri(BASE + "/delete-task?id=" + task).exchange().expectStatus().isOk();
        client().post().uri(BASE + "/delete-dataset?id=" + revision).exchange().expectStatus().isOk();
        client().post().uri(BASE + "/delete-dataset?id=" + dataset).exchange().expectStatus().isOk();
        jdbc.update("DELETE FROM mg_model WHERE model_id=?", model);
    }

    @Test
    void replayKeepsRawStreamAndBuildsComparableAnswer() {
        var upstreamStream = HttpServer.create().host("127.0.0.1").port(0).handle((request, response) ->
                response.header("Content-Type", "text/event-stream").sendString(Flux.just(
                        "data: {\"choices\":[{\"delta\":{\"content\":\"first \"}}]}\n\n",
                        "data: {\"choices\":[{\"delta\":{\"content\":\"second\"},\"finish_reason\":\"stop\"}]}\n\n",
                        "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":8,\"completion_tokens\":2}}\n\n",
                        "data: [DONE]\n\n"))).bindNow();
        var jdbc = new JdbcTemplate(source);
        String modelId = "eval-stream-" + UUID.randomUUID().toString().substring(0, 8);
        try {
            jdbc.update("INSERT INTO mg_model(model_id,model_name,provider,upstream_url) VALUES(?,?,?,?)",
                    modelId, "评测流式模型", "openai", "http://127.0.0.1:" + upstreamStream.port());
            var model = models.findByModelId(modelId);
            var sample = new PayloadDetailVO();
            sample.setRequestBody("{\"messages\":[{\"role\":\"user\",\"content\":\"favorite\"}],\"stream\":true}");
            var prepared = runner.prepare(model, sample.getRequestBody(), mapper.createObjectNode());
            var task = Map.<String, Object>of("modelSnapshot", store.json(model), "overridesJson", "{}", "timeoutSeconds", 10);
            var result = runner.run(task, sample, prepared, request -> true).block(Duration.ofSeconds(10));
            assertNotNull(result);
            assertEquals("SUCCESS", result.status());
            assertEquals("first second", result.responseText());
            assertEquals(8, result.inputTokens());
            assertEquals(2, result.outputTokens());
            assertTrue(result.rawBody().contains("data: [DONE]"));
        } finally {
            upstreamStream.disposeNow();
            jdbc.update("DELETE FROM mg_model WHERE model_id=?", modelId);
        }
    }

    @Test
    void modelScoringPersistsSeparatelyAndKeepsLastScoreOnFailure() throws Exception {
        var answer = new AtomicReference<>("{\"score\":0,\"reason\":\"回答遗漏关键条件\"}");
        var sent = new AtomicReference<String>();
        var calls = new AtomicInteger();
        var judge = HttpServer.create().host("127.0.0.1").port(0).handle((request, response) ->
                request.receive().aggregate().asString(StandardCharsets.UTF_8).flatMap(body -> {
                    sent.set(body);
                    calls.incrementAndGet();
                    String reply = store.json(Map.of("choices", List.of(Map.of("index", 0,
                                    "message", Map.of("role", "assistant", "content", answer.get()), "finish_reason", "stop")),
                            "usage", Map.of("prompt_tokens", 21, "completion_tokens", 8)));
                    return response.header("Content-Type", "application/json")
                            .sendString(Mono.just(reply), StandardCharsets.UTF_8).then();
                })).bindNow();
        var jdbc = new JdbcTemplate(source);
        String model = "judge-" + UUID.randomUUID().toString().substring(0, 8);
        String dataset = null;
        String task = null;
        try {
            jdbc.update("INSERT INTO mg_model(model_id,model_name,provider,upstream_url) VALUES(?,?,?,?)",
                    model, "评分测试模型", "openai", "http://127.0.0.1:" + judge.port());
            var sample = Map.of("referenceText", "参考回答", "request", Map.of("messages", List.of(
                    Map.of("role", "user", "content", List.of(Map.of("type", "text", "text", "评分测试问题")))),
                    "metadata", Map.of("storageOnly", "not-forwarded")));
            dataset = value(client().post().uri(BASE + "/import-dataset")
                    .bodyValue(Map.of("name", "评分集", "cases", List.of(sample))).exchange().expectStatus().isOk());
            task = value(client().post().uri(BASE + "/create-task")
                    .bodyValue(Map.of("name", "评分测试", "datasetId", dataset, "modelId", model))
                    .exchange().expectStatus().isOk());
            String result = String.valueOf(store.claim(task, "worker", 45).get("id"));
            var grading = Map.of("resultId", result, "modelId", model);
            client().post().uri(BASE + "/model-score").bodyValue(grading).exchange().expectStatus().isBadRequest()
                    .expectBody().jsonPath("$.resultMessage").value(org.hamcrest.Matchers.containsString("完整文本"));
            assertEquals(0, calls.get());

            store.finish(task, result, "worker", "SUCCESS", new EvaluationRunner.Outcome(
                    "SUCCESS", 200, 20, "raw-only-marker", "候选回答", 11, 4, "usage", "stop", true, "完成"));
            client().post().uri(BASE + "/score").bodyValue(Map.of("resultId", result, "verdict", "PASS", "score", 91, "note", "人工已确认"))
                    .exchange().expectStatus().isOk();
            client().post().uri(BASE + "/model-score").bodyValue(grading).exchange().expectStatus().isOk().expectBody()
                    .jsonPath("$.data.score").isEqualTo(0)
                    .jsonPath("$.data.modelId").isEqualTo(model)
                    .jsonPath("$.data.scoredAt").isNotEmpty()
                    .jsonPath("$.data.inputTokens").isEqualTo(21)
                    .jsonPath("$.data.outputTokens").isEqualTo(8);
            assertTrue(sent.get().contains("评分测试问题"));
            assertTrue(sent.get().contains("参考回答"));
            assertTrue(sent.get().contains("候选回答"));
            assertFalse(sent.get().contains("not-forwarded"));
            assertFalse(sent.get().contains("raw-only-marker"));

            answer.set("{\"score\":101,\"reason\":\"超出范围\"}");
            client().post().uri(BASE + "/model-score").bodyValue(grading).exchange().expectStatus().isBadRequest()
                    .expectBody().jsonPath("$.resultMessage").value(org.hamcrest.Matchers.containsString("0–100"));
            client().get().uri(BASE + "/result?id=" + result).exchange().expectStatus().isOk().expectBody()
                    .jsonPath("$.data.score").isEqualTo(91)
                    .jsonPath("$.data.verdict").isEqualTo("PASS")
                    .jsonPath("$.data.note").isEqualTo("人工已确认")
                    .jsonPath("$.data.modelScore.score").isEqualTo(0)
                    .jsonPath("$.data.modelScoreOwner").doesNotHaveJsonPath();
            client().get().uri(BASE + "/results?taskId=" + task).exchange().expectStatus().isOk().expectBody()
                    .jsonPath("$.data.items[0].modelScore.reason").isEqualTo("回答遗漏关键条件");
            client().get().uri(BASE + "/export?taskId=" + task).exchange().expectStatus().isOk().expectBody(String.class)
                    .value(csv -> assertTrue(csv.contains("模型评分") && csv.contains("回答遗漏关键条件")));
            client().get().uri(BASE + "/export?taskId=" + task + "&format=jsonl").exchange().expectStatus().isOk()
                    .expectBody(String.class).value(jsonl -> assertTrue(jsonl.contains("\"modelScore\":") && jsonl.contains("人工已确认")));

            assertNull(store.one("SELECT model_score_owner FROM mg_eval_result WHERE id=?", result).get("modelScoreOwner"));
            store.update("UPDATE mg_eval_result SET model_score_owner=?,model_score_lease_until=? WHERE id=?",
                    "other-node", LocalDateTime.now().plusMinutes(1), result);
            client().post().uri(BASE + "/model-score").bodyValue(grading).exchange().expectStatus().isBadRequest()
                    .expectBody().jsonPath("$.resultMessage").value(org.hamcrest.Matchers.containsString("正在评分"));
            assertEquals(2, calls.get());
            store.update("UPDATE mg_eval_result SET model_score_lease_until=? WHERE id=?", LocalDateTime.now().minusSeconds(1), result);
            answer.set("```json\n{\"score\":100,\"reason\":\"回答完整\"}\n```");
            client().post().uri(BASE + "/model-score").bodyValue(grading).exchange().expectStatus().isOk().expectBody()
                    .jsonPath("$.data.score").isEqualTo(100);

            // 中文材料的字符数小于 64K，UTF-8 字节数仍会超过提示阈值。
            String longReference = "评".repeat(22_000) + "完整结尾";
            store.update("UPDATE mg_eval_case SET reference_text=? WHERE id=(SELECT case_id FROM mg_eval_result WHERE id=?)",
                    longReference, result);
            var warningBody = client().post().uri(BASE + "/model-score").bodyValue(grading).exchange()
                    .expectStatus().isEqualTo(409).expectBody()
                    .jsonPath("$.resultCode").isEqualTo("EVAL_SCORE_CONFIRM_REQUIRED")
                    .jsonPath("$.resultMessage").value(org.hamcrest.Matchers.containsString("超过 64 KB"))
                    .returnResult().getResponseBody();
            int materialBytes = mapper.readTree(warningBody).path("data").path("materialBytes").asInt();
            assertTrue(materialBytes > 64 * 1024);
            client().post().uri(BASE + "/model-score")
                    .bodyValue(Map.of("resultId", result, "modelId", model, "confirmedMaterialBytes", materialBytes - 1))
                    .exchange().expectStatus().isEqualTo(409);
            assertEquals(3, calls.get());
            assertNull(store.one("SELECT model_score_owner FROM mg_eval_result WHERE id=?", result).get("modelScoreOwner"));

            client().post().uri(BASE + "/model-score")
                    .bodyValue(Map.of("resultId", result, "modelId", model, "confirmedMaterialBytes", materialBytes))
                    .exchange().expectStatus().isOk().expectBody().jsonPath("$.data.score").isEqualTo(100);
            assertEquals(4, calls.get());
            String material = mapper.readTree(sent.get()).path("messages").path(1).path("content").asText();
            assertEquals(materialBytes, material.getBytes(StandardCharsets.UTF_8).length);
            assertEquals(longReference, mapper.readTree(material).path("referenceAnswer").asText());
        } finally {
            if (task != null) {
                jdbc.update("DELETE FROM mg_eval_result WHERE task_id=?", task);
                jdbc.update("DELETE FROM mg_eval_task WHERE id=?", task);
            }
            if (dataset != null) {
                jdbc.update("DELETE FROM mg_eval_case WHERE dataset_id=?", dataset);
                jdbc.update("DELETE FROM mg_eval_dataset WHERE id=?", dataset);
            }
            jdbc.update("DELETE FROM mg_model WHERE model_id=?", model);
            judge.disposeNow();
        }
    }

    @Test
    void excelTemplatePreviewAndImportPreserveBusinessColumnsAndReportLocations() throws Exception {
        byte[] template = client().get().uri(BASE + "/sample-template").exchange().expectStatus().isOk()
                .expectHeader().contentType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")
                .expectBody(byte[].class).returnResult().getResponseBody();
        assertNotNull(template);
        long before = store.count("SELECT COUNT(*) FROM mg_eval_dataset");
        client().post().uri(BASE + "/preview-excel").contentType(org.springframework.http.MediaType.APPLICATION_OCTET_STREAM)
                .bodyValue(template).exchange().expectStatus().isBadRequest().expectBody()
                .jsonPath("$.resultMessage").value(org.hamcrest.Matchers.containsString("没有可导入的数据"));
        byte[] valid;
        try (var workbook = new org.apache.poi.xssf.usermodel.XSSFWorkbook(new java.io.ByteArrayInputStream(template))) {
            var sheet = workbook.getSheet("评测样本");
            assertEquals(1, sheet.getPaneInformation().getHorizontalSplitPosition());
            assertFalse(sheet.getDataValidations().isEmpty());
            var row = sheet.createRow(1);
            String[] values = {"金额校验", "00123 的含义是什么？\n请分点说明。", "保留前导零\n第二行", "中等", "你是业务助手。"};
            for (int col = 0; col < values.length; col++) row.createCell(col).setCellValue(values[col]);
            // 空白行和模板说明页均不作为样本。
            sheet.createRow(3).createCell(1).setCellValue("第二个问题");
            try (var output = new java.io.ByteArrayOutputStream()) {
                workbook.write(output); valid = output.toByteArray();
            }
        }
        var response = client().post().uri(BASE + "/preview-excel")
                .contentType(org.springframework.http.MediaType.APPLICATION_OCTET_STREAM).bodyValue(valid)
                .exchange().expectStatus().isOk().expectBody().returnResult().getResponseBody();
        var cases = mapper.readTree(response).path("data");
        assertEquals(2, cases.size());
        assertEquals("MEDIUM", cases.get(0).path("difficulty").asText());
        assertEquals("UNRATED", cases.get(1).path("difficulty").asText());
        assertEquals("保留前导零\n第二行", cases.get(0).path("referenceText").asText());
        assertEquals("system", cases.get(0).path("request").path("messages").get(0).path("role").asText());
        assertEquals("00123 的含义是什么？\n请分点说明。",
                cases.get(0).path("request").path("messages").get(1).path("content").asText());
        assertEquals(before, store.count("SELECT COUNT(*) FROM mg_eval_dataset"));
        String id = value(client().post().uri(BASE + "/import-dataset")
                .bodyValue(Map.of("name", "Excel 业务样本", "cases", cases)).exchange().expectStatus().isOk());
        var saved = store.rows("SELECT payload_id,difficulty,reference_text FROM mg_eval_case WHERE dataset_id=? ORDER BY ordinal_no", id);
        assertEquals(2, saved.size());
        assertNull(saved.get(0).get("payloadId"));
        assertEquals("MEDIUM", saved.get(0).get("difficulty"));
        try (var workbook = new org.apache.poi.xssf.usermodel.XSSFWorkbook(new java.io.ByteArrayInputStream(valid))) {
            var cell = workbook.getSheet("评测样本").getRow(1).getCell(1);
            cell.setCellFormula("1+1");
            try (var output = new java.io.ByteArrayOutputStream()) {
                workbook.write(output);
                client().post().uri(BASE + "/preview-excel").contentType(org.springframework.http.MediaType.APPLICATION_OCTET_STREAM)
                        .bodyValue(output.toByteArray()).exchange().expectStatus().isBadRequest().expectBody()
                        .jsonPath("$.resultMessage").value(org.hamcrest.Matchers.containsString("第 2 行第 2 列"));
            }
            cell.setBlank();
            try (var output = new java.io.ByteArrayOutputStream()) {
                workbook.write(output);
                client().post().uri(BASE + "/preview-excel").contentType(org.springframework.http.MediaType.APPLICATION_OCTET_STREAM)
                        .bodyValue(output.toByteArray()).exchange().expectStatus().isBadRequest().expectBody()
                        .jsonPath("$.resultMessage").value(org.hamcrest.Matchers.containsString("第 2 行：问题不能为空"));
            }
        }
        client().post().uri(BASE + "/preview-excel").contentType(org.springframework.http.MediaType.APPLICATION_OCTET_STREAM)
                .bodyValue("not-an-xlsx".getBytes(java.nio.charset.StandardCharsets.UTF_8))
                .exchange().expectStatus().isBadRequest();
        assertEquals(before + 1, store.count("SELECT COUNT(*) FROM mg_eval_dataset"));
        client().post().uri(BASE + "/delete-dataset?id=" + id).exchange().expectStatus().isOk();
    }

    private WebTestClient client() {
        return WebTestClient.bindToServer().baseUrl("http://127.0.0.1:" + port).responseTimeout(Duration.ofSeconds(30)).build();
    }

    private String value(WebTestClient.ResponseSpec response) throws Exception {
        return mapper.readTree(response.expectBody().returnResult().getResponseBody()).path("data").asText();
    }

}

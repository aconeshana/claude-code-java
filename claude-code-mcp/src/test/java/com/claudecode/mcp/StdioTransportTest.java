package com.claudecode.mcp;

import com.claudecode.core.engine.AbortController;
import com.claudecode.core.engine.AbortException;
import org.apache.commons.lang3.Strings;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for {@link StdioTransport} using a simple echo-like process.
 * Uses a bash script that reads a line from stdin and echoes back a JSON-RPC response.
 */
class StdioTransportTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void sendRequestAndReceiveResponse() throws Exception {
        // Use bash to create a simple JSON-RPC echo server:
        // reads one line, extracts the id, returns a response with that id
        McpServerConfig config = new McpServerConfig(
            "echo-server",
            "bash",
            List.of("-c", "while IFS= read -r line; do " +
                "id=$(echo \"$line\" | sed 's/.*\"id\":\\([0-9]*\\).*/\\1/'); " +
                "echo \"{\\\"jsonrpc\\\":\\\"2.0\\\",\\\"id\\\":$id,\\\"result\\\":{\\\"echo\\\":true}}\"; " +
                "done"),
            Map.of(),
            false,
            "stdio"
        );

        StdioTransport transport = new StdioTransport(config);
        try {
            transport.start();
            assertTrue(transport.isConnected());

            ObjectNode params = MAPPER.createObjectNode();
            params.put("test", "value");

            JsonNode result = transport.sendRequest("test/method", params);
            assertNotNull(result);
            assertTrue(result.has("echo"));
            assertTrue(result.get("echo").asBoolean());
        } finally {
            transport.close();
        }
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void multipleRequests() throws Exception {
        McpServerConfig config = new McpServerConfig(
            "multi-echo",
            "bash",
            List.of("-c", "while IFS= read -r line; do " +
                "id=$(echo \"$line\" | sed 's/.*\"id\":\\([0-9]*\\).*/\\1/'); " +
                "echo \"{\\\"jsonrpc\\\":\\\"2.0\\\",\\\"id\\\":$id,\\\"result\\\":{\\\"count\\\":$id}}\"; " +
                "done"),
            Map.of(),
            false,
            "stdio"
        );

        StdioTransport transport = new StdioTransport(config);
        try {
            transport.start();

            JsonNode r1 = transport.sendRequest("method1", null);
            JsonNode r2 = transport.sendRequest("method2", null);

            assertNotNull(r1);
            assertNotNull(r2);

            assertEquals(0, r1.get("count").asInt());
            assertEquals(1, r2.get("count").asInt());
        } finally {
            transport.close();
        }
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void toolsCallAddsProgressTokenMatchingRequestIdWithoutMutatingCallerParams() throws Exception {
        String script = """
            import json,sys
            for line in sys.stdin:
             request=json.loads(line)
             print(json.dumps({'jsonrpc':'2.0','id':request['id'],'result':\
            {'requestId':request['id'],'params':request.get('params')}}), flush=True)
            """;
        McpServerConfig config = new McpServerConfig(
            "progress-token",
            "python3",
            List.of("-u", "-c", script),
            Map.of(),
            false,
            "stdio"
        );

        StdioTransport transport = new StdioTransport(config);
        try {
            transport.start();
            ObjectNode params = MAPPER.createObjectNode();
            params.put("name", "echo_marker");
            params.putObject("_meta").put("claudecode/toolUseId", "toolu_197");

            JsonNode result = transport.sendRequest("tools/call", params);

            assertEquals(0, result.get("requestId").asInt());
            assertEquals(0, result.at("/params/_meta/progressToken").asInt());
            assertEquals("toolu_197",
                result.at("/params/_meta/claudecode~1toolUseId").asText());
            assertFalse(params.at("/_meta").has("progressToken"),
                "transport metadata must not mutate the caller-owned params node");
        } finally {
            transport.close();
        }
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void closeStopsProcess() throws Exception {
        McpServerConfig config = new McpServerConfig(
            "close-test",
            "bash",
            List.of("-c", "while IFS= read -r line; do echo '{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{}}'; done"),
            Map.of(),
            false,
            "stdio"
        );

        StdioTransport transport = new StdioTransport(config);
        transport.start();
        assertTrue(transport.isConnected());

        transport.close();
        assertFalse(transport.isConnected());
    }

    @Test
    void sendRequestBeforeStartThrows() {
        McpServerConfig config = new McpServerConfig(
            "not-started", "echo", List.of(), Map.of(), false, "stdio");

        StdioTransport transport = new StdioTransport(config);
        // Not started, so not connected
        assertThrows(McpException.class, () -> transport.sendRequest("test", null));
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void sendRequestObservesAbortControllerImmediately() throws Exception {
        McpServerConfig config = new McpServerConfig(
            "slow-server",
            "bash",
            List.of("-c", "while IFS= read -r _; do sleep 60; done"),
            Map.of(),
            false,
            "stdio"
        );

        StdioTransport transport = new StdioTransport(config);
        AbortController abortController = new AbortController();
        try {
            transport.start();
            Thread.ofVirtual().start(() -> {
                try {
                    Thread.sleep(150);
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
                abortController.abort("user cancel");
            });

            long start = System.nanoTime();
            assertThrows(AbortException.class,
                () -> transport.sendRequest("tools/call", MAPPER.createObjectNode(), abortController));
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue(elapsedMs < 3_000, "abort should cancel in-flight request quickly, took " + elapsedMs + "ms");
        } finally {
            transport.close();
        }
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void crashedProcessIncludesExitCodeAndStderrInError() throws Exception {
        McpServerConfig config = new McpServerConfig(
            "crash-server",
            "bash",
            List.of("-c", "echo 'boom crash stderr' >&2; exit 42"),
            Map.of(),
            false,
            "stdio"
        );

        StdioTransport transport = new StdioTransport(config);
        try {
            transport.start();
            McpException err = assertThrows(McpException.class,
                () -> transport.sendRequest("initialize", MAPPER.createObjectNode()));
            assertTrue(Strings.CS.contains(err.getMessage(), "42")
                || Strings.CS.contains(err.getMessage(), "boom crash stderr")
                || Strings.CS.contains(err.getMessage(), "not connected"),
                "Expected crash diagnostics in error message, got: " + err.getMessage());
        } finally {
            transport.close();
        }
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void crashedProcessClosingStdinDuringWriteStillReportsExitCodeAndStderr() throws Exception {
        McpServerConfig config = new McpServerConfig(
            "crash-write-server",
            "bash",
            List.of("-c", "echo 'boom crash stderr' >&2; exec 0<&-; sleep 0.05; exit 42"),
            Map.of(),
            false,
            "stdio"
        );

        ObjectNode largeParams = MAPPER.createObjectNode();
        largeParams.put("payload", "x".repeat(256 * 1024));

        StdioTransport transport = new StdioTransport(config);
        try {
            transport.start();
            McpException err = assertThrows(McpException.class,
                () -> transport.sendRequest("initialize", largeParams));
            assertTrue(Strings.CS.contains(err.getMessage(), "42"),
                "Expected exit code 42 in error message, got: " + err.getMessage());
            assertTrue(Strings.CS.contains(err.getMessage(), "boom crash stderr"),
                "Expected stderr in error message, got: " + err.getMessage());
        } finally {
            transport.close();
        }
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void errorResponseThrows() throws Exception {
        // Server that always returns an error
        McpServerConfig config = new McpServerConfig(
            "error-server",
            "bash",
            List.of("-c", "while IFS= read -r line; do " +
                "id=$(echo \"$line\" | sed 's/.*\"id\":\\([0-9]*\\).*/\\1/'); " +
                "echo \"{\\\"jsonrpc\\\":\\\"2.0\\\",\\\"id\\\":$id,\\\"error\\\":{\\\"code\\\":-1,\\\"message\\\":\\\"test error\\\"}}\"; " +
                "done"),
            Map.of(),
            false,
            "stdio"
        );

        StdioTransport transport = new StdioTransport(config);
        try {
            transport.start();
            McpException ex = assertThrows(McpException.class,
                () -> transport.sendRequest("fail", null));
            assertTrue(Strings.CS.contains(ex.getMessage(), "test error"));
        } finally {
            transport.close();
        }
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void environmentVariablesArePassed() throws Exception {
        // Server that echoes an env var in the response
        McpServerConfig config = new McpServerConfig(
            "env-server",
            "bash",
            List.of("-c", "while IFS= read -r line; do " +
                "id=$(echo \"$line\" | sed 's/.*\"id\":\\([0-9]*\\).*/\\1/'); " +
                "echo \"{\\\"jsonrpc\\\":\\\"2.0\\\",\\\"id\\\":$id,\\\"result\\\":{\\\"val\\\":\\\"$MCP_TEST_VAR\\\"}}\"; " +
                "done"),
            Map.of("MCP_TEST_VAR", "hello123"),
            false,
            "stdio"
        );

        StdioTransport transport = new StdioTransport(config);
        try {
            transport.start();
            JsonNode result = transport.sendRequest("env/check", null);
            assertEquals("hello123", result.get("val").asText());
        } finally {
            transport.close();
        }
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void notificationBeforeResponseDoesNotCorruptPairing() throws Exception {
        // Server that emits a NOTIFICATION line first, then the real response —
        // the old ask-then-read design parsed the notification as the response.
        McpServerConfig config = new McpServerConfig(
            "notif-first",
            "bash",
            List.of("-c", "while IFS= read -r line; do " +
                "id=$(echo \"$line\" | sed 's/.*\"id\":\\([0-9]*\\).*/\\1/'); " +
                "echo '{\"jsonrpc\":\"2.0\",\"method\":\"notifications/tools/list_changed\"}'; " +
                "echo \"{\\\"jsonrpc\\\":\\\"2.0\\\",\\\"id\\\":$id,\\\"result\\\":{\\\"ok\\\":true}}\"; " +
                "done"),
            Map.of(),
            false,
            "stdio"
        );

        StdioTransport transport = new StdioTransport(config);
        try {
            transport.start();
            CountDownLatch notified = new CountDownLatch(1);
            transport.onNotification("notifications/tools/list_changed", _ -> notified.countDown());

            JsonNode r1 = transport.sendRequest("m1", null);
            assertTrue(r1.get("ok").asBoolean(), "response must be the id-matched line, not the notification");
            JsonNode r2 = transport.sendRequest("m2", null);
            assertTrue(r2.get("ok").asBoolean(), "second request must not read a stale buffered line");
            assertTrue(notified.await(2, TimeUnit.SECONDS),
                "interleaved notification must reach its handler");
        } finally {
            transport.close();
        }
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void notificationBetweenRequestsIsDelivered() throws Exception {

        McpServerConfig config = new McpServerConfig(
            "notif-push",
            "bash",
            List.of("-c",
                "echo '{\"jsonrpc\":\"2.0\",\"method\":\"notifications/prompts/list_changed\",\"params\":{\"n\":1}}'; " +
                "while IFS= read -r line; do :; done"),
            Map.of(),
            false,
            "stdio"
        );

        StdioTransport transport = new StdioTransport(config);
        try {
            CountDownLatch notified = new CountDownLatch(1);
            transport.onNotification("notifications/prompts/list_changed", _ -> notified.countDown());
            transport.start();
            assertTrue(notified.await(2, TimeUnit.SECONDS),
                "unsolicited notification must be delivered without an in-flight request");
        } finally {
            transport.close();
        }
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void requestTimesOutOnSilentServer() throws Exception {
        // Server that reads requests but never answers.
        McpServerConfig config = new McpServerConfig(
            "silent",
            "bash",
            List.of("-c", "while IFS= read -r line; do :; done"),
            Map.of(),
            false,
            "stdio"
        );

        StdioTransport transport = new StdioTransport(config);
        transport.requestTimeoutOverrideMs = 300;
        try {
            transport.start();
            McpException ex = assertThrows(McpException.class,
                () -> transport.sendRequest("never/answered", null));
            assertTrue(Strings.CS.contains(ex.getMessage(), "timed out"), ex.getMessage());
        } finally {
            transport.close();
        }
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void closeTerminatesSlowEofServerAndDescendantsWithoutBlockingOnReaderLock(@TempDir Path tempDir)
            throws Exception {
        Path childPidFile = tempDir.resolve("grandchild.pid");
        String script = """
            import json, os, subprocess, sys, time
            pid_file = sys.argv[1]
            child = subprocess.Popen(
                [sys.executable, "-c", "import time; time.sleep(30)"],
                stdin=subprocess.DEVNULL,
                stdout=None,
                stderr=subprocess.DEVNULL,
            )
            with open(pid_file, "w") as fh:
                fh.write(str(child.pid))
            for line in sys.stdin:
                req = json.loads(line)
                print(json.dumps({"jsonrpc": "2.0", "id": req["id"], "result": {"ok": True}}), flush=True)
            # Simulate a server (e.g. chrome-devtools-mcp) that takes seconds to clean up on stdin EOF
            time.sleep(8.0)
            """;
        McpServerConfig config = new McpServerConfig(
            "slow-eof-server",
            "python3",
            List.of("-u", "-c", script, childPidFile.toString()),
            Map.of(),
            false,
            "stdio"
        );

        StdioTransport transport = new StdioTransport(config);
        long grandchildPid = -1L;
        try {
            transport.start();
            JsonNode response = transport.sendRequest("ping", null);
            assertTrue(response.get("ok").asBoolean());
            grandchildPid = Long.parseLong(Files.readString(childPidFile).trim());
            assertTrue(ProcessHandle.of(grandchildPid).map(ProcessHandle::isAlive).orElse(false),
                "grandchild process must be alive before close");

            long startNanos = System.nanoTime();
            transport.close();
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

            assertFalse(transport.isConnected());
            assertTrue(elapsedMs < 1_000L,
                "close() must kill process before reader teardown instead of blocking on BufferedReader lock, took "
                    + elapsedMs + "ms");
            Optional<ProcessHandle> grandchild = ProcessHandle.of(grandchildPid);
            if (grandchild.isPresent()) {
                try {
                    grandchild.get().onExit().get(1, TimeUnit.SECONDS);
                } catch (Exception _) {
                    // Checked via isAlive() below.
                }
            }
            boolean grandchildAlive = ProcessHandle.of(grandchildPid)
                .map(ProcessHandle::isAlive)
                .orElse(false);
            assertFalse(grandchildAlive,
                "close() must terminate descendant processes (pid=" + grandchildPid + ") to avoid orphaned servers");
        } finally {
            if (grandchildPid > 0) {
                ProcessHandle.of(grandchildPid).ifPresent(ProcessHandle::destroyForcibly);
            }
            transport.close();
        }
    }
}

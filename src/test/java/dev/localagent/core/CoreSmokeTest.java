package dev.localagent.core;

import com.sun.net.httpserver.HttpServer;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** Dependency-free tests for the core: run with `java dev.localagent.core.CoreSmokeTest`. */
public class CoreSmokeTest {
    static int failures = 0;
    static int checks = 0;

    static void check(boolean ok, String name) {
        checks++;
        if (!ok) {
            failures++;
            System.out.println("FAIL: " + name);
        } else {
            System.out.println("ok:   " + name);
        }
    }

    // ---- fake Ollama ----------------------------------------------------------------
    static HttpServer server;
    static final Deque<Function<Map<String, Object>, String>> script = new ArrayDeque<>();
    static final List<Map<String, Object>> requests = new ArrayList<>();

    static String line(Object o) {
        return Json.stringify(o) + "\n";
    }

    static String text(String... tokens) {
        StringBuilder sb = new StringBuilder();
        for (String t : tokens) sb.append(line(Json.obj("message", Json.obj("role", "assistant", "content", t), "done", false)));
        sb.append(line(Json.obj("message", Json.obj("role", "assistant", "content", ""), "done", true)));
        return sb.toString();
    }

    static String toolCall(String name, Map<String, Object> args) {
        return line(Json.obj("message", Json.obj("role", "assistant", "content", "",
                "tool_calls", List.of(Json.obj("function", Json.obj("name", name, "arguments", args)))), "done", false))
                + line(Json.obj("message", Json.obj("role", "assistant", "content", ""), "done", true));
    }

    static void startServer() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/tags", ex -> {
            byte[] b = "{\"models\":[{\"name\":\"qwen3:14b\"},{\"name\":\"qwen3-coder:30b\"}]}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.createContext("/api/chat", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, Object> req = Json.asObj(Json.parse(body));
            synchronized (requests) {
                requests.add(req);
            }
            Function<Map<String, Object>, String> f = script.poll();
            String resp = f == null ? text("(script exhausted)") : f.apply(req);
            int status = 200;
            if (resp.startsWith("400:")) {
                status = 400;
                resp = resp.substring(4);
            }
            byte[] b = resp.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(status, b.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(b);
            }
        });
        server.start();
    }

    // ---- recording events -----------------------------------------------------------
    static class Rec implements Agent.Events {
        final StringBuilder tokens = new StringBuilder();
        final List<String> states = new ArrayList<>();
        final List<Proposal> proposals = new ArrayList<>();
        final List<String> errors = new ArrayList<>();
        volatile boolean approve = true;
        volatile Agent agent;
        volatile boolean cancelOnProposal = false;

        public void token(String t) { tokens.append(t); }
        public void newSegment() { tokens.append("|"); }
        public void status(String s) { }
        public void proposal(Proposal p) {
            proposals.add(p);
            if (cancelOnProposal) { agent.cancel(); return; }
            agent.resolve(p.id, approve);
        }
        public void proposalState(String id, String state, String detail) { states.add(id + ":" + state); }
        public void commandOutput(String id, String text) { live.append(text); }
        final StringBuilder live = new StringBuilder();
        public void error(String m) { errors.add(m); }
        public void done() { }
    }

    static Config cfg() {
        return new Config("http://127.0.0.1:" + server.getAddress().getPort(), "30m", 0, true);
    }

    static String lastToolMessage() {
        Map<String, Object> last = requests.get(requests.size() - 1);
        List<Object> msgs = Json.asList(last.get("messages"));
        for (int i = msgs.size() - 1; i >= 0; i--) {
            Map<String, Object> m = Json.asObj(msgs.get(i));
            if ("tool".equals(m.get("role"))) return Json.str(m, "content");
        }
        return "";
    }

    static List<String> toolNames(Map<String, Object> req) {
        List<String> names = new ArrayList<>();
        for (Object t : Json.asList(req.get("tools"))) {
            names.add(Json.str(Json.asObj(Json.asObj(t).get("function")), "name"));
        }
        return names;
    }

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("lca-test");
        Files.createDirectories(dir.resolve("src/main"));
        String hello = "package demo;\n\npublic class Hello {\n    int a = 1;\n    int b = 2;\n    int c = 3;\n    int d = 4;\n    void run() {\n        System.out.println(\"hi\");\n    }\n}\n";
        Files.writeString(dir.resolve("src/main/Hello.java"), hello);
        Files.writeString(dir.resolve("dup.txt"), "x\nx\n");
        Files.createDirectories(dir.resolve("node_modules/foo"));
        Files.writeString(dir.resolve("node_modules/foo/index.js"), "//");
        startServer();

        // ---- JSON ----
        Object parsed = Json.parse("{\"a\":[1,2.5,true,null,\"x\\n\\u00e9\"],\"b\":{\"c\":\"\\\"q\\\"\"}}");
        String round = Json.stringify(parsed);
        check(round.equals("{\"a\":[1,2.5,true,null,\"x\\né\"],\"b\":{\"c\":\"\\\"q\\\"\"}}"), "json round trip: " + round);

        // ---- workspace sandbox ----
        FsWorkspace ws = new FsWorkspace(dir);
        for (String bad : new String[]{"../secret", "/etc/passwd", "a/../../b", "C:\\Windows\\x", ".git/config"}) {
            boolean threw = false;
            try {
                if (bad.equals(".git/config")) ws.write(bad, "x"); else ws.resolve(bad);
            } catch (ToolException e) {
                threw = true;
            }
            check(threw, "sandbox rejects " + bad);
        }
        List<String> files = ws.listFiles(100);
        check(files.contains("src/main/Hello.java") && files.stream().noneMatch(f -> f.contains("node_modules")), "list skips node_modules: " + files);

        // ---- models ----
        check(OllamaClient.listModels(cfg().ollamaUrl).equals(List.of("qwen3-coder:30b", "qwen3:14b")), "model list");

        // ---- Ask mode: read, stream, no write tools ----
        Rec rec = new Rec();
        Agent agent = new Agent(ws, CoreSmokeTest::cfg, rec);
        rec.agent = agent;
        script.add(r -> toolCall("read_file", Json.obj("path", "src/main/Hello.java")));
        script.add(r -> text("It has ", "a Hello class."));
        agent.send("qwen3:14b", Agent.Mode.ASK, "What is in Hello?", "src/main/Hello.java", hello);
        check(rec.tokens.toString().equals("|It has a Hello class."), "ask: streamed tokens '" + rec.tokens + "'");
        check(toolNames(requests.get(0)).equals(List.of("list_workspace_files", "read_file")), "ask: only read tools offered " + toolNames(requests.get(0)));
        check(lastToolMessage().contains("class Hello"), "ask: tool result fed back");
        check(Json.asObj(requests.get(0)).get("think").equals(Boolean.FALSE), "think:false sent");
        check("30m".equals(requests.get(0).get("keep_alive")), "keep_alive sent");
        check(Json.str(Json.asObj(Json.asList(requests.get(0).get("messages")).get(1)), "content").startsWith("Active file: src/main/Hello.java"), "active file context included");

        // Ask mode must refuse writes even if the model tries
        script.add(r -> toolCall("edit_file", Json.obj("path", "dup.txt", "old_string", "x\nx", "new_string", "y")));
        script.add(r -> text("ok"));
        agent.send("qwen3:14b", Agent.Mode.ASK, "edit it", null, null);
        check(lastToolMessage().contains("not available in Ask mode") && rec.proposals.isEmpty(), "ask: edit_file refused");

        // ---- Agent mode: precise edit -> approve -> undo ----
        rec = new Rec(); agent = new Agent(ws, CoreSmokeTest::cfg, rec); rec.agent = agent;
        script.add(r -> toolCall("edit_file", Json.obj("path", "src/main/Hello.java",
                "old_string", "        System.out.println(\"hi\");", "new_string", "        System.out.println(\"hello world\");")));
        script.add(r -> text("Done."));
        agent.send("qwen3:14b", Agent.Mode.AGENT, "change greeting", null, null);
        String edited = Files.readString(dir.resolve("src/main/Hello.java"));
        check(edited.equals(hello.replace("\"hi\"", "\"hello world\"")), "agent: only the targeted line changed");
        check(toolNames(requests.get(requests.size() - 2)).containsAll(List.of("edit_file", "create_file", "run_command")), "agent: write tools offered");
        Proposal p = rec.proposals.get(0);
        check(p.added == 1 && p.removed == 1, "preview counts +1/-1 (" + p.added + "/" + p.removed + ")");
        check(p.preview.contains("-        System.out.println(\"hi\");") && p.preview.contains("+        System.out.println(\"hello world\");"), "preview shows -/+ lines: " + p.preview);
        check(p.preview.get(0).equals("     int d = 4;"), "preview context line: '" + p.preview.get(0) + "'");
        check(rec.states.contains(p.id + ":applied"), "state applied");
        agent.undo(p.id);
        check(Files.readString(dir.resolve("src/main/Hello.java")).equals(hello), "undo restores original");
        check(rec.states.contains(p.id + ":undone"), "state undone");

        // undo refuses if file changed meanwhile
        script.add(r -> toolCall("edit_file", Json.obj("path", "src/main/Hello.java", "old_string", "int a = 1;", "new_string", "int a = 100;")));
        script.add(r -> text("Done."));
        agent.send("qwen3:14b", Agent.Mode.AGENT, "x", null, null);
        String id2 = rec.proposals.get(rec.proposals.size() - 1).id;
        Files.writeString(dir.resolve("src/main/Hello.java"), Files.readString(dir.resolve("src/main/Hello.java")) + "// user edit\n");
        agent.undo(id2);
        check(rec.states.contains(id2 + ":undoFailed"), "undo refuses after user edited the file");
        Files.writeString(dir.resolve("src/main/Hello.java"), hello);

        // ---- reject leaves file untouched ----
        rec.approve = false;
        script.add(r -> toolCall("edit_file", Json.obj("path", "src/main/Hello.java", "old_string", "int b = 2;", "new_string", "int b = 22;")));
        script.add(r -> text("ok"));
        agent.send("qwen3:14b", Agent.Mode.AGENT, "x", null, null);
        check(Files.readString(dir.resolve("src/main/Hello.java")).equals(hello), "reject: file untouched");
        check(lastToolMessage().contains("rejected"), "reject: model told");
        rec.approve = true;

        // ---- ambiguous / missing matches are errors fed back, no proposal ----
        int before = rec.proposals.size();
        script.add(r -> toolCall("edit_file", Json.obj("path", "dup.txt", "old_string", "x", "new_string", "y")));
        script.add(r -> toolCall("edit_file", Json.obj("path", "dup.txt", "old_string", "zzz", "new_string", "y")));
        script.add(r -> text("ok"));
        agent.send("qwen3:14b", Agent.Mode.AGENT, "x", null, null);
        check(rec.proposals.size() == before, "ambiguous/missing edits produce no proposal");
        check(lastToolMessage().contains("not found"), "missing match error reaches model");
        List<Object> msgs = Json.asList(requests.get(requests.size() - 1).get("messages"));
        boolean sawMulti = false;
        for (Object m : msgs) if (String.valueOf(Json.asObj(m).get("content")).contains("more than once")) sawMulti = true;
        check(sawMulti, "multi-match error reaches model");

        // ---- create + undo ----
        script.add(r -> toolCall("create_file", Json.obj("path", "src/new/Util.java", "content", "class Util {}\n")));
        script.add(r -> text("ok"));
        agent.send("qwen3:14b", Agent.Mode.AGENT, "x", null, null);
        Proposal cp = rec.proposals.get(rec.proposals.size() - 1);
        check(cp.kind == Proposal.Kind.CREATE && Files.exists(dir.resolve("src/new/Util.java")), "create: file written after approve");
        check(cp.preview.equals(List.of("+class Util {}")), "create preview " + cp.preview);
        agent.undo(cp.id);
        check(!Files.exists(dir.resolve("src/new/Util.java")), "create: undo deletes");
        script.add(r -> toolCall("create_file", Json.obj("path", "dup.txt", "content", "z")));
        script.add(r -> text("ok"));
        agent.send("qwen3:14b", Agent.Mode.AGENT, "x", null, null);
        check(lastToolMessage().contains("already exists"), "create over existing refused");

        // ---- run_command ----
        script.add(r -> toolCall("run_command", Json.obj("command", "echo hi-from-shell && pwd")));
        script.add(r -> text("ok"));
        agent.send("qwen3:14b", Agent.Mode.AGENT, "x", null, null);
        String out = lastToolMessage();
        check(out.contains("exit code 0") && out.contains("hi-from-shell") && out.contains(dir.getFileName().toString()), "command ran in project root: " + out.replace('\n', ' '));
        rec.approve = false;
        script.add(r -> toolCall("run_command", Json.obj("command", "touch should-not-exist")));
        script.add(r -> text("ok"));
        agent.send("qwen3:14b", Agent.Mode.AGENT, "x", null, null);
        check(!Files.exists(dir.resolve("should-not-exist")), "rejected command not executed");
        rec.approve = true;

        // ---- live output + background commands ----
        Agent.backgroundWaitSeconds = 1;
        rec.live.setLength(0);
        script.add(r -> toolCall("run_command", Json.obj("command", "echo first; sleep 1; echo second")));
        script.add(r -> text("ok"));
        agent.send("qwen3:14b", Agent.Mode.AGENT, "x", null, null);
        check(rec.live.toString().contains("second"), "command output streamed live");
        script.add(r -> toolCall("run_command", Json.obj("command", "echo server-up; sleep 60", "background", Boolean.TRUE)));
        script.add(r -> text("ok"));
        long t0 = System.currentTimeMillis();
        agent.send("qwen3:14b", Agent.Mode.AGENT, "x", null, null);
        String bgId = rec.proposals.get(rec.proposals.size() - 1).id;
        check(System.currentTimeMillis() - t0 < 15000, "background command returns control to the model quickly");
        check(lastToolMessage().contains("still running in the background") && lastToolMessage().contains("server-up"), "model told it is running in background: " + lastToolMessage().replace('\n', ' '));
        check(rec.states.contains(bgId + ":background"), "state background");
        agent.stopCommand(bgId);
        Thread.sleep(1500);
        check(rec.states.contains(bgId + ":stopped"), "stop button kills background process -> stopped");
        script.add(r -> toolCall("run_command", Json.obj("command", "sleep 60")));
        script.add(r -> text("ok"));
        Agent.backgroundWaitSeconds = 1;
        // foreground command stopped from its card
        final Agent fAgent = agent; final Rec fRec = rec;
        Thread stopper = new Thread(() -> {
            try { Thread.sleep(1500); } catch (InterruptedException e) { return; }
            fAgent.stopCommand(fRec.proposals.get(fRec.proposals.size() - 1).id);
        });
        stopper.start();
        agent.send("qwen3:14b", Agent.Mode.AGENT, "x", null, null);
        check(lastToolMessage().startsWith("stopped by user"), "foreground command stopped by user: " + lastToolMessage().split("\n")[0]);

        // ---- IDE terminal routing ----
        final List<String> termCmds = new ArrayList<>();
        Rec recT = new Rec();
        Config tcfg = new Config(cfg().ollamaUrl, "30m", 0, true, "background");
        Agent agentT = new Agent(ws, () -> tcfg, recT, termCmds::add);
        recT.agent = agentT;
        script.add(r -> toolCall("run_command", Json.obj("command", "npm run dev", "background", Boolean.TRUE)));
        script.add(r -> text("ok"));
        agentT.send("qwen3:14b", Agent.Mode.AGENT, "x", null, null);
        check(termCmds.equals(List.of("npm run dev")), "background command is sent to the IDE terminal: " + termCmds);
        check(recT.states.contains(recT.proposals.get(0).id + ":terminal"), "state terminal");
        script.add(r -> toolCall("run_command", Json.obj("command", "echo captured-here")));
        script.add(r -> text("ok"));
        agentT.send("qwen3:14b", Agent.Mode.AGENT, "x", null, null);
        check(termCmds.size() == 1 && lastToolMessage().contains("captured-here"), "foreground command still captured in 'background' mode");
        Agent agentF = new Agent(ws, () -> tcfg, recT, c -> { throw new RuntimeException("no terminal"); });
        recT.agent = agentF;
        script.add(r -> toolCall("run_command", Json.obj("command", "echo fallback-ok", "background", Boolean.TRUE)));
        script.add(r -> text("ok"));
        agentF.send("qwen3:14b", Agent.Mode.AGENT, "x", null, null);
        check(lastToolMessage().contains("fallback-ok") || lastToolMessage().contains("still running"), "terminal failure falls back to captured run: " + lastToolMessage().replace('\n',' '));

        // ---- think unsupported -> retry without ----
        Function<Map<String, Object>, String> thinkFn = r -> r.containsKey("think") ? "400:{\"error\":\"\\\"qwen3-coder:30b\\\" does not support thinking\"}" : text("fine");
        script.add(thinkFn);
        script.add(thinkFn); // the retry is a second request
        Rec rec2 = new Rec();
        Agent agent2 = new Agent(ws, CoreSmokeTest::cfg, rec2); rec2.agent = agent2;
        agent2.send("qwen3-coder:30b", Agent.Mode.ASK, "hi", null, null);
        check(rec2.tokens.toString().equals("fine") && rec2.errors.isEmpty(), "think 400 retried without think");

        // ---- stop while waiting for approval ----
        Rec rec3 = new Rec();
        Agent agent3 = new Agent(ws, CoreSmokeTest::cfg, rec3); rec3.agent = agent3; rec3.cancelOnProposal = true;
        script.add(r -> toolCall("edit_file", Json.obj("path", "src/main/Hello.java", "old_string", "int c = 3;", "new_string", "int c = 33;")));
        script.add(r -> text("unreachable"));
        agent3.send("qwen3:14b", Agent.Mode.AGENT, "x", null, null);
        check(Files.readString(dir.resolve("src/main/Hello.java")).equals(hello) && rec3.tokens.indexOf("unreachable") < 0, "stop during approval: nothing applied, loop ended");
        script.clear();

        // ---- Ollama down -> friendly error ----
        Rec rec4 = new Rec();
        Agent agent4 = new Agent(ws, () -> new Config("http://127.0.0.1:1", "", 0, false), rec4); rec4.agent = agent4;
        agent4.send("m", Agent.Mode.ASK, "hi", null, null);
        check(rec4.errors.size() == 1 && rec4.errors.get(0).contains("Cannot reach Ollama"), "friendly error when Ollama is down: " + rec4.errors);

        // ---- "Let me check X:" without a tool call -> nudged to make the call ----
        check(Agent.announcesNextStep("I'll check the Task model.\nLet me check the service directory:"), "announce: trailing colon");
        check(Agent.announcesNextStep("Now I'll read TaskService.java"), "announce: now I'll");
        check(!Agent.announcesNextStep("I changed the greeting in Hello.java."), "announce: summary is final");
        check(!Agent.announcesNextStep("Should I also add tests?"), "announce: question is final");
        check(!Agent.announcesNextStep("Here it is:\n```java\nint x;\n```"), "announce: code answer is final");
        Rec rec5 = new Rec();
        Agent agent5 = new Agent(ws, CoreSmokeTest::cfg, rec5); rec5.agent = agent5;
        int before5 = requests.size();
        script.add(r -> text("Let me check the service directory:"));
        script.add(r -> toolCall("list_workspace_files", Json.obj()));
        script.add(r -> text("All good."));
        agent5.send("qwen3:14b", Agent.Mode.AGENT, "look around", null, null);
        check(requests.size() - before5 == 3, "nudge: model asked again after announcing (" + (requests.size() - before5) + " requests)");
        check(lastToolMessage().contains("src/main/Hello.java"), "nudge: the tool was then called");
        // the same reply in Ask mode is not nudged
        int before6 = requests.size();
        script.add(r -> text("Let me check the service directory:"));
        agent5.send("qwen3:14b", Agent.Mode.ASK, "look", null, null);
        check(requests.size() - before6 == 1, "nudge: not in Ask mode");

        // ---- Ask turns earlier in the chat -> Agent mode is told it can edit now ----
        script.add(r -> text("done"));
        agent5.send("qwen3:14b", Agent.Mode.AGENT, "now edit", null, null);
        String sys = Json.str(Json.asObj(Json.asList(requests.get(requests.size() - 1).get("messages")).get(0)), "content");
        check(sys.contains("You are now in AGENT mode"), "mode switch note in system prompt");

        // ---- history is kept inside the context window ----
        List<Map<String, Object>> hist = new ArrayList<>();
        String big = "x".repeat(5000);
        for (int i = 0; i < 10; i++) {
            hist.add(Json.obj("role", "user", "content", "turn " + i));
            hist.add(Json.obj("role", "assistant", "content", "", "tool_calls", List.of(Json.obj("function", Json.obj("name", "read_file")))));
            hist.add(Json.obj("role", "tool", "tool_name", "read_file", "content", big));
            hist.add(Json.obj("role", "assistant", "content", "ok " + i));
        }
        List<Map<String, Object>> fit = Agent.fitHistory(hist, 1_000_000, 0);
        check(fit.size() == hist.size() && Json.str(fit.get(2), "content").length() < 2000
                && Json.str(fit.get(38), "content").length() == 5000, "fit: old tool output shortened, recent kept");
        fit = Agent.fitHistory(hist, 3000, 1000);
        check(fit.size() < hist.size() && "user".equals(fit.get(0).get("role"))
                && "ok 9".equals(Json.str(fit.get(fit.size() - 1), "content")), "fit: oldest turns dropped at a user message");
        check(hist.size() == 40 && Json.str(hist.get(2), "content").length() == 5000, "fit: original history untouched");

        // ---- history snapshot / restore ----
        Agent agent7 = new Agent(ws, CoreSmokeTest::cfg, new Rec());
        agent7.restoreHistory(agent5.historySnapshot(), true);
        check(agent7.historySnapshot().size() == agent5.historySnapshot().size() && agent7.hadAskTurns(), "history restored");

        server.stop(0);
        System.out.println("\n" + (checks - failures) + "/" + checks + " checks passed");
        System.exit(failures == 0 ? 0 : 1);
    }
}

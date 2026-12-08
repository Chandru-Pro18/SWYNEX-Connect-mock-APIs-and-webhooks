import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.Scanner;

public class MockIntegration {

    // ---------- shared variables ----------
    // volatile = safe to share between main and the server thread
    static volatile String currentInput = "";   // JSON file the mock API serves right now
    static String baseUrl = "";        // example: http://127.0.0.1:54321
    static HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    static PrintWriter log;            // output/integration-log.csv
    static int callNo = 0;

    // counters for the scenario that is running now
    static int apiStatus, nEvents, nAssigned, nFollowUp, nEscalated, nClosed, nReview;
    static int nWebhookOk, nBaselineMatch;
    static volatile int serverAccepted;         // counted by the webhook (server side)

    // ---------- main ----------
    public static void main(String[] args) throws Exception {
        new File("output").mkdirs();
        log = new PrintWriter("output/integration-log.csv");
        log.println("scenario,call_no,method,endpoint,http_status,event_id,detail");

        HttpServer server = startServer();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        System.out.println("Mock server started at " + baseUrl + " (this computer only)");

        try {
            HttpResponse<String> health = send("setup", "GET", "/api/health", "", "");
            System.out.println("Health check: HTTP " + health.statusCode() + " " + health.body());

            // Scenario 1: normal input (24 practice events)
            runScenario("normal", "input/mock-input.json");
            compareWithTask1();
            String t1 = summary() + "; matches Task 1=" + nBaselineMatch + " of " + nEvents;

            // Scenario 2: empty input
            runScenario("empty", "input/empty-input.json");
            String t2 = summary();

            // Scenario 3: synthetic events that break the rules
            runScenario("synthetic", "input/synthetic-test-events.json");
            String t3 = summary();

            // Test 4: webhook receives a payload without lead_id
            System.out.println("\n=== direct test: bad webhook payload ===");
            String badPayload = "{\"event_id\":\"SYN-EVENT-0099\",\"state\":\"ASSIGNED\","
                    + "\"owner\":\"Enterprise Sales Team\",\"reason\":\"test\"}";
            HttpResponse<String> r4 = send("direct-test", "POST", "/webhook/lead-routed", badPayload, "SYN-EVENT-0099");
            String t4 = "HTTP " + r4.statusCode() + " with message: " + getValue(r4.body(), "error");
            System.out.println(t4);

            // Test 5: endpoint that does not exist
            System.out.println("\n=== direct test: unknown endpoint ===");
            HttpResponse<String> r5 = send("direct-test", "GET", "/api/unknown", "", "");
            String t5 = "HTTP " + r5.statusCode();
            System.out.println(t5);

            // ---------- validation table ----------
            PrintWriter v = new PrintWriter("output/validation-results.csv");
            v.println("test_id,test_case,expected,observed,pass_fail,evidence");

            String e1 = "API HTTP 200; events=24; ASSIGNED=5; FOLLOW_UP=5; ESCALATED=5; CLOSED=9; "
                    + "NEEDS_REVIEW=0; webhook HTTP 200=24 of 24; server accepted=24; matches Task 1=24 of 24";
            String e2 = "API HTTP 200; events=0; ASSIGNED=0; FOLLOW_UP=0; ESCALATED=0; CLOSED=0; "
                    + "NEEDS_REVIEW=0; webhook HTTP 200=0 of 0; server accepted=0";
            String e3 = "API HTTP 200; events=4; ASSIGNED=1; FOLLOW_UP=0; ESCALATED=0; CLOSED=0; "
                    + "NEEDS_REVIEW=3; webhook HTTP 200=4 of 4; server accepted=4";
            String e4 = "HTTP 400 with message: lead_id is missing";
            String e5 = "HTTP 404";

            int passed = 0;
            passed += record(v, "T01", "Normal input", e1, t1,
                    "output/normal-routed-output.csv; output/integration-log.csv; evidence/run-log.txt");
            passed += record(v, "T02", "Missing or empty input", e2, t2,
                    "output/empty-routed-output.csv (header only); output/integration-log.csv; evidence/run-log.txt");
            passed += record(v, "T03", "Constraint violation", e3, t3,
                    "output/synthetic-routed-output.csv; output/integration-log.csv; evidence/run-log.txt");
            passed += record(v, "T04", "Webhook rejects bad payload", e4, t4,
                    "output/integration-log.csv (direct-test POST); evidence/run-log.txt");
            passed += record(v, "T05", "Unknown endpoint", e5, t5,
                    "output/integration-log.csv (direct-test GET); evidence/run-log.txt");
            v.close();

            System.out.println("\nValidation: " + passed + " of 5 cases passed (see output/validation-results.csv)");
        } finally {
            log.close();
            server.stop(0);
        }
    }

    // ---------- one scenario: API -> route -> webhook ----------
    static void runScenario(String name, String inputFile) throws Exception {
        apiStatus = 0; nEvents = 0; nAssigned = 0; nFollowUp = 0; nEscalated = 0;
        nClosed = 0; nReview = 0; nWebhookOk = 0; nBaselineMatch = 0; serverAccepted = 0;
        currentInput = inputFile;

        System.out.println("\n=== scenario: " + name + " (" + inputFile + ") ===");
        PrintWriter out = new PrintWriter("output/" + name + "-routed-output.csv");
        out.println("event_id,lead_id,segment,status,attempt,route_state,owner,reason,webhook_status");

        // Step 1: ask the mock API for the events
        HttpResponse<String> res = send(name, "GET", "/api/events", "", "");
        apiStatus = res.statusCode();
        System.out.println("GET /api/events -> HTTP " + apiStatus);
        String body = res.body().trim();

        if (apiStatus != 200 || !body.startsWith("[") || !body.endsWith("]")) {
            System.out.println("API did not return a JSON list. Nothing to route.");
            out.close();
            return;
        }

        String[] events = splitObjects(body);
        nEvents = events.length;
        if (nEvents == 0) {
            System.out.println("No events received. Nothing to route and no webhook calls.");
            out.close();
            return;
        }

        // Step 2 and 3: route each event, then send the result to the webhook
        for (int i = 0; i < events.length; i++) {
            String[] f = {
                getValue(events[i], "event_id"),
                getValue(events[i], "lead_id"),
                getValue(events[i], "segment"),
                getValue(events[i], "status"),
                getValue(events[i], "attempt")
            };
            String[] r = route(f);   // r[0]=state, r[1]=owner, r[2]=reason

            String payload = "{\"event_id\":\"" + f[0] + "\",\"lead_id\":\"" + f[1]
                    + "\",\"state\":\"" + r[0] + "\",\"owner\":\"" + r[1]
                    + "\",\"reason\":\"" + r[2] + "\"}";
            HttpResponse<String> wh = send(name, "POST", "/webhook/lead-routed", payload, f[0]);
            if (wh.statusCode() == 200) {
                nWebhookOk++;
            }

            out.println(f[0] + "," + f[1] + "," + f[2] + "," + f[3] + "," + f[4] + ","
                    + r[0] + "," + r[1] + "," + r[2] + "," + wh.statusCode());
            System.out.println(f[0] + " -> " + r[0] + " (" + r[1] + ")  webhook HTTP " + wh.statusCode());
        }
        out.close();
        System.out.println(summary());
    }

    // ---------- routing rules (same as Task 1) ----------
    static String[] route(String[] f) {
        String problem = validate(f);
        if (!problem.equals("")) {
            nReview++;
            return new String[] {"NEEDS_REVIEW", "Operations Reviewer", problem};
        } else if (f[3].equals("closed")) {
            nClosed++;
            return new String[] {"CLOSED", "No owner", "status is closed"};
        } else if (f[4].equals("3")) {
            nEscalated++;
            return new String[] {"ESCALATED", getTeam(f[2]) + " Team Lead", "not closed and attempt is 3"};
        } else if (f[3].equals("open")) {
            nAssigned++;
            return new String[] {"ASSIGNED", getTeam(f[2]) + " Sales Team", "status is open and attempt below 3"};
        } else {
            nFollowUp++;
            return new String[] {"FOLLOW_UP", getTeam(f[2]) + " Sales Team", "status is pending and attempt below 3"};
        }
    }

    // Returns "" if the event is valid, otherwise returns the problem
    static String validate(String[] f) {
        String[] names = {"event_id", "lead_id", "segment", "status", "attempt"};
        for (int i = 0; i < 5; i++) {
            if (f[i].trim().equals("")) {
                return names[i] + " is missing";
            }
        }
        if (getTeam(f[2]).equals("")) {
            return "unknown segment";
        }
        if (!f[3].equals("open") && !f[3].equals("pending") && !f[3].equals("closed")) {
            return "unknown status";
        }
        if (!f[4].equals("1") && !f[4].equals("2") && !f[4].equals("3")) {
            return "attempt must be 1 to 3";
        }
        return "";
    }

    // Segment name to team name
    static String getTeam(String segment) {
        switch (segment) {
            case "Enterprise":
                return "Enterprise";
            case "Mid-market":
                return "Mid-market";
            case "Small business":
                return "SMB";
            default:
                return "";
        }
    }

    // ---------- mock server (the "other side") ----------
    static HttpServer startServer() throws IOException {
        // 127.0.0.1 = this computer only, port 0 = pick any free port
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/health", ex -> handleHealth(ex));
        server.createContext("/api/events", ex -> handleEvents(ex));
        server.createContext("/webhook/lead-routed", ex -> handleWebhook(ex));
        server.start();
        return server;
    }

    // GET /api/health
    static void handleHealth(HttpExchange ex) throws IOException {
        if (!ex.getRequestMethod().equals("GET")) {
            reply(ex, 405, "{\"error\":\"use GET\"}");
            return;
        }
        reply(ex, 200, "{\"status\":\"ok\"}");
    }

    // GET /api/events : returns the JSON file as the response body
    static void handleEvents(HttpExchange ex) throws IOException {
        if (!ex.getRequestMethod().equals("GET")) {
            reply(ex, 405, "{\"error\":\"use GET\"}");
            return;
        }
        if (!new File(currentInput).exists()) {
            reply(ex, 500, "{\"error\":\"input file not found\"}");
            return;
        }
        reply(ex, 200, Files.readString(Paths.get(currentInput)));
    }

    // POST /webhook/lead-routed : checks the payload and answers 200 or 400
    static void handleWebhook(HttpExchange ex) throws IOException {
        if (!ex.getRequestMethod().equals("POST")) {
            reply(ex, 405, "{\"error\":\"use POST\"}");
            return;
        }
        String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);

        String[] required = {"event_id", "lead_id", "state", "owner", "reason"};
        for (int i = 0; i < required.length; i++) {
            if (getValue(body, required[i]).equals("")) {
                reply(ex, 400, "{\"error\":\"" + required[i] + " is missing\"}");
                return;
            }
        }
        String state = getValue(body, "state");
        if (!state.equals("ASSIGNED") && !state.equals("FOLLOW_UP") && !state.equals("ESCALATED")
                && !state.equals("CLOSED") && !state.equals("NEEDS_REVIEW")) {
            reply(ex, 400, "{\"error\":\"state is not allowed\"}");
            return;
        }
        serverAccepted++;
        reply(ex, 200, "{\"received\":true,\"event_id\":\"" + getValue(body, "event_id") + "\"}");
    }

    // Sends the response back
    static void reply(HttpExchange ex, int status, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        OutputStream os = ex.getResponseBody();
        os.write(bytes);
        os.close();
    }

    // ---------- client helper (calls the mock server and logs the call) ----------
    static HttpResponse<String> send(String scenario, String method, String path, String body, String eventId)
            throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + path))
                .timeout(Duration.ofSeconds(5));
        if (method.equals("POST")) {
            b.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        } else {
            b.GET();
        }
        HttpResponse<String> res = client.send(b.build(), HttpResponse.BodyHandlers.ofString());

        callNo++;
        String detail = "ok";
        if (res.statusCode() != 200) {
            detail = getValue(res.body(), "error");
            if (detail.equals("")) {
                detail = "error";
            }
        }
        log.println(scenario + "," + callNo + "," + method + "," + path + ","
                + res.statusCode() + "," + eventId + "," + detail);
        return res;
    }

    // ---------- small JSON helpers (flat objects only) ----------
    // Cuts "[ {..}, {..} ]" into one text per object
    static String[] splitObjects(String json) {
        String body = json.trim();
        body = body.substring(1, body.length() - 1).trim();   // remove [ and ]
        if (body.equals("")) {
            return new String[0];
        }
        String[] parts = body.split("\\}");
        for (int i = 0; i < parts.length; i++) {
            parts[i] = parts[i].trim();
            if (parts[i].startsWith(",")) {
                parts[i] = parts[i].substring(1).trim();
            }
        }
        return parts;
    }

    // Finds "key": value inside one object. Missing key or null gives ""
    static String getValue(String obj, String key) {
        int k = obj.indexOf("\"" + key + "\"");
        if (k == -1) {
            return "";
        }
        int colon = obj.indexOf(":", k);
        if (colon == -1) {
            return "";
        }
        String rest = obj.substring(colon + 1).trim();
        String value;
        if (rest.startsWith("\"")) {
            int end = rest.indexOf("\"", 1);
            if (end == -1) {
                return "";
            }
            value = rest.substring(1, end);
        } else {
            int end = rest.indexOf(",");
            if (end == -1) {
                end = rest.length();
            }
            value = rest.substring(0, end).replace("}", "").trim();
        }
        if (value.equals("null")) {
            return "";
        }
        return value.trim();
    }

    // ---------- checks and reports ----------
    static String summary() {
        return "API HTTP " + apiStatus + "; events=" + nEvents + "; ASSIGNED=" + nAssigned
                + "; FOLLOW_UP=" + nFollowUp + "; ESCALATED=" + nEscalated + "; CLOSED=" + nClosed
                + "; NEEDS_REVIEW=" + nReview + "; webhook HTTP 200=" + nWebhookOk + " of " + nEvents
                + "; server accepted=" + serverAccepted;
    }

    // Compares output/normal-routed-output.csv with the Task 1 result (first 8 columns)
    static void compareWithTask1() throws Exception {
        Scanner a = new Scanner(new File("input/task1-routed-output.csv"));
        Scanner b = new Scanner(new File("output/normal-routed-output.csv"));
        a.nextLine();   // skip header
        b.nextLine();
        while (a.hasNextLine() && b.hasNextLine()) {
            String t1 = a.nextLine();
            String t2 = b.nextLine();
            t2 = t2.substring(0, t2.lastIndexOf(","));   // remove webhook_status
            if (t1.equals(t2)) {
                nBaselineMatch++;
            }
        }
        a.close();
        b.close();
        System.out.println("Task 1 comparison: " + nBaselineMatch + " of " + nEvents + " rows are identical");
    }

    // Writes one row of the validation table. Returns 1 for PASS, 0 for FAIL
    static int record(PrintWriter v, String id, String testCase, String expected, String observed, String evidence) {
        boolean pass = expected.equals(observed);
        String result = pass ? "PASS" : "FAIL";
        v.println(id + "," + testCase + "," + expected + "," + observed + "," + result + "," + evidence);
        System.out.println(id + " " + testCase + ": " + result);
        return pass ? 1 : 0;
    }
}

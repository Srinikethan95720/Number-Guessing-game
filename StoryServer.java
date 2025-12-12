package com.example.story;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

/**
 * Simple standalone HTTP server (no external framework) serving a single endpoint:
 * /checkChoice?scenario=X&choice=Y and static index.html.
 */
public class StoryServer {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public static void main(String[] args) throws IOException {
        int port = Integer.parseInt(System.getProperty("server.port", "8082"));
    
    // Record server start time for cache-busting/version detection
    SERVER_START = System.currentTimeMillis();
    HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);

    // Game endpoints
    server.createContext("/checkChoice", new CheckChoiceHandler());
    server.createContext("/scenarios", new ScenariosHandler());
    server.createContext("/restart", new RestartHandler());
    server.createContext("/currentStage", new CurrentStageHandler());
    server.createContext("/lifeSummary", new LifeSummaryHandler());
    server.createContext("/version", new VersionHandler());
    server.createContext("/health", new HealthHandler());
    // Static root & assets
    server.createContext("/", new RootHandler());

    // Use a bounded fixed thread pool to avoid unbounded thread creation under bursty traffic
    int threads = Math.max(4, Runtime.getRuntime().availableProcessors() * 2);
    System.out.println("Using server thread pool size: " + threads);
    server.setExecutor(Executors.newFixedThreadPool(threads));
        System.out.println("Story server running on http://localhost:" + port + "/");
        server.start();
        // Prevent JVM exit if HttpServer uses daemon threads in this environment
        try {
            new CountDownLatch(1).await();
        } catch (InterruptedException ie) {
            System.err.println("Server main thread interrupted, shutting down.");
        }
    }

    // Server start timestamp (assigned in main)
    private static long SERVER_START;

    // Simple request logger to help diagnose transient failures
    private static void logRequest(HttpExchange exchange){
        try {
            String addr = exchange.getRemoteAddress() == null ? "-" : exchange.getRemoteAddress().toString();
            System.out.println("REQ " + exchange.getRequestMethod() + " " + exchange.getRequestURI() + " from " + addr);
        } catch (Exception e){
            // swallow logging errors
            System.err.println("Failed to log request: " + e.getMessage());
        }
    }

    // ---------------------- Scenario Model (seed set + procedural extension) ----------------------
    private record Scenario(int id, String label, String text, boolean isCrimeFork) {}
    private record CrimeOption(int choice, String label) {}
    private static final List<Scenario> SCENARIOS = List.of(
        new Scenario(1, "Birth", "You are about to enter the world. Guess a number.", false),
        new Scenario(2, "School Route", "Elementary school adventures await. Guess your academic performance.", false),
        new Scenario(3, "College Enrollment", "Entrance exams & applications. Guess within the acceptance range.", false),
        new Scenario(4, "Marriage Route", "Planning your wedding and future together. Guess the perfect harmony.", false),
        new Scenario(5, "Crime Fork", "A dark temptation. Choose a crime path then guess.", true),
        new Scenario(6, "Mafia Threat", "Gangster Ganesh is here. Guess persuasive number.", false)
    );
    // Simplified crime path: only two options
    private static final List<CrimeOption> CRIME_OPTIONS = List.of(
        new CrimeOption(1, "Theft"),
        new CrimeOption(2, "Burglary")
    );

    // Static desired widths for dynamic ranges (keeps difficulty feel while shifting location)
    private static final Map<Integer, Integer> SCENARIO_WIDTHS = Map.of(
        1, 40, // Birth
        2, 35, // School Route
        3, 41, // College (20-60 original inclusive)
        4, 41, // Marriage Route (30-70 original)
        6, 51  // Mafia (40-90 original)
    );
    private static final Map<Integer, Integer> CRIME_WIDTHS = Map.of(
        1, 40, // theft moderate window
        2, 30  // burglary slightly narrower
    );
    private static final Random RNG = new Random();

    // ---------------------- Session State ----------------------
    private static class SessionState {
        int currentScenario = 1;
        final List<Map<String,Object>> history = new ArrayList<>();
        int score = 0;           // generic performance score
        boolean ended = false; // storyline completed
        // Dynamic ranges per scenario id -> int[]{min,max}
        final Map<Integer,int[]> scenarioRanges = new HashMap<>();
        // Dynamic ranges per crime choice id -> int[]{min,max}
        final Map<Integer,int[]> crimeRanges = new HashMap<>();
        // Attempts per scenario id
        final Map<Integer,Integer> scenarioAttempts = new HashMap<>();
        // Reveal flags per scenario (range shown after first failure or after success)
        final Set<Integer> revealedScenarios = new HashSet<>();
        void addHistoryEntry(Map<String,Object> entry){ history.add(0, entry); }
    }
    private static final Map<String, SessionState> SESSIONS = new ConcurrentHashMap<>();
    private static final String SESSION_COOKIE = "SESSION_ID";

    private static SessionState getOrCreateSession(HttpExchange ex){
        String sid = extractSessionId(ex.getRequestHeaders().getFirst("Cookie"));
        if(sid == null){
            sid = UUID.randomUUID().toString();
            SessionState st = new SessionState();
            SESSIONS.put(sid, st);
            ex.getResponseHeaders().add("Set-Cookie", SESSION_COOKIE + "=" + sid + "; Path=/; HttpOnly");
            generateDynamicRanges(st);
            return st;
        }
        return SESSIONS.computeIfAbsent(sid, k-> {
            SessionState st = new SessionState();
            generateDynamicRanges(st);
            return st;
        });
    }
    private static String extractSessionId(String cookieHeader){
        if(cookieHeader == null) return null;
        String[] parts = cookieHeader.split(";\\s*");
        for(String p: parts){
            if(p.startsWith(SESSION_COOKIE + "=")) return p.substring((SESSION_COOKIE + "=").length());
        }
        return null;
    }

    static class CheckChoiceHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            logRequest(exchange);
            if (!"GET".equals(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(405, -1);
                return;
            }
            String query = exchange.getRequestURI().getQuery();
            Map<String, String> params = parseQuery(query);
            SessionState session = getOrCreateSession(exchange);
            SESSION_CONTEXT.set(session);
            int scenarioParam = parseInt(params.get("scenario"));
            if(scenarioParam != -1 && scenarioParam != session.currentScenario){
                // Prevent tampering: ignore scenario param not matching current session scenario
            }
            int scenario = session.currentScenario;
            int subChoice = parseInt(params.get("choice"));
            int guess = parseInt(params.get("guess"));

            // Special handling: crime scenario requires a crime choice first
            if (scenario == 5 && (subChoice <= 0)) {
                Map<String,Object> resp = new LinkedHashMap<>();
                resp.put("result", "choose-crime");
                resp.put("message", "Select a crime path to continue.");
                resp.put("lifeEvent", "No crime chosen");
                resp.put("range", Map.of("min", -1, "max", -1));
                resp.put("revealRange", false);
        resp.put("session", Map.of(
            "currentScenario", session.currentScenario,
            "score", session.score,
            "historySize", session.history.size()
        ));
                byte[] json = MAPPER.writeValueAsBytes(resp);
                exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
                exchange.sendResponseHeaders(200, json.length);
                try(OutputStream os = exchange.getResponseBody()){ os.write(json);} finally { SESSION_CONTEXT.remove(); }
                return;
            }

            ensureScenarioRange(session, scenario);
            Result result = evaluateGuess(scenario, subChoice, guess);
            int attempts = session.scenarioAttempts.merge(scenario, 1, Integer::sum);
            session.revealedScenarios.add(scenario);
            // Simple scoring: +1 for each success
            if(result.success){
                session.score += 1;
            }
            
            // Advance to next scenario
            session.currentScenario += 1;
            
            // Check if storyline is complete (finished all 4 main scenarios)
            if(session.currentScenario > 4){
                session.ended = true;
            }
            String advanceReason = "progress";
            boolean autoAdvance = true;
            String hint = computeHint(result, guess);
            Map<String,Object> historyEntry = new LinkedHashMap<>();
            historyEntry.put("scenario", scenario);
            historyEntry.put("guess", guess);
            historyEntry.put("success", result.success); // kept for legacy, not used for flow
            historyEntry.put("lifeEvent", result.lifeEvent);
            historyEntry.put("timestamp", System.currentTimeMillis());
            historyEntry.put("attempt", attempts);
            historyEntry.put("advanceReason", advanceReason);
        historyEntry.put("success", result.success);
            session.addHistoryEntry(historyEntry);

            Map<String, Object> resp = new LinkedHashMap<>();
            // Always show the actual guess result first
            resp.put("result", result.success ? "success" : "failure");
            resp.put("success", result.success);
            resp.put("guess", guess);
            resp.put("range", Map.of("min", result.min, "max", result.max));
            resp.put("message", result.message);
            resp.put("lifeEvent", result.lifeEvent);
            resp.put("hint", hint);
            resp.put("attempt", attempts);
            resp.put("maxAttempts", 1);
            resp.put("revealRange", session.revealedScenarios.contains(scenario));
            resp.put("autoAdvanced", autoAdvance);
            resp.put("advanceReason", advanceReason);
            resp.put("ended", session.ended);
            
            // Add completion info if storyline ended
            if(session.ended){
                resp.put("storylineComplete", true);
            }
            
            resp.put("session", Map.of(
                    "currentScenario", session.currentScenario,
                    "score", session.score,
                    "historySize", session.history.size(),
                    "attempts", attempts,
                    "ended", session.ended
            ));
            byte[] json = MAPPER.writeValueAsBytes(resp);
            exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(200, json.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(json);
            }
            SESSION_CONTEXT.remove();
        }
    }

    static class ScenariosHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            // Defensive wrapper: log request and convert any unexpected exception into a 500 JSON
            logRequest(exchange);
            if(!"GET".equals(exchange.getRequestMethod())){ exchange.sendResponseHeaders(405,-1); return; }
            try {
                Map<String,Object> body = new LinkedHashMap<>();
                SessionState session = getOrCreateSession(exchange);
                SESSION_CONTEXT.set(session);
                body.put("scenarios", SCENARIOS.stream().map(s-> {
                    int[] r = session.scenarioRanges.get(s.id());
                    boolean revealed = session.revealedScenarios.contains(s.id());
                    Map<String,Object> m = new LinkedHashMap<>();
                    m.put("id", s.id());
                    m.put("label", s.label());
                    m.put("text", s.text());
                    m.put("crimeFork", s.isCrimeFork());
                    m.put("range", (r == null || !revealed) ? null : List.of(r[0], r[1]));
                    m.put("revealed", revealed);
                    return m;
                }).toList());
                body.put("crimeOptions", CRIME_OPTIONS.stream().map(c-> {
                    int[] r = session.crimeRanges.get(c.choice());
                    Map<String,Object> m = new LinkedHashMap<>();
                    m.put("choice", c.choice());
                    m.put("label", c.label());
                    m.put("range", r == null ? null : List.of(r[0], r[1]));
                    return m;
                }).toList());
                byte[] json = MAPPER.writeValueAsBytes(body);
                exchange.getResponseHeaders().add("Content-Type","application/json; charset=utf-8");
                exchange.sendResponseHeaders(200, json.length);
                try(OutputStream os = exchange.getResponseBody()){ os.write(json); }
            } catch (Exception e){
                // Log the stack trace so we can diagnose problems; attempt to return a JSON 500
                e.printStackTrace();
                try {
                    Map<String,Object> err = Map.of("error","internal","message", e.getMessage());
                    byte[] errJson = MAPPER.writeValueAsBytes(err);
                    exchange.getResponseHeaders().add("Content-Type","application/json; charset=utf-8");
                    exchange.sendResponseHeaders(500, errJson.length);
                    try(OutputStream os = exchange.getResponseBody()){ os.write(errJson); }
                } catch (Exception inner){
                    System.err.println("Failed to send error response: " + inner.getMessage());
                }
            } finally {
                SESSION_CONTEXT.remove();
            }
    }
    }

    static class RestartHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            logRequest(exchange);
            SessionState session = getOrCreateSession(exchange); // ensures cookie
            SESSION_CONTEXT.set(session);
            session.currentScenario = 1;
            session.history.clear();
            session.score = 0;
            session.ended = false;
            // reset score only
            generateDynamicRanges(session); // new random ranges
            session.scenarioAttempts.clear();
            session.revealedScenarios.clear();
            Map<String,Object> resp = Map.of("message","Session restarted","session", Map.of(
                "currentScenario", session.currentScenario,
                "score", session.score,
                "ended", session.ended
            ));
            byte[] json = MAPPER.writeValueAsBytes(resp);
            exchange.getResponseHeaders().add("Content-Type","application/json; charset=utf-8");
            exchange.sendResponseHeaders(200, json.length);
            try(OutputStream os = exchange.getResponseBody()){ os.write(json);} finally { SESSION_CONTEXT.remove(); }
    }
        }

    static class CurrentStageHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            logRequest(exchange);
            if(!"GET".equals(exchange.getRequestMethod())){ exchange.sendResponseHeaders(405,-1); return; }
            SessionState session = getOrCreateSession(exchange);
            SESSION_CONTEXT.set(session);
            int stage = session.currentScenario;
            StageNarrative narrative = generateStageNarrative(stage, 0);
            if(session.ended){
                narrative = new StageNarrative("Story Complete","Your life journey is complete. Restart to play again.","","Congratulations on completing your story!");
            }
            Map<String,Object> resp = new LinkedHashMap<>();
            resp.put("stage", stage);
            resp.put("label", narrative.label());
            resp.put("text", narrative.text());
            resp.put("score", session.score);
            resp.put("ended", session.ended);
            byte[] json = MAPPER.writeValueAsBytes(resp);
            exchange.getResponseHeaders().add("Content-Type","application/json; charset=utf-8");
            exchange.sendResponseHeaders(200, json.length);
            try(OutputStream os = exchange.getResponseBody()){ os.write(json);} finally { SESSION_CONTEXT.remove(); }
        }
    }

    static class RootHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            logRequest(exchange);
            if (!"GET".equals(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(405, -1);
                return;
            }
            String path = exchange.getRequestURI().getPath();
            if(path.equals("/")) path = "/index.html";
            byte[] content = loadStatic(path.substring(1)); // remove leading /
            if(content == null){
                exchange.sendResponseHeaders(404, -1); return; }
            exchange.getResponseHeaders().add("Content-Type", detectContentType(path));
            // Disable caching so user doesn't need Ctrl+F5 after redeploy
            exchange.getResponseHeaders().add("Cache-Control", "no-cache, no-store, must-revalidate");
            exchange.getResponseHeaders().add("Pragma", "no-cache");
            exchange.getResponseHeaders().add("Expires", "0");
            exchange.sendResponseHeaders(200, content.length);
            try(OutputStream os = exchange.getResponseBody()){ os.write(content);}        
        }
    }

    static class VersionHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            logRequest(exchange);
            if(!"GET".equals(exchange.getRequestMethod())){ exchange.sendResponseHeaders(405,-1); return; }
            Map<String,Object> resp = Map.of(
                "start", SERVER_START,
                "now", System.currentTimeMillis()
            );
            byte[] json = MAPPER.writeValueAsBytes(resp);
            exchange.getResponseHeaders().add("Content-Type","application/json; charset=utf-8");
            exchange.getResponseHeaders().add("Cache-Control", "no-cache, no-store, must-revalidate");
            exchange.getResponseHeaders().add("Pragma", "no-cache");
            exchange.getResponseHeaders().add("Expires", "0");
            exchange.sendResponseHeaders(200, json.length);
            try(OutputStream os = exchange.getResponseBody()){ os.write(json);}        
        }
    }

    static class HealthHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            logRequest(exchange);
            if(!"GET".equals(exchange.getRequestMethod())) { exchange.sendResponseHeaders(405,-1); return; }
            byte[] body = "OK".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type","text/plain; charset=utf-8");
            exchange.getResponseHeaders().add("Cache-Control","no-cache, no-store, must-revalidate");
            exchange.sendResponseHeaders(200, body.length);
            try(OutputStream os = exchange.getResponseBody()){ os.write(body);}    
        }
    }

    /** Encapsulates evaluation result. */
    private record Result(boolean success, int min, int max, String message, String lifeEvent) {}

    private static Result evaluateGuess(int scenario, int subChoice, int guess) {
        if (scenario <= 0 || guess <= 0) {
            return new Result(false, 0, 0, "Invalid scenario or guess.", "Invalid input");
        }
        if (scenario == 5) { // crime fork special handling
            return evaluateCrimePath(subChoice, guess);
        }
        // Normal scenario handling for scenarios 1-4 (Birth, School, College, Marriage)
    StageNarrative narrative = generateStageNarrative(scenario, 0);
        ensureScenarioRange(getSession(), scenario);
        return dynamicScenarioRangeCustom(scenarioKnownOrMapToBase(scenario), scenario, guess, narrative.successEvent(), narrative.failEvent());
    }

    private static int scenarioKnownOrMapToBase(int scenario){
        // For base scripted range widths we mapped: 1,2,3,4. Marriage is scenario 4, crime is 5
        return (scenario <= 4 ? scenario : scenario);
    }

    private static Result evaluateCrimePath(int subChoice, int guess) {
        if(subChoice <= 0) return new Result(false, 0, 0, "Select a crime option first.", "No crime chosen");
        int[] range = getSession().crimeRanges.getOrDefault(subChoice, new int[]{0,0});
        int min = range[0]; int max = range[1];
        boolean inside = guess >= min && guess <= max;
        if(inside){
            String evt = (subChoice==1?"Theft": "Burglary") + " executed.";
            return new Result(true, min, max, "Crime success.", evt);
        } else {
            // No failure concept: just move on with clean record
            return new Result(true, min, max, "No crime committed; you stayed clean.", "No crime committed");
        }
    }

    private static Result rangeResult(int min, int max, int guess, String successEvent, String failEvent) {
        boolean success = guess >= min && guess <= max;
        String msg = success ? "Success: " + successEvent : "Failure: " + failEvent;
        return new Result(success, min, max, msg, success ? successEvent : failEvent);
    }
    
    // Quality tier classification
    // Simple hint: higher/lower if outside range
    private static String computeHint(Result result, int guess){
        if(guess < result.min) return "Aim higher";
        if(guess > result.max) return "Aim lower";
        return "In range!";
    }
    
    private static int computeAdaptiveWidth(int lifeQuality){ return 40; }

    // Retrieve or compute scenario dynamic range using current session (thread-local style fallback)
    private static Result dynamicScenarioRange(int scenarioId, int guess, String successEvent, String failEvent){
        SessionState st = getSession();
        int[] range = st.scenarioRanges.getOrDefault(scenarioId, new int[]{0,0});
        return rangeResult(range[0], range[1], guess, successEvent, failEvent);
    }

    private static Result dynamicScenarioRangeCustom(int rangeKey, int scenarioId, int guess, String successEvent, String failEvent){
        SessionState st = getSession();
        int[] range = st.scenarioRanges.getOrDefault(rangeKey, st.scenarioRanges.getOrDefault(scenarioId, new int[]{0,0}));
        return rangeResult(range[0], range[1], guess, successEvent, failEvent);
    }

    // Helper to build ranges at session creation.
    private static void generateDynamicRanges(SessionState st){
        // scenarios
        for(Map.Entry<Integer,Integer> e : SCENARIO_WIDTHS.entrySet()){
            int width = e.getValue();
            int startMax = 100 - width + 1;
            int start = 1 + RNG.nextInt(startMax); // inclusive
            int end = start + width - 1;
            st.scenarioRanges.put(e.getKey(), new int[]{start, end});
        }
        // crimes
        for(Map.Entry<Integer,Integer> e : CRIME_WIDTHS.entrySet()){
            int width = e.getValue();
            int startMax = 100 - width + 1;
            int start = 1 + RNG.nextInt(startMax);
            int end = start + width - 1;
            st.crimeRanges.put(e.getKey(), new int[]{start, end});
        }
    }

    private static void ensureScenarioRange(SessionState st, int scenarioId){
        if (st.scenarioRanges.containsKey(scenarioId)) return;
    int width = computeAdaptiveWidth(0);
        int startMax = 100 - width + 1;
        int start = 1 + RNG.nextInt(startMax);
        st.scenarioRanges.put(scenarioId, new int[]{start, start + width - 1});
    }

    // Procedural narrative generation
    private static final String[] CATEGORIES = new String[]{
            "Career Pivot","Health Resilience Test","Relationship Crossroads","Financial Gamble","Inner Growth Trial","Innovation Experiment","Legacy Initiative"
    };
    private static final String[] POSITIVE_VERBS = {"accelerates","blossoms","stabilizes","expands","evolves","resonates","inspires"};
    private static final String[] NEGATIVE_VERBS = {"falters","struggles","contracts","wavers","deteriorates","stalls","fractures"};
    // adjective arrays removed in simplified mode

    private record StageNarrative(String label, String text, String successEvent, String failEvent) {}

    private static StageNarrative generateStageNarrative(int scenarioId, int lifeQuality){
        if (scenarioId <= 6 && scenarioId != 5) { // base scripted except crime (now scenario 5)
            return switch (scenarioId){
                case 1 -> new StageNarrative("Birth","A unique entry into existence.","Birth: Healthy entry into the world!","Alternate: Abandoned & adopted – resilience forms.");
                case 2 -> new StageNarrative("School Route","Elementary school years - learning, friendships, and growth.","School: Excellent grades and wonderful friendships formed!","Alternate: Struggles in school but develops strong character and resilience.");
                case 3 -> new StageNarrative("College Enrollment","Forms, exams, and anxious waiting.","College: Enrolled & learning.","Alternate: Gap years & self‑study path.");
                case 4 -> new StageNarrative("Marriage Route","Preparing for your wedding day and building a life together.","Marriage: Beautiful ceremony and happy married life begins!","Alternate: Relationship ends; you focus on building your independence.");
                case 6 -> new StageNarrative("Mafia Threat","A shadow looms—your negotiation resolve matters.","Negotiation: Mafia threat dissolved; family safe.","Alternate: Loss fuels a justice crusade.");
                default -> defaultDynamic(lifeQuality, scenarioId); // fallback
            };
        }
        return defaultDynamic(lifeQuality, scenarioId);
    }

    private static StageNarrative defaultDynamic(int lifeQuality, int scenarioId){
        int categoryIndex = (scenarioId - 1) % CATEGORIES.length;
        String label = CATEGORIES[categoryIndex];
        String adj = adjectiveForQuality(lifeQuality);
        String posVerb = POSITIVE_VERBS[categoryIndex % POSITIVE_VERBS.length];
        String negVerb = NEGATIVE_VERBS[categoryIndex % NEGATIVE_VERBS.length];
        String text = switch (label){
            case "Career Pivot" -> "A pivotal opportunity emerges; alignment and timing are everything.";
            case "Health Resilience Test" -> "Your routines are stressed; adaptability will define recovery.";
            case "Relationship Crossroads" -> "Connections are renegotiated—empathy or ego will steer the outcome.";
            case "Financial Gamble" -> "Capital is on the table; prudence wrestles with bold ambition.";
            case "Inner Growth Trial" -> "Introspection deepens; patterns either dissolve or harden.";
            case "Innovation Experiment" -> "A prototype confronts real-world friction; iteration speed matters.";
            case "Legacy Initiative" -> "Long-term impact planning tests patience versus urgency.";
            default -> "A life chapter unfolds, shaped by intention and chance.";
        };
        String success = label + ": Your " + adj + " momentum " + posVerb + "; new optionality unlocked.";
        String fail = label + ": Trajectory " + negVerb + ", but insight seeds a recalibration.";
        return new StageNarrative(label, text, success, fail);
    }

    private static String adjectiveForQuality(int lifeQuality){ return "steady"; }

    // ThreadLocal to allow evaluateCrimePath / dynamicScenarioRange access without passing session param
    private static final ThreadLocal<SessionState> SESSION_CONTEXT = new ThreadLocal<>();
    private static SessionState getSession(){
        SessionState s = SESSION_CONTEXT.get();
        if(s == null) return new SessionState(); // should not happen in requests
        return s;
    }

    private static Map<String, String> parseQuery(String query) {
        Map<String, String> map = new HashMap<>();
        if (query == null || query.isEmpty()) return map;
        String[] pairs = query.split("&");
        for (String p : pairs) {
            String[] kv = p.split("=", 2);
            if (kv.length == 2) map.put(kv[0], kv[1]);
        }
        return map;
    }

    private static int parseInt(String v) {
        if (v == null) return -1;
        try { return Integer.parseInt(v); } catch (NumberFormatException e) { return -1; }
    }

    private static byte[] loadStatic(String relative){
        String base = "public/" + relative;
        try(InputStream is = StoryServer.class.getClassLoader().getResourceAsStream(base)){
            if(is == null) return null;
            return is.readAllBytes();
        } catch (IOException e){ return null; }
    }
    private static String detectContentType(String path){
        if(path.endsWith(".html")) return "text/html; charset=utf-8";
        if(path.endsWith(".js")) return "application/javascript; charset=utf-8";
        if(path.endsWith(".css")) return "text/css; charset=utf-8";
        if(path.endsWith(".json")) return "application/json; charset=utf-8";
        return "text/plain; charset=utf-8";
    }

    /** Generates a life summary based on the user's choices and outcomes. */
    static class LifeSummaryHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            logRequest(exchange);
            if (!"GET".equals(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(405, -1);
                return;
            }
            
            SessionState session = getOrCreateSession(exchange);
            SESSION_CONTEXT.set(session);
            
            try {
                String summary = generateLifeSummary(session);
                Map<String, Object> resp = Map.of(
                    "summary", summary,
                    "totalScore", session.score,
                    "scenariosCompleted", Math.min(session.currentScenario - 1, 4),
                    "ended", session.ended
                );
                
                byte[] json = MAPPER.writeValueAsBytes(resp);
                exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
                exchange.sendResponseHeaders(200, json.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(json);
                }
            } finally {
                SESSION_CONTEXT.remove();
            }
        }
        
        private String generateLifeSummary(SessionState session) {
            StringBuilder summary = new StringBuilder();
            summary.append("🌟 **Your Life Story Summary** 🌟\n\n");
            
            // Analyze the journey based on history
            List<Map<String, Object>> history = session.history;
            int totalSuccesses = 0;
            boolean birthSuccess = false, schoolSuccess = false, collegeSuccess = false, marriageSuccess = false;
            
            for (Map<String, Object> entry : history) {
                Boolean success = (Boolean) entry.get("success");
                Integer scenario = (Integer) entry.get("scenario");
                if (success != null && success) {
                    totalSuccesses++;
                    if (scenario != null) {
                        switch (scenario) {
                            case 1 -> birthSuccess = true;
                            case 2 -> schoolSuccess = true;
                            case 3 -> collegeSuccess = true;
                            case 4 -> marriageSuccess = true;
                        }
                    }
                }
            }
            
            // Generate narrative based on outcomes
            if (totalSuccesses == 4) {
                summary.append("🏆 **A Perfect Life Journey!**\n");
                summary.append("You achieved success in every major milestone:\n");
                summary.append("✅ Born into a loving family\n");
                summary.append("✅ Excelled in school with peak aura\n");
                summary.append("✅ College life filled with fame and epic moments\n");
                summary.append("✅ Found your perfect life partner\n\n");
                summary.append("Your destiny was shaped by wisdom and perfect timing. You are a true success story!");
            } else if (totalSuccesses >= 3) {
                summary.append("🌟 **A Mostly Successful Journey**\n");
                summary.append("You navigated life's challenges with remarkable skill, achieving success in most areas. ");
                summary.append("While not every path was perfect, your overall journey shows resilience and growth.");
            } else if (totalSuccesses >= 2) {
                summary.append("⚖️ **A Balanced Life Story**\n");
                summary.append("Your life was a mix of triumphs and setbacks. You learned valuable lessons from both ");
                summary.append("successes and failures, building character through diverse experiences.");
            } else if (totalSuccesses >= 1) {
                summary.append("🌱 **A Journey of Learning**\n");
                summary.append("Life presented many challenges, but you persevered. Each setback taught you something ");
                summary.append("valuable, and your few successes shine brighter because of the struggles you overcame.");
            } else {
                summary.append("💪 **A Story of Resilience**\n");
                summary.append("Your path was filled with obstacles, but your determination to keep going shows incredible ");
                summary.append("strength. Sometimes the greatest victories come from simply never giving up.");
            }
            
            // Character Analysis based on specific choices
            summary.append("\n\n🎭 **Your Character Profile:**\n");
            if (birthSuccess && schoolSuccess && collegeSuccess && marriageSuccess) {
                summary.append("**The Golden Child** - You possess natural talent, excellent decision-making skills, and the ability to seize opportunities at the perfect moment.");
            } else if (schoolSuccess && collegeSuccess) {
                summary.append("**The Academic Achiever** - You excel in structured environments and have a strong foundation in learning and growth.");
            } else if (marriageSuccess) {
                summary.append("**The Romantic Optimist** - Despite earlier challenges, you believe in love and commitment, showing emotional maturity.");
            } else if (birthSuccess && marriageSuccess) {
                summary.append("**The Relationship Builder** - You value connections and family, showing strength in personal bonds.");
            } else if (totalSuccesses >= 2) {
                summary.append("**The Balanced Pragmatist** - You understand that life has ups and downs, and you adapt well to changing circumstances.");
            } else if (totalSuccesses == 1) {
                summary.append("**The Determined Fighter** - You don't give up easily and find strength in adversity, making your victories especially meaningful.");
            } else {
                summary.append("**The Resilient Survivor** - You face challenges head-on and possess incredible inner strength, even when outcomes don't go your way.");
            }
            
            summary.append(String.format("\n\n**Final Score: %d/4**\n", totalSuccesses));
            summary.append("\n🎮 **This is the Trial Version**\n");
            summary.append("You've experienced the complete 4-scenario journey (Birth → School → College → Marriage). ");
            summary.append("The full version will include additional life paths, career choices, family expansion, and many more adventures!\n\n");
            summary.append("*Thank you for playing! Every life story is unique and valuable.*");
            
            return summary.toString();
        }
    }
}

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class EmployeeServer {
    private static final Path DATA_FILE = Path.of("employees.json");
    private static final Object FILE_LOCK = new Object();
    private static final Logger LOGGER = Logger.getLogger(EmployeeServer.class.getName());
    private static final long START_TIME_NANOS = System.nanoTime();
    private static final AtomicLong REQUESTS_TOTAL = new AtomicLong();
    private static final AtomicInteger ACTIVE_REQUESTS = new AtomicInteger();
    private static final ConcurrentHashMap<String, AtomicLong> REQUESTS_BY_ENDPOINT =
            new ConcurrentHashMap<>();

    private static final String DEFAULT_SEED = """
            [
              {
                "id": 1,
                "name": "Abebe Bikila",
                "role": "Platform Engineer",
                "department": "OSS",
                "active": true
              }
            ]
            """;

    public static void main(String[] args) throws IOException {
        ensureDataFile();

        HttpServer server = HttpServer.create(new InetSocketAddress("0.0.0.0", 8080), 0);

        server.createContext("/health", loggedHandler("health", exchange -> {
            if (!"GET".equals(exchange.getRequestMethod())) {
                sendJson(exchange, 405, "{\"error\":\"Method Not Allowed\"}");
                return;
            }
            boolean storageReadable = Files.isRegularFile(DATA_FILE) && Files.isReadable(DATA_FILE);
            long uptimeSeconds = (System.nanoTime() - START_TIME_NANOS) / 1_000_000_000;
            long healthRequests = endpointRequestCount("health");
            long employeeRequests = endpointRequestCount("employees");
            long unmatchedRequests = endpointRequestCount("unmatched");
            String response = """
                    {"status":"%s","storage":{"file":"employees.json","readable":%s},"metrics":{"uptimeSeconds":%d,"requestsTotal":%d,"activeRequests":%d,"requestsByEndpoint":{"health":%d,"employees":%d,"unmatched":%d}}}
                    """.formatted(
                    storageReadable ? "ok" : "degraded",
                    storageReadable,
                    uptimeSeconds,
                    REQUESTS_TOTAL.get(),
                    ACTIVE_REQUESTS.get(),
                    healthRequests,
                    employeeRequests,
                    unmatchedRequests
            ).trim();
            sendJson(exchange, storageReadable ? 200 : 503, response);
        }));

        server.createContext("/employees", loggedHandler("employees", exchange -> {
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getPath();

            if ("/employees".equals(path) || "/employees/".equals(path)) {
                if ("GET".equals(method)) {
                    handleListEmployees(exchange);
                } else if ("POST".equals(method)) {
                    handleCreateEmployee(exchange);
                } else {
                    sendJson(exchange, 405, "{\"error\":\"Method Not Allowed\"}");
                }
                return;
            }

            if (path.startsWith("/employees/")) {
                if (!"GET".equals(method)) {
                    sendJson(exchange, 405, "{\"error\":\"Method Not Allowed\"}");
                    return;
                }
                handleGetEmployeeById(exchange, path.substring("/employees/".length()));
                return;
            }

            sendJson(exchange, 404, "{\"error\":\"Not Found\"}");
        }));

        server.createContext("/", loggedHandler("unmatched", exchange ->
                sendJson(exchange, 404, "{\"error\":\"Not Found\"}")));

        server.setExecutor(null);
        server.start();
        System.out.println("Employee server running at http://127.0.0.1:8080");
    }

    private static HttpHandler loggedHandler(String endpoint, HttpHandler handler) {
        REQUESTS_BY_ENDPOINT.putIfAbsent(endpoint, new AtomicLong());
        return exchange -> {
            long startedAt = System.nanoTime();
            REQUESTS_TOTAL.incrementAndGet();
            ACTIVE_REQUESTS.incrementAndGet();
            REQUESTS_BY_ENDPOINT.get(endpoint).incrementAndGet();
            exchange.setAttribute("responseStatus", 500);

            try {
                handler.handle(exchange);
            } catch (IOException e) {
                LOGGER.log(Level.WARNING, "HTTP request failed: " + exchange.getRequestURI().getPath(), e);
                throw e;
            } catch (RuntimeException e) {
                LOGGER.log(Level.SEVERE, "HTTP request failed: " + exchange.getRequestURI().getPath(), e);
                throw e;
            } finally {
                long durationMillis = (System.nanoTime() - startedAt) / 1_000_000;
                int status = (int) exchange.getAttribute("responseStatus");
                LOGGER.log(
                        Level.INFO,
                        "HTTP {0} {1} -> {2} in {3} ms",
                        new Object[] {
                                exchange.getRequestMethod(),
                                exchange.getRequestURI().getPath(),
                                status,
                                durationMillis
                        }
                );
                ACTIVE_REQUESTS.decrementAndGet();
            }
        };
    }

    private static long endpointRequestCount(String endpoint) {
        AtomicLong count = REQUESTS_BY_ENDPOINT.get(endpoint);
        return count == null ? 0 : count.get();
    }

    private static void ensureDataFile() throws IOException {
        synchronized (FILE_LOCK) {
            if (Files.notExists(DATA_FILE)) {
                Files.writeString(DATA_FILE, DEFAULT_SEED, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
            }
        }
    }

    private static String readJsonArray() throws IOException {
        synchronized (FILE_LOCK) {
            ensureDataFile();
            String content = Files.readString(DATA_FILE, StandardCharsets.UTF_8).trim();
            return content.isEmpty() ? "[]" : content;
        }
    }

    private static void handleListEmployees(HttpExchange exchange) throws IOException {
        String json = readJsonArray();
        sendJson(exchange, 200, json);
    }

    private static void handleGetEmployeeById(HttpExchange exchange, String rawId) throws IOException {
        int targetId;
        try {
            targetId = Integer.parseInt(rawId);
        } catch (NumberFormatException e) {
            sendJson(exchange, 400, "{\"error\":\"Invalid employee id\"}");
            return;
        }

        String json = readJsonArray();
        List<String> objects = splitTopLevelJsonObjects(json);

        for (String obj : objects) {
            Integer id = extractIntField(obj, "id");
            if (id != null && id == targetId) {
                sendJson(exchange, 200, obj.trim());
                return;
            }
        }

        sendJson(exchange, 404, "{\"error\":\"Employee not found\"}");
    }

    private static void handleCreateEmployee(HttpExchange exchange) throws IOException {
        String body;
        try (InputStream in = exchange.getRequestBody()) {
            body = new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
        }

        String name = extractStringField(body, "name");
        String role = extractStringField(body, "role");
        String department = extractStringField(body, "department");
        Boolean active = extractBooleanField(body, "active");

        if (name == null || name.isBlank() || role == null || role.isBlank()) {
            sendJson(exchange, 400, "{\"error\":\"Fields 'name' and 'role' are required\"}");
            return;
        }

        String deptValue = (department == null || department.isBlank()) ? "General" : department;
        boolean activeValue = active != null ? active : true;

        synchronized (FILE_LOCK) {
            String currentJson = readJsonArray();
            List<String> objects = splitTopLevelJsonObjects(currentJson);

            int maxId = 0;
            for (String obj : objects) {
                Integer id = extractIntField(obj, "id");
                if (id != null && id > maxId) {
                    maxId = id;
                }
            }
            int nextId = maxId + 1;

            String newEmployee = """
                      {
                        "id": %d,
                        "name": "%s",
                        "role": "%s",
                        "department": "%s",
                        "active": %s
                      }""".formatted(
                    nextId,
                    escapeJson(name),
                    escapeJson(role),
                    escapeJson(deptValue),
                    activeValue
            );

            objects.add(newEmployee);
            String updatedJson = "[\n" + String.join(",\n", objects) + "\n]\n";
            Files.writeString(
                    DATA_FILE,
                    updatedJson,
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING
            );

            sendJson(exchange, 201, newEmployee.trim());
        }
    }

    private static List<String> splitTopLevelJsonObjects(String jsonArray) {
        List<String> items = new ArrayList<>();
        int depth = 0;
        int start = -1;
        boolean inString = false;
        boolean escaped = false;

        for (int i = 0; i < jsonArray.length(); i++) {
            char c = jsonArray.charAt(i);
            if (escaped) {
                escaped = false;
                continue;
            }
            if (c == '\\' && inString) {
                escaped = true;
                continue;
            }
            if (c == '"') {
                inString = !inString;
                continue;
            }
            if (inString) {
                continue;
            }
            if (c == '{') {
                if (depth == 0) {
                    start = i;
                }
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0 && start != -1) {
                    items.add(jsonArray.substring(start, i + 1));
                    start = -1;
                }
            }
        }
        return items;
    }

    private static String extractStringField(String json, String field) {
        Pattern p = Pattern.compile("\"" + Pattern.quote(field) + "\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"");
        Matcher m = p.matcher(json);
        if (!m.find()) {
            return null;
        }
        return m.group(1).replace("\\\"", "\"").replace("\\\\", "\\");
    }

    private static Integer extractIntField(String json, String field) {
        Pattern p = Pattern.compile("\"" + Pattern.quote(field) + "\"\\s*:\\s*(-?\\d+)");
        Matcher m = p.matcher(json);
        if (!m.find()) {
            return null;
        }
        return Integer.parseInt(m.group(1));
    }

    private static Boolean extractBooleanField(String json, String field) {
        Pattern p = Pattern.compile("\"" + Pattern.quote(field) + "\"\\s*:\\s*(true|false)");
        Matcher m = p.matcher(json);
        if (!m.find()) {
            return null;
        }
        return Boolean.parseBoolean(m.group(1));
    }

    private static String escapeJson(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static void sendJson(HttpExchange exchange, int status, String json) throws IOException {
        exchange.setAttribute("responseStatus", status);
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
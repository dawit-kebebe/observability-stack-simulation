import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class SimSalesServer {
    private static final Path DATA_FILE = Path.of("sim_sales.json");
    private static final Object FILE_LOCK = new Object();
    private static final Logger LOGGER = Logger.getLogger(SimSalesServer.class.getName());
    private static final long START_TIME_NANOS = System.nanoTime();
    private static final AtomicLong REQUESTS_TOTAL = new AtomicLong();
    private static final AtomicInteger ACTIVE_REQUESTS = new AtomicInteger();
    private static final ConcurrentHashMap<String, AtomicLong> REQUESTS_BY_ENDPOINT =
            new ConcurrentHashMap<>();

    private static final Set<String> VALID_SIM_TYPES = Set.of("PHYSICAL", "ESIM");
    private static final Set<String> VALID_ID_TYPES = Set.of("NATIONAL_ID", "PASSPORT", "KEBELE_ID", "DRIVING_LICENSE");
    private static final Set<String> VALID_CHANNELS = Set.of("AGENT", "RETAIL_SHOP", "SELF_SERVE");

    private static final String DEFAULT_SEED = """
            [
              {
                "id": 1,
                "iccid": "8925101234567890121",
                "msisdn": "+251911223344",
                "simType": "PHYSICAL",
                "subscriberName": "Kebede Alemu",
                "idType": "NATIONAL_ID",
                "idNumber": "FIN-9041-2281-1102",
                "channel": "AGENT",
                "agentCode": "AGT-ADD-014",
                "kycStatus": "VERIFIED",
                "activationStatus": "ACTIVE",
                "priceEtb": 100,
                "soldAt": "2026-11-24T09:15:00Z"
              }
            ]
            """;

    public static void main(String[] args) throws IOException {
        ensureDataFile();

        HttpServer server = HttpServer.create(new InetSocketAddress("0.0.0.0", 8081), 0);

        server.createContext("/health", loggedHandler("health", exchange -> {
            if (!"GET".equals(exchange.getRequestMethod())) {
                sendJson(exchange, 405, "{\"error\":\"Method Not Allowed\"}");
                return;
            }
            boolean storageReadable = Files.isRegularFile(DATA_FILE) && Files.isReadable(DATA_FILE);
            long uptimeSeconds = (System.nanoTime() - START_TIME_NANOS) / 1_000_000_000;
            String response = """
                    {"status":"%s","service":"sim-sales","storage":{"file":"sim_sales.json","readable":%s},"metrics":{"uptimeSeconds":%d,"requestsTotal":%d,"activeRequests":%d,"requestsByEndpoint":{"health":%d,"simSales":%d,"unmatched":%d}}}
                    """.formatted(
                    storageReadable ? "ok" : "degraded",
                    storageReadable,
                    uptimeSeconds,
                    REQUESTS_TOTAL.get(),
                    ACTIVE_REQUESTS.get(),
                    endpointRequestCount("health"),
                    endpointRequestCount("simSales"),
                    endpointRequestCount("unmatched")
            ).trim();
            sendJson(exchange, storageReadable ? 200 : 503, response);
        }));

        server.createContext("/sim-sales", loggedHandler("simSales", exchange -> {
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getPath();

            if ("/sim-sales".equals(path) || "/sim-sales/".equals(path)) {
                if ("GET".equals(method)) {
                    handleListSales(exchange);
                } else if ("POST".equals(method)) {
                    handleCreateSale(exchange);
                } else {
                    sendJson(exchange, 405, "{\"error\":\"Method Not Allowed\"}");
                }
                return;
            }

            if (path.startsWith("/sim-sales/")) {
                String remainder = path.substring("/sim-sales/".length());
                if (remainder.endsWith("/activate")) {
                    if (!"PATCH".equals(method) && !"POST".equals(method)) {
                        sendJson(exchange, 405, "{\"error\":\"Method Not Allowed\"}");
                        return;
                    }
                    String rawId = remainder.substring(0, remainder.length() - "/activate".length());
                    handleActivateSale(exchange, rawId);
                    return;
                }

                if (!"GET".equals(method)) {
                    sendJson(exchange, 405, "{\"error\":\"Method Not Allowed\"}");
                    return;
                }
                handleGetSaleById(exchange, remainder);
                return;
            }

            sendJson(exchange, 404, "{\"error\":\"Not Found\"}");
        }));

        server.createContext("/", loggedHandler("unmatched", exchange ->
                sendJson(exchange, 404, "{\"error\":\"Not Found\"}")));

        server.setExecutor(null);
        server.start();
        System.out.println("SIM Sales server running at http://127.0.0.1:8081");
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

    private static void writeJsonArray(List<String> objects) throws IOException {
        String updatedJson = "[\n" + String.join(",\n", objects) + "\n]\n";
        Files.writeString(
                DATA_FILE,
                updatedJson,
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING
        );
    }

    private static void handleListSales(HttpExchange exchange) throws IOException {
        Map<String, String> query = parseQuery(exchange.getRequestURI().getRawQuery());
        String statusFilter = query.get("status");
        String channelFilter = query.get("channel");

        String json = readJsonArray();
        List<String> objects = splitTopLevelJsonObjects(json);
        List<String> filtered = new ArrayList<>();

        for (String obj : objects) {
            String activationStatus = extractStringField(obj, "activationStatus");
            String channel = extractStringField(obj, "channel");

            boolean matchesStatus = statusFilter == null || statusFilter.isBlank()
                    || statusFilter.equalsIgnoreCase(activationStatus);
            boolean matchesChannel = channelFilter == null || channelFilter.isBlank()
                    || channelFilter.equalsIgnoreCase(channel);

            if (matchesStatus && matchesChannel) {
                filtered.add(obj.trim());
            }
        }

        sendJson(exchange, 200, "[\n" + String.join(",\n", filtered) + "\n]");
    }

    private static void handleGetSaleById(HttpExchange exchange, String rawId) throws IOException {
        int targetId;
        try {
            targetId = Integer.parseInt(rawId);
        } catch (NumberFormatException e) {
            sendJson(exchange, 400, "{\"error\":\"Invalid sale id\"}");
            return;
        }

        List<String> objects = splitTopLevelJsonObjects(readJsonArray());
        for (String obj : objects) {
            Integer id = extractIntField(obj, "id");
            if (id != null && id == targetId) {
                sendJson(exchange, 200, obj.trim());
                return;
            }
        }

        sendJson(exchange, 404, "{\"error\":\"SIM sale record not found\"}");
    }

    private static void handleCreateSale(HttpExchange exchange) throws IOException {
        String body;
        try (InputStream in = exchange.getRequestBody()) {
            body = new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
        }

        String iccid = extractStringField(body, "iccid");
        String msisdn = extractStringField(body, "msisdn");
        String simType = normalizeUpper(extractStringField(body, "simType"), "PHYSICAL");
        String subscriberName = extractStringField(body, "subscriberName");
        String idType = normalizeUpper(extractStringField(body, "idType"), "NATIONAL_ID");
        String idNumber = extractStringField(body, "idNumber");
        String channel = normalizeUpper(extractStringField(body, "channel"), "AGENT");
        String agentCode = extractStringField(body, "agentCode");
        Integer priceEtb = extractIntField(body, "priceEtb");

        if (isBlank(iccid) || isBlank(msisdn) || isBlank(subscriberName) || isBlank(idNumber)) {
            sendJson(exchange, 400, "{\"error\":\"Fields 'iccid', 'msisdn', 'subscriberName', and 'idNumber' are required\"}");
            return;
        }
        if (!VALID_SIM_TYPES.contains(simType)) {
            sendJson(exchange, 400, "{\"error\":\"Invalid 'simType'. Allowed: PHYSICAL, ESIM\"}");
            return;
        }
        if (!VALID_ID_TYPES.contains(idType)) {
            sendJson(exchange, 400, "{\"error\":\"Invalid 'idType'. Allowed: NATIONAL_ID, PASSPORT, KEBELE_ID, DRIVING_LICENSE\"}");
            return;
        }
        if (!VALID_CHANNELS.contains(channel)) {
            sendJson(exchange, 400, "{\"error\":\"Invalid 'channel'. Allowed: AGENT, RETAIL_SHOP, SELF_SERVE\"}");
            return;
        }

        int resolvedPrice = (priceEtb != null && priceEtb >= 0) ? priceEtb : ("ESIM".equals(simType) ? 150 : 100);
        String resolvedAgent = isBlank(agentCode) ? "SELF-PORTAL" : agentCode.trim();
        String nowIso = Instant.now().toString();

        synchronized (FILE_LOCK) {
            String currentJson = readJsonArray();
            List<String> objects = splitTopLevelJsonObjects(currentJson);

            int maxId = 0;
            for (String obj : objects) {
                Integer id = extractIntField(obj, "id");
                if (id != null && id > maxId) {
                    maxId = id;
                }
                String existingIccid = extractStringField(obj, "iccid");
                if (iccid.trim().equals(existingIccid)) {
                    sendJson(exchange, 409, "{\"error\":\"ICCID already registered\"}");
                    return;
                }
            }

            int nextId = maxId + 1;
            String newRecord = """
                      {
                        "id": %d,
                        "iccid": "%s",
                        "msisdn": "%s",
                        "simType": "%s",
                        "subscriberName": "%s",
                        "idType": "%s",
                        "idNumber": "%s",
                        "channel": "%s",
                        "agentCode": "%s",
                        "kycStatus": "PENDING",
                        "activationStatus": "PENDING_ACTIVATION",
                        "priceEtb": %d,
                        "soldAt": "%s"
                      }""".formatted(
                    nextId,
                    escapeJson(iccid.trim()),
                    escapeJson(msisdn.trim()),
                    escapeJson(simType),
                    escapeJson(subscriberName.trim()),
                    escapeJson(idType),
                    escapeJson(idNumber.trim()),
                    escapeJson(channel),
                    escapeJson(resolvedAgent),
                    resolvedPrice,
                    escapeJson(nowIso)
            );

            objects.add(newRecord);
            writeJsonArray(objects);
            sendJson(exchange, 201, newRecord.trim());
        }
    }

    private static void handleActivateSale(HttpExchange exchange, String rawId) throws IOException {
        int targetId;
        try {
            targetId = Integer.parseInt(rawId);
        } catch (NumberFormatException e) {
            sendJson(exchange, 400, "{\"error\":\"Invalid sale id\"}");
            return;
        }

        synchronized (FILE_LOCK) {
            List<String> objects = splitTopLevelJsonObjects(readJsonArray());
            for (int i = 0; i < objects.size(); i++) {
                String obj = objects.get(i);
                Integer id = extractIntField(obj, "id");
                if (id != null && id == targetId) {
                    String updated = replaceJsonStringField(obj, "kycStatus", "VERIFIED");
                    updated = replaceJsonStringField(updated, "activationStatus", "ACTIVE");
                    objects.set(i, updated);
                    writeJsonArray(objects);
                    sendJson(exchange, 200, updated.trim());
                    return;
                }
            }
        }

        sendJson(exchange, 404, "{\"error\":\"SIM sale record not found\"}");
    }

    private static String replaceJsonStringField(String json, String field, String newValue) {
        String patternStr = "(\"" + Pattern.quote(field) + "\"\\s*:\\s*\")((?:\\\\.|[^\"\\\\])*)(\")";
        return json.replaceFirst(patternStr, "$1" + Matcher.quoteReplacement(escapeJson(newValue)) + "$3");
    }

    private static Map<String, String> parseQuery(String rawQuery) {
        Map<String, String> map = new HashMap<>();
        if (rawQuery == null || rawQuery.isBlank()) {
            return map;
        }
        for (String pair : rawQuery.split("&")) {
            String[] parts = pair.split("=", 2);
            String key = URLDecoder.decode(parts[0], StandardCharsets.UTF_8);
            String val = parts.length > 1 ? URLDecoder.decode(parts[1], StandardCharsets.UTF_8) : "";
            map.put(key, val);
        }
        return map;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static String normalizeUpper(String value, String fallback) {
        return isBlank(value) ? fallback : value.trim().toUpperCase();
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
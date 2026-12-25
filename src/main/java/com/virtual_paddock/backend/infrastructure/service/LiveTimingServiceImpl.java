package com.virtual_paddock.backend.infrastructure.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.virtual_paddock.backend.infrastructure.abstract_service.ILiveTimingService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

@Service
@Slf4j
public class LiveTimingServiceImpl implements ILiveTimingService {

    public static final String DEFAULT_SERVER_ID = "fda-gtwc";

    private record ServerConfig(
            String id,
            String name,
            String label,
            String httpUrl,
            String wsUrl,
            String origin,
            String externalUrl,
            String joinLink,
            String apiBaseUrl,
            String apiToken
    ) {}

    private record CachedEntry(JsonNode snapshot, long fetchedAt) {}

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient;

    @Value("${application.live-timing.gtwc-ws-url:wss://usa6.assettohosting.com:50007/api/race-control}")
    private String gtwcWsUrl = "wss://usa6.assettohosting.com:50007/api/race-control";

    @Value("${application.live-timing.gtwc-http-url:https://usa6.assettohosting.com:50007/api/live-timings/leaderboard.json}")
    private String gtwcHttpUrl = "https://usa6.assettohosting.com:50007/api/live-timings/leaderboard.json";

    @Value("${application.live-timing.gtwc-origin:https://usa6.assettohosting.com:50007}")
    private String gtwcOrigin = "https://usa6.assettohosting.com:50007";

    @Value("${application.live-timing.gtwc-external-url:https://usa6.assettohosting.com:50007/live-timing}")
    private String gtwcExternalUrl = "https://usa6.assettohosting.com:50007/live-timing";

    @Value("${application.live-timing.gtwc-join-link:https://acstuff.ru/s/q:race/online/join?ip=15.204.142.9&httpPort=28007}")
    private String gtwcJoinLink = "https://acstuff.ru/s/q:race/online/join?ip=15.204.142.9&httpPort=28007";

    @Value("${application.live-timing.gtwc-api-base-url:}")
    private String gtwcApiBaseUrl = "";

    @Value("${application.live-timing.gtwc-api-token:}")
    private String gtwcApiToken = "";

    private final ConcurrentHashMap<String, CachedEntry> cacheByServer = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Object> locksByServer = new ConcurrentHashMap<>();
    private static final long CACHE_TTL_MS = 2500L;

    public LiveTimingServiceImpl() {
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(4))
                .build();
    }

    private List<ServerConfig> buildServerConfigs() {
        return List.of(
                new ServerConfig(
                        DEFAULT_SERVER_ID,
                        "FDA GT WORLD CHALLENGE",
                        "FDA GT World Challenge",
                        gtwcHttpUrl,
                        gtwcWsUrl,
                        gtwcOrigin,
                        gtwcExternalUrl,
                        gtwcJoinLink,
                        gtwcApiBaseUrl,
                        gtwcApiToken
                )
        );
    }

    private ServerConfig resolveServerConfig(String serverId) {
        List<ServerConfig> configs = buildServerConfigs();
        if (serverId == null || serverId.isBlank()) {
            return configs.get(0);
        }
        String cleanId = serverId.trim().toLowerCase(Locale.ROOT);
        return configs.stream()
                .filter(c -> c.id().equalsIgnoreCase(cleanId))
                .findFirst()
                .orElse(configs.get(0));
    }

    @Override
    public List<Map<String, Object>> getConfiguredServers() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (ServerConfig c : buildServerConfigs()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", c.id());
            item.put("name", c.name());
            item.put("label", c.label());
            item.put("externalUrl", c.externalUrl() != null && !c.externalUrl().isBlank() ? c.externalUrl() : c.origin());
            if (c.joinLink() != null && !c.joinLink().isBlank()) {
                item.put("joinLink", c.joinLink());
            }
            item.put("hasGeneralApi", c.apiBaseUrl() != null && !c.apiBaseUrl().isBlank());
            list.add(item);
        }
        return list;
    }

    @Override
    public JsonNode getLiveTimingSnapshot() {
        return getLiveTimingSnapshot(DEFAULT_SERVER_ID);
    }

    @Override
    public JsonNode getLiveTimingSnapshot(String serverId) {
        ServerConfig server = resolveServerConfig(serverId);
        long now = System.currentTimeMillis();
        CachedEntry cached = cacheByServer.get(server.id());
        if (cached != null && (now - cached.fetchedAt()) < CACHE_TTL_MS) {
            return cached.snapshot();
        }

        Object lock = locksByServer.computeIfAbsent(server.id(), k -> new Object());
        synchronized (lock) {
            now = System.currentTimeMillis();
            cached = cacheByServer.get(server.id());
            if (cached != null && (now - cached.fetchedAt()) < CACHE_TTL_MS) {
                return cached.snapshot();
            }

            try {
                JsonNode freshSnapshot = fetchSnapshotFromAssettoHosting(server);
                if (freshSnapshot != null) {
                    cacheByServer.put(server.id(), new CachedEntry(freshSnapshot, System.currentTimeMillis()));
                    return freshSnapshot;
                }
            } catch (Exception e) {
                log.warn("Error consultando telemetria en vivo de AssettoHosting [{}]: {}", server.id(), e.getMessage());
            }

            if (cached != null) {
                return cached.snapshot();
            }

            ObjectNode fallback = objectMapper.createObjectNode();
            fallback.put("serverId", server.id());
            fallback.put("externalUrl", server.externalUrl() != null && !server.externalUrl().isBlank() ? server.externalUrl() : server.origin());
            fallback.put("status", "disconnected");
            fallback.put("message", "No fue posible conectar con el servidor de telemetria " + server.name());
            return fallback;
        }
    }

    private JsonNode fetchSnapshotFromAssettoHosting(ServerConfig server) {
        // 1. Si el servidor tiene General API v1 con token Bearer configurado, usar /api/v1/server + /api/v1/players
        if (server.apiBaseUrl() != null && !server.apiBaseUrl().isBlank()
                && server.apiToken() != null && !server.apiToken().isBlank()) {
            JsonNode apiSnapshot = fetchGeneralApiSnapshot(server);
            if (apiSnapshot != null) {
                return apiSnapshot;
            }
        }

        // 2. WebSocket nativo de ACSM v2.5+ (/api/race-control) — incluye TrackInfo completo, SessionInfo y Drivers
        if (server.wsUrl() != null && !server.wsUrl().isBlank()) {
            try {
                JsonNode wsSnapshot = fetchWsSnapshot(server);
                if (wsSnapshot != null && wsSnapshot.isObject()) {
                    return normalizeAcsmSnapshot((ObjectNode) wsSnapshot, server);
                }
            } catch (Exception e) {
                log.debug("WebSocket de telemetria [{}] fallo, usando fallback HTTP: {}", server.id(), e.getMessage());
            }
        }

        // 3. Fallback HTTP JSON (/api/live-timings/leaderboard.json de ACSM o /public/live.json legacy)
        if (server.httpUrl() != null && !server.httpUrl().isBlank()) {
            JsonNode httpSnapshot = fetchHttpSnapshot(server);
            if (httpSnapshot != null) {
                return httpSnapshot;
            }
        }

        return null;
    }

    private ObjectNode normalizeAcsmSnapshot(ObjectNode wsSnapshot, ServerConfig server) {
        ObjectNode root = wsSnapshot.deepCopy();
        String extUrl = server.externalUrl() != null && !server.externalUrl().isBlank()
                ? server.externalUrl()
                : server.origin();
        root.put("serverId", server.id());
        root.put("externalUrl", extUrl);

        JsonNode sessionNode = root.get("SessionInfo");
        if (sessionNode != null && sessionNode.isObject()) {
            ObjectNode sessionObj = (ObjectNode) sessionNode;
            String rawName = sessionObj.path("ServerName").asText("").trim();
            if (rawName.isBlank() || "AssettoHosting.com".equalsIgnoreCase(rawName)) {
                sessionObj.put("ServerName", server.name());
            }
            if ((!sessionObj.has("JoinLink") || sessionObj.path("JoinLink").asText("").isBlank())
                    && server.joinLink() != null && !server.joinLink().isBlank()) {
                sessionObj.put("JoinLink", server.joinLink());
            }
        }
        return root;
    }

    /**
     * Consulta la General API v1 de AssettoHosting (/api/v1/server y /api/v1/players) usando Bearer token.
     */
    private JsonNode fetchGeneralApiSnapshot(ServerConfig server) {
        try {
            String base = server.apiBaseUrl().endsWith("/")
                    ? server.apiBaseUrl().substring(0, server.apiBaseUrl().length() - 1)
                    : server.apiBaseUrl();

            HttpRequest serverReq = HttpRequest.newBuilder()
                    .uri(URI.create(base + "/server"))
                    .timeout(Duration.ofSeconds(3))
                    .header("Authorization", "Bearer " + server.apiToken().trim())
                    .header("User-Agent", "VirtualPaddock/2.0")
                    .header("Accept", "application/json")
                    .GET()
                    .build();

            HttpResponse<String> serverRes = httpClient.send(serverReq, HttpResponse.BodyHandlers.ofString());
            if (serverRes.statusCode() != 200 || serverRes.body() == null || serverRes.body().isBlank()) {
                return null;
            }
            JsonNode serverJson = objectMapper.readTree(serverRes.body());

            JsonNode playersJson = objectMapper.createArrayNode();
            try {
                HttpRequest playersReq = HttpRequest.newBuilder()
                        .uri(URI.create(base + "/players"))
                        .timeout(Duration.ofSeconds(3))
                        .header("Authorization", "Bearer " + server.apiToken().trim())
                        .header("User-Agent", "VirtualPaddock/2.0")
                        .header("Accept", "application/json")
                        .GET()
                        .build();
                HttpResponse<String> playersRes = httpClient.send(playersReq, HttpResponse.BodyHandlers.ofString());
                if (playersRes.statusCode() == 200 && playersRes.body() != null && !playersRes.body().isBlank()) {
                    playersJson = objectMapper.readTree(playersRes.body());
                }
            } catch (Exception ex) {
                log.debug("Error leyendo /api/v1/players [{}]: {}", server.id(), ex.getMessage());
            }

            return transformGeneralApiV1(serverJson, playersJson, server);
        } catch (Exception e) {
            log.warn("Error consultando General API v1 [{}]: {}", server.id(), e.getMessage());
            return null;
        }
    }

    private JsonNode transformGeneralApiV1(JsonNode serverJson, JsonNode playersJson, ServerConfig server) {
        ObjectNode root = objectMapper.createObjectNode();
        root.put("serverId", server.id());
        root.put("externalUrl", server.origin());
        root.put("running", serverJson.path("running").asBoolean(true));
        root.put("online", serverJson.path("online").asBoolean(true));

        String serverName = serverJson.path("name").asText(server.name());
        String joinLink = serverJson.path("joinLink").asText(server.joinLink() != null ? server.joinLink() : "");
        JsonNode sessionNode = serverJson.path("session");
        JsonNode trackNode = serverJson.has("track") && serverJson.get("track").isObject()
                ? serverJson.get("track")
                : sessionNode.path("track");

        ObjectNode sessionInfo = objectMapper.createObjectNode();
        sessionInfo.put("ServerName", serverName);
        String sName = sessionNode.path("name").asText("Practice");
        String sType = sessionNode.path("type").asText(sName);
        sessionInfo.put("Name", sName);
        sessionInfo.put("Track", trackNode.path("id").asText(""));
        sessionInfo.put("TrackConfig", trackNode.path("layout").asText(""));

        int typeCode = 1;
        if (sType.equalsIgnoreCase("Qualifying") || sType.equalsIgnoreCase("Qualify")) {
            typeCode = 2;
        } else if (sType.equalsIgnoreCase("Race")) {
            typeCode = 3;
        }
        sessionInfo.put("Type", typeCode);
        sessionInfo.put("Time", sessionNode.path("timeLeftSeconds").asLong(0L));
        sessionInfo.put("Laps", sessionNode.path("laps").asInt(0));
        sessionInfo.put("AmbientTemp", sessionNode.path("ambientC").asDouble(25.0));
        sessionInfo.put("RoadTemp", sessionNode.path("roadC").asDouble(35.0));
        sessionInfo.put("WeatherGraphics", sessionNode.path("weather").path("name").asText(""));
        sessionInfo.put("Clients", serverJson.path("players").asInt(sessionNode.path("players").asInt(0)));
        sessionInfo.put("Slots", serverJson.path("slots").asInt(sessionNode.path("slots").asInt(0)));
        if (!joinLink.isBlank()) {
            sessionInfo.put("JoinLink", joinLink);
        }
        root.set("SessionInfo", sessionInfo);

        ObjectNode trackInfo = objectMapper.createObjectNode();
        trackInfo.put("name", trackNode.path("name").asText(trackNode.path("id").asText("Circuito Oficial")));
        root.set("TrackInfo", trackInfo);

        ObjectNode connectedDrivers = objectMapper.createObjectNode();
        ObjectNode connectedDriversMap = objectMapper.createObjectNode();
        ArrayNode connectedGuidsOrder = objectMapper.createArrayNode();

        if (playersJson != null && playersJson.isArray()) {
            int posIdx = 1;
            long leaderBestMs = Long.MAX_VALUE;
            for (JsonNode p : playersJson) {
                long bestMs = p.path("bestLapMs").asLong(0L);
                if (bestMs > 0 && bestMs < leaderBestMs) {
                    leaderBestMs = bestMs;
                }
            }

            for (JsonNode p : playersJson) {
                if (p == null || !p.isObject()) continue;
                String name = p.path("name").asText("Piloto");
                String guid = p.path("steamId").asText(p.path("carId").asText("PILOT_" + posIdx));
                String carModel = p.path("car").asText("");
                String carName = p.path("carName").asText(carModel.isBlank() ? "Vehículo Oficial" : carModel);

                long bestMs = p.path("bestLapMs").asLong(0L);
                long lastMs = p.path("lastLapMs").asLong(0L);

                ObjectNode dNode = objectMapper.createObjectNode();
                dNode.put("Position", p.path("position").asInt(posIdx));
                if (bestMs > 0 && leaderBestMs < Long.MAX_VALUE && bestMs > leaderBestMs) {
                    dNode.put("Split", String.format(Locale.US, "+%.3f", (bestMs - leaderBestMs) / 1000.0));
                } else {
                    dNode.put("Split", "--");
                }

                ObjectNode carInfo = objectMapper.createObjectNode();
                carInfo.put("DriverName", name);
                carInfo.put("DriverGUID", guid);
                carInfo.put("CarModel", carModel);
                carInfo.put("CarName", carName);
                dNode.set("CarInfo", carInfo);

                ObjectNode cars = objectMapper.createObjectNode();
                ObjectNode carData = objectMapper.createObjectNode();
                carData.put("CarName", carName);
                carData.put("BestLap", bestMs > 0 ? bestMs * 1_000_000L : 0L);
                carData.put("LastLap", lastMs > 0 ? lastMs * 1_000_000L : 0L);
                carData.put("NumLaps", p.path("laps").asInt(0));
                carData.put("TopSpeedBestLap", p.path("speedKmh").asDouble(0.0));

                if (!carModel.isBlank()) {
                    cars.set(carModel, carData);
                }
                cars.set("default", carData);
                dNode.set("Cars", cars);

                connectedDriversMap.set(guid, dNode);
                connectedGuidsOrder.add(guid);
                posIdx++;
            }
        }

        connectedDrivers.set("Drivers", connectedDriversMap);
        connectedDrivers.set("GUIDsInPositionalOrder", connectedGuidsOrder);
        root.set("ConnectedDrivers", connectedDrivers);

        ObjectNode disconnectedDrivers = objectMapper.createObjectNode();
        disconnectedDrivers.set("Drivers", objectMapper.createObjectNode());
        disconnectedDrivers.set("GUIDsInPositionalOrder", objectMapper.createArrayNode());
        root.set("DisconnectedDrivers", disconnectedDrivers);

        return root;
    }

    private JsonNode fetchHttpSnapshot(ServerConfig server) {
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(server.httpUrl()))
                    .timeout(Duration.ofSeconds(3))
                    .header("User-Agent", "VirtualPaddock/2.0")
                    .header("Accept", "application/json")
                    .GET()
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200 && response.body() != null && !response.body().isBlank()) {
                JsonNode raw = objectMapper.readTree(response.body());
                return transformPublicLiveJson(raw, server);
            }
        } catch (Exception e) {
            log.warn("Error consultando endpoint HTTP de telemetria [{}] ({}): {}", server.id(), server.httpUrl(), e.getMessage());
        }
        return null;
    }

    private JsonNode transformPublicLiveJson(JsonNode raw, ServerConfig server) {
        if (raw == null || !raw.isObject()) {
            return raw;
        }

        String extUrl = server.externalUrl() != null && !server.externalUrl().isBlank()
                ? server.externalUrl()
                : server.origin();

        // Formato ACSM v2.5+ (/api/live-timings/leaderboard.json): campos de sesión en raíz + ConnectedDrivers/DisconnectedDrivers nativos
        if (raw.has("ServerName") && raw.has("Track") && !raw.has("session")) {
            ObjectNode root = objectMapper.createObjectNode();
            root.put("serverId", server.id());
            root.put("externalUrl", extUrl);

            ObjectNode sessionInfo = objectMapper.createObjectNode();
            String rawServerName = raw.path("ServerName").asText("").trim();
            sessionInfo.put("ServerName", (rawServerName.isBlank() || "AssettoHosting.com".equalsIgnoreCase(rawServerName))
                    ? server.name()
                    : rawServerName);
            sessionInfo.put("Track", raw.path("Track").asText(""));
            sessionInfo.put("TrackConfig", raw.path("TrackConfig").asText(""));
            sessionInfo.put("Name", raw.path("Name").asText("Practice"));
            sessionInfo.put("Type", raw.path("Type").asInt(1));
            sessionInfo.put("Time", raw.path("Time").asLong(0L));
            sessionInfo.put("Laps", raw.path("Laps").asInt(0));
            sessionInfo.put("AmbientTemp", raw.path("AmbientTemp").asDouble(25.0));
            sessionInfo.put("RoadTemp", raw.path("RoadTemp").asDouble(35.0));
            sessionInfo.put("WeatherGraphics", raw.path("WeatherGraphics").asText(""));
            if (server.joinLink() != null && !server.joinLink().isBlank()) {
                sessionInfo.put("JoinLink", server.joinLink());
            }
            root.set("SessionInfo", sessionInfo);

            ObjectNode trackInfo = objectMapper.createObjectNode();
            String trackSlug = raw.path("Track").asText("");
            trackInfo.put("name", trackSlug.isBlank() ? "Circuito Oficial" : trackSlug.replace('_', ' '));
            root.set("TrackInfo", trackInfo);

            JsonNode conn = raw.get("ConnectedDrivers");
            if (conn != null && conn.isObject()) {
                root.set("ConnectedDrivers", conn.deepCopy());
            } else {
                ObjectNode emptyConn = objectMapper.createObjectNode();
                emptyConn.set("Drivers", objectMapper.createObjectNode());
                emptyConn.set("GUIDsInPositionalOrder", objectMapper.createArrayNode());
                root.set("ConnectedDrivers", emptyConn);
            }

            JsonNode disc = raw.get("DisconnectedDrivers");
            if (disc != null && disc.isObject()) {
                root.set("DisconnectedDrivers", disc.deepCopy());
            } else {
                ObjectNode emptyDisc = objectMapper.createObjectNode();
                emptyDisc.set("Drivers", objectMapper.createObjectNode());
                emptyDisc.set("GUIDsInPositionalOrder", objectMapper.createArrayNode());
                root.set("DisconnectedDrivers", emptyDisc);
            }

            return root;
        }

        ObjectNode root = raw.deepCopy();
        root.put("serverId", server.id());
        root.put("externalUrl", extUrl);

        // 1. Construir SessionInfo compatible con LiveTimingMessage
        ObjectNode sessionInfo = objectMapper.createObjectNode();
        String resolvedServerName = raw.has("serverName") && !raw.get("serverName").asText("").isBlank()
                ? raw.get("serverName").asText()
                : server.name();
        sessionInfo.put("ServerName", resolvedServerName);
        if (server.joinLink() != null && !server.joinLink().isBlank()) {
            sessionInfo.put("JoinLink", server.joinLink());
        }

        JsonNode sessionNode = raw.get("session");
        if (sessionNode != null && sessionNode.isObject()) {
            String sName = sessionNode.has("name") ? sessionNode.get("name").asText("Practice") : "Practice";
            String sType = sessionNode.has("type") ? sessionNode.get("type").asText("Practice") : sName;
            String track = sessionNode.has("track") ? sessionNode.get("track").asText("") : "";

            sessionInfo.put("Name", sName);
            sessionInfo.put("Track", track);
            sessionInfo.put("TrackConfig", sessionNode.has("layout") ? sessionNode.get("layout").asText("") : "");

            int typeCode = 1;
            if (sType.equalsIgnoreCase("Qualifying") || sType.equalsIgnoreCase("Qualify")) {
                typeCode = 2;
            } else if (sType.equalsIgnoreCase("Race")) {
                typeCode = 3;
            }
            sessionInfo.put("Type", typeCode);

            long timeLeftSec = sessionNode.has("timeLeftSec") ? sessionNode.get("timeLeftSec").asLong(0L) : 0L;
            sessionInfo.put("Time", timeLeftSec);
            sessionInfo.put("Laps", sessionNode.has("laps") ? sessionNode.get("laps").asInt(0) : 0);
            sessionInfo.put("AmbientTemp", sessionNode.has("ambient") ? sessionNode.get("ambient").asDouble(25.0) : 25.0);
            sessionInfo.put("RoadTemp", sessionNode.has("road") ? sessionNode.get("road").asDouble(37.0) : 37.0);
            sessionInfo.put("WeatherGraphics", sessionNode.has("weatherName") ? sessionNode.get("weatherName").asText("") : "");
            if (sessionNode.has("clients")) {
                sessionInfo.put("Clients", sessionNode.get("clients").asInt(0));
            }
            if (sessionNode.has("slots")) {
                sessionInfo.put("Slots", sessionNode.get("slots").asInt(0));
            }
        } else {
            sessionInfo.put("Name", "Practice");
            sessionInfo.put("Track", "");
            sessionInfo.put("Type", 1);
            sessionInfo.put("Time", 0);
            sessionInfo.put("Laps", 0);
            sessionInfo.put("AmbientTemp", 25.0);
            sessionInfo.put("RoadTemp", 37.0);
        }
        root.set("SessionInfo", sessionInfo);

        // 2. Construir TrackInfo (soportando trackName tanto en raíz como dentro de session)
        ObjectNode trackInfo = objectMapper.createObjectNode();
        String trackName = "";
        if (raw.has("trackName") && !raw.get("trackName").asText("").isBlank()) {
            trackName = raw.get("trackName").asText();
        } else if (sessionNode != null && sessionNode.has("trackName") && !sessionNode.get("trackName").asText("").isBlank()) {
            trackName = sessionNode.get("trackName").asText();
        } else if (sessionNode != null && sessionNode.has("track") && !sessionNode.get("track").asText("").isBlank()) {
            trackName = sessionNode.get("track").asText();
        } else {
            trackName = "Circuito Oficial";
        }
        trackInfo.put("name", trackName);
        if (raw.has("trackLength") && !raw.get("trackLength").isNull()) {
            trackInfo.put("length", raw.get("trackLength").asText(""));
        }
        root.set("TrackInfo", trackInfo);

        // 3. Construir ConnectedDrivers y DisconnectedDrivers
        ObjectNode connectedDrivers = objectMapper.createObjectNode();
        ObjectNode connectedDriversMap = objectMapper.createObjectNode();
        ArrayNode connectedGuidsOrder = objectMapper.createArrayNode();

        ObjectNode disconnectedDrivers = objectMapper.createObjectNode();
        ObjectNode disconnectedDriversMap = objectMapper.createObjectNode();
        ArrayNode disconnectedGuidsOrder = objectMapper.createArrayNode();

        JsonNode playersNode = raw.get("players");
        if (playersNode != null && playersNode.isArray()) {
            List<ObjectNode> connectedList = new ArrayList<>();
            Map<String, ObjectNode> disconnectedMap = new LinkedHashMap<>();

            for (JsonNode p : playersNode) {
                if (p == null || !p.isObject()) continue;
                String name = p.has("name") ? p.get("name").asText("Piloto") : "Piloto";
                String guid = p.has("guid") ? p.get("guid").asText(name) : (p.has("id") ? p.get("id").asText(name) : name);

                String carModel = "";
                if (p.has("model") && !p.get("model").asText().isBlank()) {
                    carModel = p.get("model").asText().trim();
                } else if (p.has("carModel") && !p.get("carModel").asText().isBlank()) {
                    carModel = p.get("carModel").asText().trim();
                } else if (p.has("car") && !p.get("car").asText().isBlank()) {
                    carModel = p.get("car").asText().trim();
                }

                String carName = "";
                if (p.has("modelName") && !p.get("modelName").asText().isBlank()) {
                    carName = p.get("modelName").asText().trim();
                } else if (p.has("carName") && !p.get("carName").asText().isBlank()) {
                    carName = p.get("carName").asText().trim();
                } else if (p.has("skinName") && !p.get("skinName").asText().isBlank()) {
                    carName = p.get("skinName").asText().trim();
                }
                if (carName.isBlank()) {
                    carName = carModel.isBlank() ? "Vehículo Oficial" : carModel;
                }

                boolean isDisconnected = false;
                if (p.has("status") && "gone".equalsIgnoreCase(p.get("status").asText())) {
                    isDisconnected = true;
                }
                if (p.has("loaded") && !p.get("loaded").asBoolean()) {
                    isDisconnected = true;
                }
                if (p.has("id") && p.get("id").asInt() < 0) {
                    isDisconnected = true;
                }

                ObjectNode dNode = objectMapper.createObjectNode();
                dNode.put("Split", p.has("gap") ? p.get("gap").asText("-") : "-");

                ObjectNode carInfo = objectMapper.createObjectNode();
                carInfo.put("DriverName", name);
                carInfo.put("DriverGUID", guid);
                carInfo.put("CarModel", carModel);
                carInfo.put("CarName", carName);
                dNode.set("CarInfo", carInfo);

                ObjectNode cars = objectMapper.createObjectNode();
                ObjectNode carData = objectMapper.createObjectNode();
                carData.put("CarName", carName);

                long bestLapNs = parseTimeToNs(p.has("bestLap") ? p.get("bestLap").asText("") : "");
                long lastLapNs = parseTimeToNs(p.has("lastLap") ? p.get("lastLap").asText("") : "");
                carData.put("BestLap", bestLapNs);
                carData.put("LastLap", lastLapNs);
                carData.put("NumLaps", p.has("laps") ? p.get("laps").asInt(0) : 0);
                carData.put("TopSpeedBestLap", p.has("speed") ? p.get("speed").asDouble(0.0) : 0.0);

                if (!carModel.isBlank()) {
                    cars.set(carModel, carData);
                }
                cars.set("default", carData);
                dNode.set("Cars", cars);

                if (!isDisconnected) {
                    dNode.put("Position", p.has("pos") ? p.get("pos").asInt(connectedList.size() + 1) : (connectedList.size() + 1));
                    connectedList.add(dNode);
                } else {
                    String cleanKey = name.trim().toLowerCase(Locale.ROOT);
                    if (!disconnectedMap.containsKey(cleanKey)) {
                        disconnectedMap.put(cleanKey, dNode);
                    } else {
                        ObjectNode existing = disconnectedMap.get(cleanKey);
                        long existingBestLap = existing.path("Cars").path("default").path("BestLap").asLong(0L);
                        int existingLaps = existing.path("Cars").path("default").path("NumLaps").asInt(0);
                        int newLaps = carData.path("NumLaps").asInt(0);

                        if (bestLapNs > 0 && (existingBestLap == 0L || bestLapNs < existingBestLap)) {
                            carData.put("NumLaps", existingLaps + newLaps);
                            disconnectedMap.put(cleanKey, dNode);
                        } else {
                            JsonNode existingDefault = existing.path("Cars").path("default");
                            if (existingDefault.isObject()) {
                                ((ObjectNode) existingDefault).put("NumLaps", existingLaps + newLaps);
                            }
                        }
                    }
                }
            }

            int connPos = 1;
            for (ObjectNode node : connectedList) {
                String guid = node.path("CarInfo").path("DriverGUID").asText("PILOT_" + connPos);
                node.put("Position", connPos);
                connectedDriversMap.set(guid, node);
                connectedGuidsOrder.add(guid);
                connPos++;
            }

            List<ObjectNode> discList = new ArrayList<>(disconnectedMap.values());
            discList.sort((a, b) -> {
                long lapA = a.path("Cars").path("default").path("BestLap").asLong(0L);
                long lapB = b.path("Cars").path("default").path("BestLap").asLong(0L);
                if (lapA > 0 && lapB > 0) return Long.compare(lapA, lapB);
                if (lapA > 0) return -1;
                if (lapB > 0) return 1;
                return Integer.compare(b.path("Cars").path("default").path("NumLaps").asInt(0),
                        a.path("Cars").path("default").path("NumLaps").asInt(0));
            });

            long leaderLapNs = discList.isEmpty() ? 0L : discList.get(0).path("Cars").path("default").path("BestLap").asLong(0L);
            int discPos = 1;
            for (ObjectNode node : discList) {
                String guid = node.path("CarInfo").path("DriverGUID").asText("DISC_" + discPos);
                node.put("Position", discPos);

                long bestLap = node.path("Cars").path("default").path("BestLap").asLong(0L);
                if (discPos == 1 || leaderLapNs == 0L || bestLap == 0L) {
                    node.put("Split", "--");
                } else {
                    double gapSec = (bestLap - leaderLapNs) / 1_000_000_000.0;
                    node.put("Split", String.format(Locale.US, "+%.3f", gapSec));
                }

                disconnectedDriversMap.set(guid, node);
                disconnectedGuidsOrder.add(guid);
                discPos++;
            }
        }

        connectedDrivers.set("Drivers", connectedDriversMap);
        connectedDrivers.set("GUIDsInPositionalOrder", connectedGuidsOrder);
        root.set("ConnectedDrivers", connectedDrivers);

        disconnectedDrivers.set("Drivers", disconnectedDriversMap);
        disconnectedDrivers.set("GUIDsInPositionalOrder", disconnectedGuidsOrder);
        root.set("DisconnectedDrivers", disconnectedDrivers);

        return root;
    }

    private long parseTimeToNs(String timeStr) {
        if (timeStr == null || timeStr.isBlank()) return 0L;
        try {
            String[] parts = timeStr.trim().split(":");
            if (parts.length == 2) {
                long minutes = Long.parseLong(parts[0].trim());
                double seconds = Double.parseDouble(parts[1].trim());
                return (long) ((minutes * 60.0 + seconds) * 1_000_000_000.0);
            } else if (parts.length == 1) {
                double seconds = Double.parseDouble(parts[0].trim());
                return (long) (seconds * 1_000_000_000.0);
            }
        } catch (Exception ignored) {
        }
        return 0L;
    }

    private JsonNode fetchWsSnapshot(ServerConfig server) throws Exception {
        CompletableFuture<String> payloadFuture = new CompletableFuture<>();
        StringBuilder buffer = new StringBuilder();

        WebSocket.Listener listener = new WebSocket.Listener() {
            @Override
            public void onOpen(WebSocket webSocket) {
                WebSocket.Listener.super.onOpen(webSocket);
            }

            @Override
            public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                buffer.append(data);
                if (last) {
                    payloadFuture.complete(buffer.toString());
                    try {
                        webSocket.sendClose(WebSocket.NORMAL_CLOSURE, "Snapshot received");
                    } catch (Exception ignored) {
                    }
                }
                return WebSocket.Listener.super.onText(webSocket, data, last);
            }

            @Override
            public void onError(WebSocket webSocket, Throwable error) {
                payloadFuture.completeExceptionally(error);
                WebSocket.Listener.super.onError(webSocket, error);
            }
        };

        httpClient.newWebSocketBuilder()
                .header("Origin", server.origin())
                .connectTimeout(Duration.ofSeconds(3))
                .buildAsync(URI.create(server.wsUrl()), listener)
                .join();

        String rawJson = payloadFuture.get(4, TimeUnit.SECONDS);
        if (rawJson == null || rawJson.isBlank()) {
            return null;
        }

        JsonNode root = objectMapper.readTree(rawJson);
        if (root.has("Message")) {
            return root.get("Message");
        }
        return root;
    }
}

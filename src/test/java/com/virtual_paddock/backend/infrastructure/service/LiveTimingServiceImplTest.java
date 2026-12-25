package com.virtual_paddock.backend.infrastructure.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class LiveTimingServiceImplTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void configuredServersPointToAcsmPremiumLiveTiming() {
        LiveTimingServiceImpl service = new LiveTimingServiceImpl();
        List<Map<String, Object>> servers = service.getConfiguredServers();

        assertEquals(1, servers.size());
        Map<String, Object> server = servers.get(0);
        assertEquals("fda-gtwc", server.get("id"));
        assertEquals("FDA GT WORLD CHALLENGE", server.get("name"));
        assertEquals("https://usa6.assettohosting.com:50007/live-timing", server.get("externalUrl"));
        assertEquals("https://acstuff.ru/s/q:race/online/join?ip=15.204.142.9&httpPort=28007", server.get("joinLink"));
    }

    @Test
    void transformsAcsmLeaderboardJsonCorrectly() throws Exception {
        LiveTimingServiceImpl service = new LiveTimingServiceImpl();

        Method resolve = LiveTimingServiceImpl.class.getDeclaredMethod("resolveServerConfig", String.class);
        resolve.setAccessible(true);
        Object serverConfig = resolve.invoke(service, "fda-gtwc");

        Method transform = LiveTimingServiceImpl.class.getDeclaredMethod(
                "transformPublicLiveJson",
                JsonNode.class,
                serverConfig.getClass()
        );
        transform.setAccessible(true);

        JsonNode raw = mapper.readTree("""
                {
                  "ServerName": "AssettoHosting.com",
                  "Track": "jr_daytona_2026",
                  "TrackConfig": "road_course",
                  "Name": "Practice",
                  "Type": 1,
                  "Time": 120,
                  "Laps": 0,
                  "AmbientTemp": 25,
                  "RoadTemp": 35,
                  "WeatherGraphics": "3_clear",
                  "ConnectedDrivers": null,
                  "DisconnectedDrivers": null
                }
                """);

        JsonNode result = (JsonNode) transform.invoke(service, raw, serverConfig);

        assertEquals("fda-gtwc", result.path("serverId").asText());
        assertEquals("https://usa6.assettohosting.com:50007/live-timing", result.path("externalUrl").asText());
        assertEquals("FDA GT WORLD CHALLENGE", result.path("SessionInfo").path("ServerName").asText());
        assertEquals("jr_daytona_2026", result.path("SessionInfo").path("Track").asText());
        assertEquals("Practice", result.path("SessionInfo").path("Name").asText());
        assertEquals(25.0, result.path("SessionInfo").path("AmbientTemp").asDouble());
        assertEquals(35.0, result.path("SessionInfo").path("RoadTemp").asDouble());
        assertTrue(result.path("SessionInfo").path("JoinLink").asText().contains("httpPort=28007"));
        assertTrue(result.path("ConnectedDrivers").path("Drivers").isObject());
        assertTrue(result.path("DisconnectedDrivers").path("Drivers").isObject());
    }
}

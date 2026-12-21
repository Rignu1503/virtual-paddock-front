package com.virtual_paddock.backend.infrastructure.abstract_service;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;

public interface ILiveTimingService {
    JsonNode getLiveTimingSnapshot();
    JsonNode getLiveTimingSnapshot(String serverId);
    List<Map<String, Object>> getConfiguredServers();
}

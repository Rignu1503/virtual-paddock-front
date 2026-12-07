package com.virtual_paddock.backend.infrastructure.service;

import com.virtual_paddock.backend.api.dtos.raceresult.RaceResultBulkItemRequest;
import com.virtual_paddock.backend.api.dtos.raceresult.RaceResultBulkRequest;
import com.virtual_paddock.backend.domain.entities.Driver;
import com.virtual_paddock.backend.domain.entities.RaceEvent;
import com.virtual_paddock.backend.domain.repositories.DriverRepository;
import com.virtual_paddock.backend.domain.repositories.RaceEventRepository;
import com.virtual_paddock.backend.infrastructure.abstract_service.ISimulatorImportService;
import com.virtual_paddock.backend.infrastructure.helper.simulator.FileEncodingHelper;
import com.virtual_paddock.backend.infrastructure.helper.simulator.ISimulatorLogParser;
import com.virtual_paddock.backend.infrastructure.helper.simulator.LapTimeHelper;
import com.virtual_paddock.backend.utils.exeption.BadRequestException;
import com.virtual_paddock.backend.utils.exeption.ErrorMessages;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class SimulatorImportServiceImpl implements ISimulatorImportService {

    private final RaceEventRepository raceEventRepository;
    private final DriverRepository driverRepository;
    private final List<ISimulatorLogParser> parsers;

    private RaceEvent find(UUID id) {
        return this.raceEventRepository.findById(id).orElseThrow(() ->
                new BadRequestException(ErrorMessages.IdNotFound("RaceEvent")));
    }

    @Override
    @Transactional(readOnly = true)
    public RaceResultBulkRequest parseSimulatorFile(MultipartFile file, UUID raceEventId) {
        RaceEvent raceEvent = find(raceEventId);

        String filename = file.getOriginalFilename() != null ? file.getOriginalFilename().toLowerCase() : "";
        List<Driver> allDrivers = resolveScopedDrivers(raceEvent);

        List<RaceResultBulkItemRequest> items;

        try {
            byte[] fileBytes = file.getBytes();
            String content = FileEncodingHelper.decodeUniversalString(fileBytes).trim();

            ISimulatorLogParser parser = parsers.stream()
                    .filter(p -> p.supports(filename, content))
                    .findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("Formato de simulador no reconocido o no soportado: " + filename));

            items = parser.parse(content, allDrivers);
        } catch (Exception e) {
            throw new IllegalArgumentException("Error al procesar el archivo de resultados: " + e.getMessage(), e);
        }

        LapTimeHelper.resolveFastestLap(items);
        deduplicateMatchedDrivers(items);

        return RaceResultBulkRequest.builder()
                .results(items)
                .build();
    }

    /**
     * Evita que un mismo piloto (driverId) quede asignado a dos filas distintas del mismo log.
     * Si ocurre un emparejamiento duplicado, la fila duplicada queda sin emparejar (driverId = null)
     * para que el administrador pueda revisarla en la vista previa.
     */
    private void deduplicateMatchedDrivers(List<RaceResultBulkItemRequest> items) {
        Set<UUID> seenDriverIds = new HashSet<>();
        for (RaceResultBulkItemRequest item : items) {
            UUID driverId = item.getDriverId();
            if (driverId != null) {
                if (!seenDriverIds.add(driverId)) {
                    item.setDriverId(null);
                }
            }
        }
    }

    private List<Driver> resolveScopedDrivers(RaceEvent raceEvent) {
        if (raceEvent != null && raceEvent.getSeason() != null) {
            List<Driver> seasonDrivers = driverRepository.findByFilter(
                    null, null, raceEvent.getSeason().getId(), null, Pageable.unpaged()
            ).getContent();
            if (!seasonDrivers.isEmpty()) {
                return seasonDrivers;
            }
            if (raceEvent.getSeason().getChampionship() != null) {
                List<Driver> champDrivers = driverRepository.findByFilter(
                        null, raceEvent.getSeason().getChampionship().getId(), null, null, Pageable.unpaged()
                ).getContent();
                if (!champDrivers.isEmpty()) {
                    return champDrivers;
                }
            }
        }
        return driverRepository.findAll();
    }
}

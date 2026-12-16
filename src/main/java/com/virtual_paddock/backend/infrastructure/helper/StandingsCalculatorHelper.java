package com.virtual_paddock.backend.infrastructure.helper;

import com.virtual_paddock.backend.api.dtos.standings.DriverStandingResponse;
import com.virtual_paddock.backend.api.dtos.standings.TeamStandingResponse;
import com.virtual_paddock.backend.domain.entities.Driver;
import com.virtual_paddock.backend.domain.entities.RaceEvent;
import com.virtual_paddock.backend.domain.entities.RaceResult;
import com.virtual_paddock.backend.domain.entities.Sanction;
import com.virtual_paddock.backend.domain.entities.Team;
import com.virtual_paddock.backend.utils.enums.SanctionStatus;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

@Component
public class StandingsCalculatorHelper {

    /**
     * Calcula la clasificación de pilotos a partir de los eventos de carrera y sanciones,
     * calculando automáticamente la columna gap y la posición previa (prevPosition).
     */
    public List<DriverStandingResponse> calculateDriverStandings(List<RaceEvent> raceEvents, String category) {
        if (raceEvents == null || raceEvents.isEmpty()) {
            return Collections.emptyList();
        }

        List<RaceEvent> uniqueEvents = deduplicateEvents(raceEvents);
        List<DriverStandingResponse> standings = computeDriverStandingsRaw(uniqueEvents, category);
        if (standings.isEmpty()) {
            return Collections.emptyList();
        }

        // 1. Calcular gap con respecto al líder
        int leaderPoints = standings.get(0).getPoints() != null ? standings.get(0).getPoints() : 0;
        for (int i = 0; i < standings.size(); i++) {
            DriverStandingResponse ds = standings.get(i);
            if (i == 0) {
                ds.setGap("-");
            } else {
                int pts = ds.getPoints() != null ? ds.getPoints() : 0;
                ds.setGap("-" + (leaderPoints - pts));
            }
        }

        // 2. Calcular prevPosition excluyendo el último evento completado
        List<RaceEvent> completedEvents = uniqueEvents.stream()
                .filter(re -> re.getRaceResults() != null && !re.getRaceResults().isEmpty())
                .sorted(Comparator.comparing(
                        (RaceEvent re) -> re.getDate() != null ? re.getDate() : Instant.EPOCH
                ).thenComparing(
                        re -> re.getRoundNumber() != null ? re.getRoundNumber() : ""
                ))
                .toList();

        if (completedEvents.size() >= 2) {
            List<RaceEvent> priorEvents = completedEvents.subList(0, completedEvents.size() - 1);
            List<DriverStandingResponse> priorStandings = computeDriverStandingsRaw(priorEvents, category);
            Map<UUID, Integer> priorPosMap = new HashMap<>();
            for (DriverStandingResponse ps : priorStandings) {
                if (ps.getDriverId() != null) {
                    priorPosMap.put(ps.getDriverId(), ps.getPosition());
                }
            }
            for (DriverStandingResponse ds : standings) {
                ds.setPrevPosition(priorPosMap.get(ds.getDriverId()));
            }
        } else {
            for (DriverStandingResponse ds : standings) {
                ds.setPrevPosition(null);
            }
        }

        return standings;
    }

    /**
     * Cálculo base sin gap ni prevPosition para permitir cálculos acumulados previos.
     */
    private List<DriverStandingResponse> computeDriverStandingsRaw(List<RaceEvent> raceEvents, String category) {
        if (raceEvents == null || raceEvents.isEmpty()) {
            return Collections.emptyList();
        }

        List<RaceEvent> uniqueEvents = deduplicateEvents(raceEvents);

        // 1. Extraer resultados de carrera filtrados por categoría opcional (deduplicados por ID)
        Set<UUID> seenResultIds = new HashSet<>();
        List<RaceResult> allResults = uniqueEvents.stream()
                .filter(re -> re.getRaceResults() != null)
                .flatMap(re -> re.getRaceResults().stream())
                .filter(rr -> rr.getId() == null || seenResultIds.add(rr.getId()))
                .filter(rr -> category == null || category.trim().isEmpty() || category.equalsIgnoreCase(rr.getCategory()))
                .toList();

        // 2. Extraer sanciones APLICADAS con deducción de puntos (deduplicadas por ID)
        Set<UUID> seenSanctionIds = new HashSet<>();
        List<Sanction> allSanctions = uniqueEvents.stream()
                .filter(re -> re.getSanctions() != null)
                .flatMap(re -> re.getSanctions().stream())
                .filter(s -> s.getId() == null || seenSanctionIds.add(s.getId()))
                .filter(s -> s.getStatus() == null || s.getStatus() == SanctionStatus.APLICADO)
                .filter(s -> s.getPointsDeduction() != null && s.getPointsDeduction() > 0 && s.getDriver() != null)
                .toList();

        // 3. Mapear deducción de puntos por ID de piloto
        Map<UUID, Integer> pointsDeductionsByDriver = allSanctions.stream()
                .collect(Collectors.groupingBy(
                        s -> s.getDriver().getId(),
                        Collectors.summingInt(Sanction::getPointsDeduction)
                ));

        // 4. Agrupar resultados por piloto
        Map<Driver, List<RaceResult>> resultsByDriver = allResults.stream()
                .filter(rr -> rr.getDriver() != null)
                .collect(Collectors.groupingBy(RaceResult::getDriver));

        List<DriverStandingResponse> standings = new ArrayList<>();

        for (Map.Entry<Driver, List<RaceResult>> entry : resultsByDriver.entrySet()) {
            Driver driver = entry.getKey();
            List<RaceResult> driverResults = entry.getValue();

            int totalRacePoints = driverResults.stream()
                    .mapToInt(r -> isDisqualifiedOrNonScoring(r.getStatus()) ? 0 : (r.getPoints() != null ? r.getPoints() : 0))
                    .sum();

            int deduction = pointsDeductionsByDriver.getOrDefault(driver.getId(), 0);
            int finalPoints = Math.max(0, totalRacePoints - deduction);

            int wins = (int) driverResults.stream()
                    .filter(r -> !isDisqualifiedOrNonScoring(r.getStatus()))
                    .filter(r -> r.getPosition() != null && r.getPosition() == 1)
                    .count();

            int podiums = (int) driverResults.stream()
                    .filter(r -> !isDisqualifiedOrNonScoring(r.getStatus()))
                    .filter(r -> r.getPosition() != null && r.getPosition() >= 1 && r.getPosition() <= 3)
                    .count();

            int fastestLaps = (int) driverResults.stream()
                    .filter(r -> !isDisqualified(r.getStatus()))
                    .filter(r -> Boolean.TRUE.equals(r.getFastestLap()))
                    .count();

            int racesCount = driverResults.size();
            String driverCategory = driverResults.isEmpty() ? null : driverResults.get(0).getCategory();
            Team team = driver.getTeam();

            standings.add(DriverStandingResponse.builder()
                    .driverId(driver.getId())
                    .driverName(driver.getName())
                    .gamertag(driver.getGamertag())
                    .nationality(driver.getNationality())
                    .carNumber(driver.getCarNumber())
                    .carModel(driver.getCarModel())
                    .category(driverCategory)
                    .teamId(team != null ? team.getId() : null)
                    .teamName(team != null ? team.getName() : "Privado / Sin Equipo")
                    .points(finalPoints)
                    .penaltyPoints(deduction)
                    .wins(wins)
                    .podiums(podiums)
                    .fastestLaps(fastestLaps)
                    .polePositions(0)
                    .racesCount(racesCount)
                    .build());
        }

        // 5. Criterios oficiales de desempate: Puntos desc, Victorias desc, Podios desc, Vueltas rápidas desc
        standings.sort(
                Comparator.comparing(DriverStandingResponse::getPoints).reversed()
                        .thenComparing(Comparator.comparing(DriverStandingResponse::getWins).reversed())
                        .thenComparing(Comparator.comparing(DriverStandingResponse::getPodiums).reversed())
                        .thenComparing(Comparator.comparing(DriverStandingResponse::getFastestLaps).reversed())
        );

        // 6. Asignar posiciones ordinales
        for (int i = 0; i < standings.size(); i++) {
            standings.get(i).setPosition(i + 1);
        }

        return standings;
    }

    /**
     * Calcula la clasificación de equipos/escuderías a partir de la tabla de pilotos (sin contexto de eventos).
     */
    public List<TeamStandingResponse> calculateTeamStandings(List<DriverStandingResponse> driverStandings) {
        return calculateTeamStandings(driverStandings, null, null);
    }

    /**
     * Calcula la clasificación de constructores con cálculo de gap y prevPosition.
     */
    public List<TeamStandingResponse> calculateTeamStandings(
            List<DriverStandingResponse> driverStandings,
            List<RaceEvent> raceEvents,
            String category
    ) {
        if (driverStandings == null || driverStandings.isEmpty()) {
            return Collections.emptyList();
        }

        List<TeamStandingResponse> teamStandings = computeTeamStandingsRaw(driverStandings);
        if (teamStandings.isEmpty()) {
            return Collections.emptyList();
        }

        // 1. Calcular gap con respecto al líder de constructores
        int leaderPoints = teamStandings.get(0).getPoints() != null ? teamStandings.get(0).getPoints() : 0;
        for (int i = 0; i < teamStandings.size(); i++) {
            TeamStandingResponse ts = teamStandings.get(i);
            if (i == 0) {
                ts.setGap("-");
            } else {
                int pts = ts.getPoints() != null ? ts.getPoints() : 0;
                ts.setGap("-" + (leaderPoints - pts));
            }
        }

        // 2. Calcular prevPosition excluyendo el último evento completado
        if (raceEvents != null && !raceEvents.isEmpty()) {
            List<RaceEvent> completedEvents = deduplicateEvents(raceEvents).stream()
                    .filter(re -> re.getRaceResults() != null && !re.getRaceResults().isEmpty())
                    .sorted(Comparator.comparing(
                            (RaceEvent re) -> re.getDate() != null ? re.getDate() : Instant.EPOCH
                    ).thenComparing(
                            re -> re.getRoundNumber() != null ? re.getRoundNumber() : ""
                    ))
                    .toList();

            if (completedEvents.size() >= 2) {
                List<RaceEvent> priorEvents = completedEvents.subList(0, completedEvents.size() - 1);
                List<DriverStandingResponse> priorDriverStandings = computeDriverStandingsRaw(priorEvents, category);
                List<TeamStandingResponse> priorTeamStandings = computeTeamStandingsRaw(priorDriverStandings);
                Map<UUID, Integer> priorTeamPosMap = new HashMap<>();
                for (TeamStandingResponse pts : priorTeamStandings) {
                    if (pts.getTeamId() != null) {
                        priorTeamPosMap.put(pts.getTeamId(), pts.getPosition());
                    }
                }
                for (TeamStandingResponse ts : teamStandings) {
                    ts.setPrevPosition(priorTeamPosMap.get(ts.getTeamId()));
                }
            } else {
                for (TeamStandingResponse ts : teamStandings) {
                    ts.setPrevPosition(null);
                }
            }
        } else {
            for (TeamStandingResponse ts : teamStandings) {
                ts.setPrevPosition(null);
            }
        }

        return teamStandings;
    }

    private List<TeamStandingResponse> computeTeamStandingsRaw(List<DriverStandingResponse> driverStandings) {
        if (driverStandings == null || driverStandings.isEmpty()) {
            return Collections.emptyList();
        }

        Map<UUID, List<DriverStandingResponse>> driversByTeam = driverStandings.stream()
                .filter(ds -> ds.getTeamId() != null)
                .collect(Collectors.groupingBy(DriverStandingResponse::getTeamId));

        List<TeamStandingResponse> teamStandings = new ArrayList<>();

        for (Map.Entry<UUID, List<DriverStandingResponse>> entry : driversByTeam.entrySet()) {
            List<DriverStandingResponse> teamDrivers = entry.getValue();
            DriverStandingResponse first = teamDrivers.get(0);

            int combinedPoints = teamDrivers.stream().mapToInt(DriverStandingResponse::getPoints).sum();
            int combinedPenaltyPoints = teamDrivers.stream()
                    .mapToInt(ds -> ds.getPenaltyPoints() != null ? ds.getPenaltyPoints() : 0)
                    .sum();
            int combinedWins = teamDrivers.stream().mapToInt(DriverStandingResponse::getWins).sum();
            int combinedPodiums = teamDrivers.stream().mapToInt(DriverStandingResponse::getPodiums).sum();
            int maxRaces = teamDrivers.stream().mapToInt(DriverStandingResponse::getRacesCount).max().orElse(0);

            teamStandings.add(TeamStandingResponse.builder()
                    .teamId(first.getTeamId())
                    .teamName(first.getTeamName())
                    .carModel(first.getCarModel())
                    .category(first.getCategory())
                    .points(combinedPoints)
                    .penaltyPoints(combinedPenaltyPoints)
                    .wins(combinedWins)
                    .podiums(combinedPodiums)
                    .racesCount(maxRaces)
                    .build());
        }

        teamStandings.sort(
                Comparator.comparing(TeamStandingResponse::getPoints).reversed()
                        .thenComparing(Comparator.comparing(TeamStandingResponse::getWins).reversed())
                        .thenComparing(Comparator.comparing(TeamStandingResponse::getPodiums).reversed())
        );

        for (int i = 0; i < teamStandings.size(); i++) {
            teamStandings.get(i).setPosition(i + 1);
        }

        return teamStandings;
    }

    private boolean isDisqualified(String status) {
        if (status == null) return false;
        String upper = status.trim().toUpperCase(Locale.ROOT);
        return upper.equals("DQ") || upper.equals("DSQ") || upper.contains("DESCALIF") || upper.contains("DISQUALIF");
    }

    private boolean isDisqualifiedOrNonScoring(String status) {
        if (status == null) return false;
        String upper = status.trim().toUpperCase(Locale.ROOT);
        return isDisqualified(upper)
                || upper.equals("DNF")
                || upper.equals("DNS")
                || upper.equals("RET")
                || upper.equals("NC")
                || upper.contains("ABANDON")
                || upper.contains("RETIRED");
    }

    private List<RaceEvent> deduplicateEvents(List<RaceEvent> raceEvents) {
        if (raceEvents == null || raceEvents.size() <= 1) {
            return raceEvents != null ? raceEvents : Collections.emptyList();
        }
        Set<UUID> seenIds = new HashSet<>();
        List<RaceEvent> unique = new ArrayList<>(raceEvents.size());
        for (RaceEvent re : raceEvents) {
            if (re == null) continue;
            if (re.getId() == null || seenIds.add(re.getId())) {
                unique.add(re);
            }
        }
        return unique;
    }
}

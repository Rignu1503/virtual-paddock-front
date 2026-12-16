package com.virtual_paddock.backend.infrastructure.service;

import com.virtual_paddock.backend.api.dtos.raceresult.RaceResultBulkItemRequest;
import com.virtual_paddock.backend.domain.entities.Championship;
import com.virtual_paddock.backend.domain.entities.Driver;
import com.virtual_paddock.backend.domain.entities.RaceEvent;
import com.virtual_paddock.backend.domain.entities.RaceResult;
import com.virtual_paddock.backend.domain.entities.Season;
import com.virtual_paddock.backend.utils.enums.RaceType;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class RaceCalculationServiceTest {

    private final RaceCalculationService service = new RaceCalculationService();

    @Test
    void calculateRaceResults_enforcesFiaOrderingAndZeroPointsForDnfAndDq() {
        Championship championship = new Championship();
        championship.setCategory("GT3");
        championship.setFastestLapPoints(1);

        Season season = new Season();
        season.setChampionship(championship);

        RaceEvent event = new RaceEvent();
        event.setSeason(season);
        event.setRaceType(RaceType.NORMAL);

        UUID d1 = UUID.randomUUID();
        UUID d2 = UUID.randomUUID();
        UUID d3 = UUID.randomUUID();
        UUID d4 = UUID.randomUUID();

        Map<UUID, Driver> drivers = Map.of(
                d1, Driver.builder().id(d1).name("Leader").build(),
                d2, Driver.builder().id(d2).name("Second").build(),
                d3, Driver.builder().id(d3).name("Retired").build(),
                d4, Driver.builder().id(d4).name("Disqualified").build()
        );

        List<RaceResultBulkItemRequest> items = List.of(
                // DQ tenía el mejor tiempo y 20 vueltas, pero debe quedar último (P4) con 0 pts
                RaceResultBulkItemRequest.builder()
                        .driverId(d4).totalTime("30:00.000").lapsCompleted(20).status("DESCALIFICADO").fastestLap(true).finishOrder(1).build(),
                // DNF con 12 vueltas debe quedar P3 (delante del DQ) con 0 pts
                RaceResultBulkItemRequest.builder()
                        .driverId(d3).totalTime("18:00.000").lapsCompleted(12).status("DNF").finishOrder(3).build(),
                // Leader con 20 vueltas y +5s de penalización (30:10.000 + 5s = 30:15.000) -> cae detrás de Second (30:12.000)
                RaceResultBulkItemRequest.builder()
                        .driverId(d1).totalTime("30:10.000").penaltiesSeconds(5).lapsCompleted(20).status("FINISHED").finishOrder(2).build(),
                RaceResultBulkItemRequest.builder()
                        .driverId(d2).totalTime("30:12.000").penaltiesSeconds(0).lapsCompleted(20).status("FINISHED").fastestLap(false).finishOrder(4).build()
        );

        List<RaceResult> results = service.calculateRaceResults(event, items, drivers);
        assertEquals(4, results.size());

        // P1: Second (30:12.000) -> 25 pts
        assertEquals(d2, results.get(0).getDriver().getId());
        assertEquals(1, results.get(0).getPosition());
        assertEquals("FINISHED", results.get(0).getStatus());
        assertEquals("LEADER", results.get(0).getGap());
        assertEquals(25, results.get(0).getPoints());

        // P2: Leader (30:15.000 tras +5s) -> 18 pts, gap +3.000s
        assertEquals(d1, results.get(1).getDriver().getId());
        assertEquals(2, results.get(1).getPosition());
        assertEquals("30:15.000", results.get(1).getTotalTime());
        assertEquals("+3.000s", results.get(1).getGap());
        assertEquals(18, results.get(1).getPoints());

        // P3: Retired -> DNF, 0 pts
        assertEquals(d3, results.get(2).getDriver().getId());
        assertEquals(3, results.get(2).getPosition());
        assertEquals("DNF", results.get(2).getStatus());
        assertEquals("DNF", results.get(2).getGap());
        assertEquals(0, results.get(2).getPoints());

        // P4: Disqualified -> DQ, 0 pts (aunque tenía FL)
        assertEquals(d4, results.get(3).getDriver().getId());
        assertEquals(4, results.get(3).getPosition());
        assertEquals("DQ", results.get(3).getStatus());
        assertEquals("DQ", results.get(3).getGap());
        assertEquals(0, results.get(3).getPoints());
    }
}

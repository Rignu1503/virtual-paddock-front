package com.virtual_paddock.backend.infrastructure.service;

import com.virtual_paddock.backend.api.dtos.incident_claim.IncidentClaimResponse;
import com.virtual_paddock.backend.api.dtos.incident_claim.IncidentClaimReviewRequest;
import com.virtual_paddock.backend.api.dtos.sanction.SanctionRequest;
import com.virtual_paddock.backend.api.dtos.sanction.SanctionResponse;
import com.virtual_paddock.backend.api.dtos.sanction.SanctionUpdate;
import com.virtual_paddock.backend.domain.entities.Driver;
import com.virtual_paddock.backend.domain.entities.IncidentClaim;
import com.virtual_paddock.backend.domain.entities.RaceEvent;
import com.virtual_paddock.backend.domain.entities.Sanction;
import com.virtual_paddock.backend.domain.repositories.DriverRepository;
import com.virtual_paddock.backend.domain.repositories.IncidentClaimRepository;
import com.virtual_paddock.backend.domain.repositories.RaceEventRepository;
import com.virtual_paddock.backend.domain.repositories.SanctionRepository;
import com.virtual_paddock.backend.infrastructure.abstract_service.ISanctionService;
import com.virtual_paddock.backend.infrastructure.mapper.IncidentClaimMapper;
import com.virtual_paddock.backend.utils.enums.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class IncidentClaimServiceImplTest {

    @Mock private IncidentClaimRepository incidentClaimRepository;
    @Mock private RaceEventRepository raceEventRepository;
    @Mock private DriverRepository driverRepository;
    @Mock private ISanctionService sanctionService;
    @Mock private SanctionRepository sanctionRepository;
    @Mock private IncidentClaimMapper incidentClaimMapper;

    @InjectMocks
    private IncidentClaimServiceImpl service;

    @Test
    void review_updatesExistingSanctionWithoutDuplicatingAndSupportsDsq() {
        UUID claimId = UUID.randomUUID();
        UUID sanctionId = UUID.randomUUID();
        UUID driverId = UUID.randomUUID();
        UUID raceEventId = UUID.randomUUID();

        Driver driver = Driver.builder().id(driverId).name("Driver A").build();
        RaceEvent event = new RaceEvent();
        event.setId(raceEventId);
        Sanction existingSanction = Sanction.builder().id(sanctionId).driver(driver).raceEvent(event).build();

        IncidentClaim claim = IncidentClaim.builder()
                .id(claimId)
                .ticketNumber("INC-2026-0001")
                .raceEvent(event)
                .reportedDriver(driver)
                .reportedDriverName("Driver A")
                .incidentType(IncidentClaimType.COLISION)
                .sanction(existingSanction)
                .build();

        IncidentClaimReviewRequest req = IncidentClaimReviewRequest.builder()
                .status(IncidentClaimStatus.APLICADO)
                .penaltyType(IncidentPenaltyType.DSQ)
                .penaltySeconds(5)
                .pointsDeduction(0)
                .stewardNotes("Maniobra peligrosa")
                .build();

        when(incidentClaimRepository.findById(claimId)).thenReturn(Optional.of(claim));
        when(incidentClaimRepository.save(claim)).thenReturn(claim);
        when(incidentClaimMapper.toResponse(claim)).thenReturn(IncidentClaimResponse.builder().id(claimId).sanctionId(sanctionId).build());

        service.review(claimId, req);

        ArgumentCaptor<SanctionUpdate> updateCaptor = ArgumentCaptor.forClass(SanctionUpdate.class);
        verify(sanctionService).update(eq(sanctionId), updateCaptor.capture());
        verify(sanctionService, never()).create(any(SanctionRequest.class));

        SanctionUpdate sent = updateCaptor.getValue();
        assertEquals(SanctionSeverity.DESCALIFICACION, sent.getSeverity());
        assertEquals(0, sent.getPenaltySeconds());
        assertTrue(sent.getDetail().contains("[DESCALIFICADO (DSQ)]"));
    }

    @Test
    void review_whenDismissed_deletesLinkedSanctionAndUnlinks() {
        UUID claimId = UUID.randomUUID();
        UUID sanctionId = UUID.randomUUID();
        Driver driver = Driver.builder().id(UUID.randomUUID()).name("Driver A").build();
        RaceEvent event = new RaceEvent();
        event.setId(UUID.randomUUID());
        Sanction existingSanction = Sanction.builder().id(sanctionId).driver(driver).raceEvent(event).build();

        IncidentClaim claim = IncidentClaim.builder()
                .id(claimId)
                .ticketNumber("INC-2026-0002")
                .raceEvent(event)
                .reportedDriver(driver)
                .sanction(existingSanction)
                .build();

        IncidentClaimReviewRequest req = IncidentClaimReviewRequest.builder()
                .status(IncidentClaimStatus.DESESTIMADO)
                .penaltyType(IncidentPenaltyType.NINGUNA)
                .build();

        when(incidentClaimRepository.findById(claimId)).thenReturn(Optional.of(claim));
        when(incidentClaimRepository.save(claim)).thenReturn(claim);
        when(incidentClaimMapper.toResponse(claim)).thenReturn(IncidentClaimResponse.builder().id(claimId).build());

        service.review(claimId, req);

        assertNull(claim.getSanction());
        verify(incidentClaimRepository).saveAndFlush(claim);
        verify(sanctionService).delete(sanctionId);
    }
}

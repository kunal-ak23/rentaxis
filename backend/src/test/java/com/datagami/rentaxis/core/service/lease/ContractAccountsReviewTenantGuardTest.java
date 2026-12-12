package com.datagami.rentaxis.core.service.lease;

import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.core.security.LeaseAccessPolicy;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Lease;
import com.datagami.rentaxis.domain.entity.enums.LeaseStatus;
import com.datagami.rentaxis.domain.repository.LeaseRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The two tenant checks of the accounts review that the Hibernate tenant filter also covers in a
 * running app (review #536 r1: their mutations survived the IT, because the filter answered
 * first). Here nothing filters, so each check is the only thing standing.
 */
class ContractAccountsReviewTenantGuardTest {

    private final UUID mine = UUID.randomUUID();
    private final UUID theirs = UUID.randomUUID();

    @AfterEach
    void clear() {
        TenantContextHolder.clear();
    }

    @Test
    void aRowLockThatReturnsAnotherOrganisationsContractIsNotFound() {
        LeaseRepository leases = mock(LeaseRepository.class);
        LeaseAccessPolicy access = mock(LeaseAccessPolicy.class);
        UUID id = UUID.randomUUID();
        Lease foreign = new Lease();
        foreign.setId(id);
        foreign.setTenantId(theirs);
        foreign.setStatus(LeaseStatus.DRAFT);
        foreign.setAccountsSubmittedAt(Instant.now());
        when(leases.findByIdForUpdate(id)).thenReturn(Optional.of(foreign));
        ContractAccountsReviewService service = new ContractAccountsReviewService(leases, null, null, access, null, null,
                mock(PlatformTransactionManager.class));

        TenantContextHolder.setTenantId(mine);
        assertThatThrownBy(() -> service.returnToLeasing(id, "not yours", null)).isInstanceOf(NotFoundException.class);
        verify(leases, never()).saveAndFlush(any());
    }

    @Test
    void theQueueAsksTheDatabaseForTheCallersOrganisationOnly() {
        LeaseRepository leases = mock(LeaseRepository.class);
        LeaseAccessPolicy access = mock(LeaseAccessPolicy.class);
        when(access.callerIsRenter()).thenReturn(false);
        when(access.visiblePropertyIds()).thenReturn(null);
        when(leases.accountsQueue(any(), any(), any(), anyBoolean(), any(), any())).thenReturn(Page.empty());
        LeaseService service = new LeaseService(leases, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, access);

        TenantContextHolder.setTenantId(mine);
        service.accountsQueue(null, null, PageRequest.of(0, 25));
        verify(leases).accountsQueue(eq(mine), isNull(), isNull(), eq(false), any(), any());
    }
}

package com.datagami.rentaxis.core.service.cutover;

import com.datagami.rentaxis.domain.entity.Renter;
import com.datagami.rentaxis.domain.repository.RenterRepository;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * PR #369 R1 P2-2, ruling 10 Dec 2026: a cut-over attaches a contract to an existing
 * renter when exactly one renter of the organisation holds the email — the portfolio
 * import's rule since #524. A different name is a warning (the renter is used, not
 * renamed); a shared email is a row error, never a guess.
 */
class CutoverRenterMatcherTest {

    private final UUID tenant = UUID.randomUUID();
    private final RenterRepository renters = mock(RenterRepository.class);
    private final CutoverRenterMatcher matcher = new CutoverRenterMatcher(renters);

    private Renter renter(String name) {
        Renter r = new Renter();
        r.setId(UUID.randomUUID());
        r.setNameEn(name);
        r.setEmail("accounts@group.ae");
        return r;
    }

    private void held(Renter... rs) {
        when(renters.findByTenantIdAndEmailNormalised(eq(tenant), any())).thenReturn(List.of(rs));
    }

    @Test
    void oneRenterNamedAlikeIsMatched() {
        Renter r = renter("Gulf Trading LLC");
        held(r);
        CutoverRenterMatcher.Match m = matcher.match(tenant, "  Accounts@Group.AE ", "gulf  trading llc");
        assertThat(m.reusable()).isTrue();
        assertThat(m.renterId()).isEqualTo(r.getId());
        assertThat(m.warning()).isNull();
    }

    @Test
    void aSharedEmailIsRefusedNamingEveryone() {
        held(renter("Gulf Trading LLC"), renter("Gulf Logistics LLC"));
        CutoverRenterMatcher.Match m = matcher.match(tenant, "accounts@group.ae", "Gulf Trading LLC");
        assertThat(m.reusable()).isFalse();
        assertThat(m.problem()).contains("2 renters").contains("Gulf Logistics LLC");
    }

    @Test
    void aDifferentNameIsUsedWithAWarning() {
        Renter r = renter("Gulf Trading LLC");
        held(r);
        CutoverRenterMatcher.Match m = matcher.match(tenant, "accounts@group.ae", "Ahmed Al Mansoori");
        assertThat(m.reusable()).isTrue();
        assertThat(m.renterId()).isEqualTo(r.getId());
        assertThat(m.warning()).contains("Gulf Trading LLC").contains("Ahmed Al Mansoori").contains("not changed");
    }

    @Test
    void anUnnamedReferenceIsMatchedByEmail() {
        Renter r = renter("Gulf Trading LLC");
        held(r);
        CutoverRenterMatcher.Match m = matcher.match(tenant, "accounts@group.ae", "");
        assertThat(m.reusable()).isTrue();
        assertThat(m.renterId()).isEqualTo(r.getId());
    }

    @Test
    void noRenterIsNoMatch() {
        held();
        assertThat(matcher.match(tenant, "new@renter.ae", "New Renter")).isNull();
    }
}

package com.datagami.rentaxis.core.service.aiformat;

import com.datagami.rentaxis.api.dto.ImportErrorDTO;
import com.datagami.rentaxis.core.service.PortfolioImportService;
import com.datagami.rentaxis.core.service.PortfolioTemplateService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.testsupport.AbstractPostgresIT;
import com.datagami.rentaxis.testsupport.TestIdentities;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The point of the formatter, checked against the real thing: what it writes for the
 * synthetic client-style rent roll passes the portfolio import's own
 * {@link PortfolioImportService#validateAll} — not a mock — in a fresh organisation.
 * The model is faked (its canned plan); everything after it is production code.
 */
@SpringBootTest
class AiFormatOutputValidatesIT extends AbstractPostgresIT {

    @Autowired PortfolioTemplateService templates;
    @Autowired PortfolioImportService importService;
    /** The Spring bean, for its transactional, tenant-scoped {@code validate}. */
    @Autowired AiImportFormatService beanService;
    @Autowired LandlordOrgRepository orgRepo;

    @AfterEach
    void clear() {
        TenantContextHolder.clear();
    }

    @Test
    void theFormattedSyntheticRentRollPassesTheRealImportValidation() throws Exception {
        var formatter = new AiImportFormatService(templates,
                new AiImportFormatServiceTest.FakeClient(ClientStyleFixture.plan()), importService);
        byte[] workbook = formatter.format(ClientStyleFixture.workbook(), "Rent Roll.xlsx").workbook();

        UUID org = TestIdentities.org(orgRepo);
        TenantContextHolder.setTenantId(org);
        PortfolioImportService.ValidationOutcome outcome = beanService.validate(workbook);

        assertThat(outcome.errors())
                .as(outcome.errors().stream().map(ImportErrorDTO::toString).collect(Collectors.joining("\n")))
                .isEmpty();
    }
}

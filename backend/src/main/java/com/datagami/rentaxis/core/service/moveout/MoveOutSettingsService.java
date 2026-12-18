package com.datagami.rentaxis.core.service.moveout;

import com.datagami.rentaxis.api.dto.moveout.MoveOutSettingsDTO;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.MoveOutSettings;
import com.datagami.rentaxis.domain.repository.MoveOutSettingsRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * The organisation's move-out rules (changeset 234). An organisation with no row reads
 * the SOP's defaults; the first save creates its row. Editing is the organisation
 * admin's (the controller's role gate); every read and write is the caller's own
 * organisation's.
 */
@Service
public class MoveOutSettingsService {

    private final MoveOutSettingsRepository repo;

    public MoveOutSettingsService(MoveOutSettingsRepository repo) {
        this.repo = repo;
    }

    /** The rules in force for the caller's organisation: its row, else the defaults. */
    @Transactional(readOnly = true)
    public MoveOutSettings current() {
        UUID tenantId = TenantContextHolder.getTenantId();
        if (tenantId == null) return new MoveOutSettings();
        return repo.findByTenantId(tenantId).orElseGet(MoveOutSettings::new);
    }

    @Transactional(readOnly = true)
    public MoveOutSettingsDTO get() {
        return view(current());
    }

    @Transactional
    public MoveOutSettingsDTO update(MoveOutSettingsDTO body) {
        UUID tenantId = TenantContextHolder.getTenantId();
        if (tenantId == null) throw new IllegalStateException("No organisation in context");
        if (body == null) throw new BusinessRuleViolationException("Nothing to save");
        MoveOutSettings s = repo.findByTenantId(tenantId).orElseGet(() -> {
            MoveOutSettings fresh = new MoveOutSettings();
            fresh.setTenantId(tenantId);
            return fresh;
        });
        if (body.noticeThresholdDays() != null) {
            s.setNoticeThresholdDays(range(body.noticeThresholdDays(), 0, 365, "noticeThresholdDays"));
        }
        if (body.shortNoticePenaltyDays() != null) {
            s.setShortNoticePenaltyDays(range(body.shortNoticePenaltyDays(), 0, 365, "shortNoticePenaltyDays"));
        }
        if (body.optionAMonths() != null) s.setOptionAMonths(range(body.optionAMonths(), 0, 24, "optionAMonths"));
        if (body.optionBMonths() != null) s.setOptionBMonths(range(body.optionBMonths(), 0, 24, "optionBMonths"));
        if (body.chequePulloutFee() != null) {
            if (body.chequePulloutFee().signum() < 0) {
                throw new BusinessRuleViolationException("The cheque pull-out fee cannot be negative.",
                        "moveOutSettings.outOfRange", Map.of("field", "chequePulloutFee"));
            }
            s.setChequePulloutFee(body.chequePulloutFee().setScale(2, RoundingMode.HALF_UP));
        }
        if (body.requireClearanceDocuments() != null) s.setRequireClearanceDocuments(body.requireClearanceDocuments());
        s.setUpdatedAt(Instant.now());
        return view(repo.save(s));
    }

    private static int range(int value, int min, int max, String field) {
        if (value < min || value > max) {
            throw new BusinessRuleViolationException(field + " must be between " + min + " and " + max + ".",
                    "moveOutSettings.outOfRange", Map.of("field", field, "min", min, "max", max));
        }
        return value;
    }

    static MoveOutSettingsDTO view(MoveOutSettings s) {
        BigDecimal fee = s.getChequePulloutFee() == null ? BigDecimal.ZERO : s.getChequePulloutFee();
        return new MoveOutSettingsDTO(s.getNoticeThresholdDays(), s.getShortNoticePenaltyDays(),
                s.getOptionAMonths(), s.getOptionBMonths(), fee.setScale(2, RoundingMode.HALF_UP),
                s.isRequireClearanceDocuments());
    }
}

package com.datagami.rentaxis.api.exception;

import com.datagami.rentaxis.api.dto.PortfolioDeleteCheckDTO;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

/**
 * 409: a property or building cannot be hard-deleted because accounting or history
 * hangs off it ({@code property.deleteBlocked} / {@code building.deleteBlocked}).
 * Nothing was written. The body names each blocker with its count and reason and
 * offers Archive instead ({@code archiveAvailable}).
 */
public class DeleteBlockedException extends ResponseStatusException {

    private final String code;
    private final List<PortfolioDeleteCheckDTO.Blocker> blockers;

    public DeleteBlockedException(String code, String message, List<PortfolioDeleteCheckDTO.Blocker> blockers) {
        super(HttpStatus.CONFLICT, message);
        this.code = code;
        this.blockers = List.copyOf(blockers);
    }

    public String getCode() {
        return code;
    }

    public List<PortfolioDeleteCheckDTO.Blocker> getBlockers() {
        return blockers;
    }
}

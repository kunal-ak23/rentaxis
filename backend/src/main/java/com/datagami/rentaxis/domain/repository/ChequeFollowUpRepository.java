package com.datagami.rentaxis.domain.repository;

import com.datagami.rentaxis.domain.entity.ChequeFollowUp;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.UUID;

public interface ChequeFollowUpRepository extends JpaRepository<ChequeFollowUp, UUID> {

    /** A cheque's follow-up history, latest first. Read inside a transaction (the tenant filter is on). */
    List<ChequeFollowUp> findByChequeIdOrderBySetAtDescIdDesc(UUID chequeId);
}

package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.api.dto.LeaseDocumentDTO;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.core.email.EmailEventType;
import com.datagami.rentaxis.core.email.event.EmailEvent;
import com.datagami.rentaxis.core.email.event.payload.LeasePayload;
import com.datagami.rentaxis.core.service.lease.LeaseVat;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.core.util.AmountInWordsUtil;
import com.datagami.rentaxis.domain.entity.*;
import com.datagami.rentaxis.domain.entity.enums.ChargeBehaviour;
import com.datagami.rentaxis.domain.entity.enums.ChequeStatus;
import com.datagami.rentaxis.domain.entity.enums.DocumentType;
import com.datagami.rentaxis.domain.entity.enums.LeaseStatus;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.LeaseLineRepository;
import com.datagami.rentaxis.domain.repository.LeaseDocumentRepository;
import com.datagami.rentaxis.domain.repository.LeaseRepository;
import com.datagami.rentaxis.domain.repository.ChequeRepository;
import com.azure.storage.blob.BlobClient;
import com.azure.storage.blob.BlobContainerClient;
import com.azure.storage.blob.BlobServiceClient;
import com.azure.storage.blob.BlobServiceClientBuilder;
import com.openhtmltopdf.pdfboxout.PdfRendererBuilder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.util.HtmlUtils;

import java.io.*;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Service
@Slf4j
public class ContractGenerationService {

    /**
     * One rate, shared with the cheque grid and the posting journal. The literal
     * used to live here as well as in {@code LeaseVat}, and a contract printing a
     * different VAT figure from the cheques collecting it is the kind of
     * disagreement nobody notices until a renter adds the cheques up.
     */
    private static final BigDecimal VAT_RATE = LeaseVat.RATE;
    private static final DateTimeFormatter DATE_FORMAT = DateTimeFormatter.ofPattern("dd MMM yyyy", Locale.ENGLISH);

    private final LeaseRepository leaseRepository;
    private final com.datagami.rentaxis.core.security.LeaseAccessPolicy leaseAccessPolicy;
    private final LeaseDocumentRepository leaseDocumentRepository;
    private final LandlordOrgRepository landlordOrgRepository;
    private final ChequeRepository chequeRepository;
    private final LeaseLineRepository leaseLineRepository;
    private final ApplicationEventPublisher events;

    @Value("${rentaxis.contracts.storage-path:./data/contracts}")
    private String storagePath;

    @Value("${AZURE_STORAGE_CONNECTION_STRING:}")
    private String azureConnectionString;

    @Value("${AZURE_STORAGE_CONTAINER_PREFIX:tenant-}")
    private String containerPrefix;

    public ContractGenerationService(LeaseRepository leaseRepository,
            com.datagami.rentaxis.core.security.LeaseAccessPolicy leaseAccessPolicy,
                                     LeaseDocumentRepository leaseDocumentRepository,
                                     LandlordOrgRepository landlordOrgRepository,
                                     ChequeRepository chequeRepository,
                                     LeaseLineRepository leaseLineRepository,
                                     ApplicationEventPublisher events) {
        this.leaseRepository = leaseRepository;
        this.leaseAccessPolicy = leaseAccessPolicy;
        this.leaseDocumentRepository = leaseDocumentRepository;
        this.landlordOrgRepository = landlordOrgRepository;
        this.chequeRepository = chequeRepository;
        this.leaseLineRepository = leaseLineRepository;
        this.events = events;
    }

    private boolean useAzureStorage() {
        return azureConnectionString != null && !azureConnectionString.isBlank();
    }

    @Transactional
    public LeaseDocumentDTO generateContract(UUID leaseId) {
        Lease lease = leaseRepository.findById(leaseId)
                .orElseThrow(() -> new NotFoundException("Lease not found"));
        UUID tenantId = TenantContextHolder.getTenantId();
        if (tenantId != null && !tenantId.equals(lease.getTenantId())) {
            throw new NotFoundException("Lease not found");
        }

        if (lease.getStatus() != LeaseStatus.DRAFT && lease.getStatus() != LeaseStatus.PENDING_SIGNATURE) {
            throw new BusinessRuleViolationException("Contract can only be generated for DRAFT or PENDING_SIGNATURE leases");
        }

        // Generating a contract does not create a payment plan. Section 4 renders
        // whatever schedule rows already exist — none, for a lease drafted under
        // the line model — until Task 11 points it at the cheque grid.

        // A rejected contract returns the lease to DRAFT but its document row
        // still exists. Replace documents based on what is actually persisted,
        // not on status, so reject -> regenerate cannot accumulate stale PDFs.
        List<LeaseDocument> oldDocs = leaseDocumentRepository.findByLeaseId(leaseId);
        List<String> oldDocumentUrls = oldDocs.stream()
                .map(LeaseDocument::getDocumentUrl)
                .toList();
        if (!oldDocs.isEmpty()) {
            leaseDocumentRepository.deleteAll(oldDocs);
            log.info("Removed {} old document rows for lease {} before regeneration",
                    oldDocs.size(), leaseId);
        }

        // Assign contract number + agreement date if not set. Flush eagerly so a
        // concurrent generation against the same tenant surfaces the unique-index
        // conflict here (where we can translate it to a friendly error) rather
        // than at transaction commit (after the PDF was already generated).
        assignContractNumberIfNull(lease);
        if (lease.getAgreementDate() == null) {
            // Owner ruling 2026-09-29: the agreement date is the contract date unless set.
            lease.setAgreementDate(lease.getContractDate() != null ? lease.getContractDate() : LocalDate.now());
        }
        try {
            leaseRepository.saveAndFlush(lease);
        } catch (DataIntegrityViolationException ex) {
            throw new BusinessRuleViolationException(
                    "Another contract was generated at the same moment. Please try again.");
        }

        String contractNumberDisplay = String.valueOf(lease.getContractNumber());
        String html = renderContractHtml(lease, contractNumberDisplay);

        // Generate PDF to byte array
        String fileNameStem = "RA-" + contractNumberDisplay;
        String fileName = fileNameStem + "-" + System.currentTimeMillis() + ".pdf";
        byte[] pdfBytes = renderPdf(html);

        // Store PDF
        String documentUrl;
        if (useAzureStorage()) {
            documentUrl = uploadToAzure(lease.getTenantId(), fileName, pdfBytes);
        } else {
            documentUrl = saveToLocalDisk(fileName, pdfBytes);
        }
        boolean replacementCleanupScheduled = scheduleReplacementCleanup(
                lease.getTenantId(), oldDocumentUrls, documentUrl);

        // Save document record
        LeaseDocument doc = new LeaseDocument();
        doc.setLease(lease);
        doc.setDocumentUrl(documentUrl);
        doc.setType(DocumentType.CONTRACT);
        LeaseDocument savedDoc = leaseDocumentRepository.save(doc);
        // Changeset 219: each additional bay's separate parking contract, beside it.
        storeParkingContracts(lease, contractNumberDisplay, true);

        // Transition lease to PENDING_SIGNATURE. A new contract document is a new
        // thing to agree to, so any earlier acceptance was of a different document
        // and is cleared (#79) — otherwise the renter would be shown "accepted" for
        // a contract they have never seen, and could no longer reject it.
        if (lease.getStatus() != LeaseStatus.PENDING_SIGNATURE || lease.getRenterAcceptedAt() != null) {
            lease.setStatus(LeaseStatus.PENDING_SIGNATURE);
            lease.setRenterAcceptedAt(null);
            leaseRepository.save(lease);
        }

        log.info("Contract generated for lease {} at {}", leaseId, documentUrl);

        LeasePayload leasePayload = buildLeasePayload(lease, documentUrl);
        events.publishEvent(new EmailEvent(this,
                EmailEventType.LEASE_CONTRACT_GENERATED,
                lease.getTenantId(),
                leasePayload,
                "LEASE_CONTRACT_GENERATED:" + leaseId + ":" + System.currentTimeMillis()));

        events.publishEvent(new EmailEvent(this,
                EmailEventType.LEASE_SIGNATURE_REQUESTED,
                lease.getTenantId(),
                leasePayload,
                "LEASE_SIGNATURE_REQUESTED:" + leaseId + ":" + System.currentTimeMillis()));

        if (!replacementCleanupScheduled) {
            // Defensive fallback for a direct call outside Spring's
            // transactional proxy (principally narrow unit tests).
            cleanupTenantDocuments(lease.getTenantId(), oldDocumentUrls);
        }

        return mapToDTO(savedDoc);
    }

    private boolean scheduleReplacementCleanup(
            UUID tenantId,
            List<String> oldDocumentUrls,
            String newDocumentUrl) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            return false;
        }

        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                cleanupTenantDocuments(tenantId, oldDocumentUrls);
            }

            @Override
            public void afterCompletion(int status) {
                if (status == TransactionSynchronization.STATUS_ROLLED_BACK) {
                    deleteStoredFile(tenantId, newDocumentUrl);
                }
            }
        });
        return true;
    }

    /**
     * Saves the contract as it stands now as the lease's CONTRACT document, when the
     * lease is signed (posted) and has none (27 Nov, owner: "save a contract at the
     * time of signing as contract can change in future"). From then on every read
     * serves these bytes ({@link #currentContractPdf}), never a fresh render. No status
     * change and no email: the lease is already signed. Empty when the lease is not
     * posted or already has a contract document.
     */
    Optional<LeaseDocument> saveSignedSnapshot(Lease lease, List<LeaseDocument> docs) {
        if (lease.getPostedAt() == null || docs.stream().anyMatch(d -> d.getType() == DocumentType.CONTRACT)) {
            return Optional.empty();
        }
        String number = lease.getContractNumber() != null ? String.valueOf(lease.getContractNumber()) : "—";
        byte[] pdfBytes = renderPdf(renderContractHtml(lease, number, false));
        String fileName = "RA-" + (lease.getContractNumber() != null ? number : lease.getId())
                + "-signed-" + System.currentTimeMillis() + ".pdf";
        String documentUrl = useAzureStorage()
                ? uploadToAzure(lease.getTenantId(), fileName, pdfBytes)
                : saveToLocalDisk(fileName, pdfBytes);
        LeaseDocument doc = new LeaseDocument();
        doc.setLease(lease);
        doc.setDocumentUrl(documentUrl);
        doc.setType(DocumentType.CONTRACT);
        LeaseDocument saved = leaseDocumentRepository.saveAndFlush(doc);
        if (docs.stream().noneMatch(d -> d.getType() == DocumentType.PARKING_CONTRACT)) {
            storeParkingContracts(lease, number, false);
        }
        log.info("Signed contract saved for lease {} at {}", lease.getId(), documentUrl);
        return Optional.of(saved);
    }

    /** The manual "Save signed contract" for a posted lease with no saved PDF (one posted before 27 Nov). */
    @Transactional
    public LeaseDocumentDTO saveSignedContract(UUID leaseId) {
        // Locked like createExecutedCopy: the posting-time snapshot and this button
        // must not both find no CONTRACT and both save one.
        Lease lease = leaseRepository.findByIdForUpdate(leaseId)
                .orElseThrow(() -> new NotFoundException("Lease not found"));
        UUID tenantId = TenantContextHolder.getTenantId();
        if (tenantId != null && !tenantId.equals(lease.getTenantId())) {
            throw new NotFoundException("Lease not found");
        }
        if (lease.getPostedAt() == null) {
            throw new BusinessRuleViolationException(
                    "Only a signed (posted) contract can be saved. Before signing, use Generate Contract.");
        }
        List<LeaseDocument> docs = leaseDocumentRepository.findByLeaseId(leaseId);
        Optional<LeaseDocument> existing = docs.stream().filter(d -> d.getType() == DocumentType.CONTRACT)
                .max(Comparator.comparing(LeaseDocument::getCreatedAt));
        return existing.or(() -> saveSignedSnapshot(lease, docs)).map(this::mapToDTO).orElseThrow();
    }

    /** What {@link #renumberUnnumberedSnapshot} did for one lease. */
    public enum SnapshotRenumber {
        /** The signed copy (and its executed copy, if any) now carry the contract number. */
        RENUMBERED,
        /** Nothing to do: no signed copy saved without a number. */
        NOT_NEEDED,
        /** Left exactly as it is: a re-render would differ in more than the number (see the log). */
        KEPT
    }

    /** The file name {@link #saveSignedSnapshot} gave a signed copy saved while the lease had no number. */
    static boolean savedWithoutNumber(LeaseDocument doc, Lease lease) {
        return doc.getType() == DocumentType.CONTRACT && doc.getDocumentUrl() != null
                && doc.getDocumentUrl().contains("RA-" + lease.getId() + "-signed-");
    }

    /** The file name {@link #createExecutedCopy} gave an executed copy of a lease with no number. */
    static boolean executedWithoutNumber(LeaseDocument doc) {
        return doc.getType() == DocumentType.EXECUTED_COPY && doc.getDocumentUrl() != null
                && doc.getDocumentUrl().contains("RA-x-executed-");
    }

    private static final Pattern PRINTED_AT =
            Pattern.compile("Print Date\\s*&\\s*Time\\s*:\\s*(\\d{2} [A-Z][a-z]{2} \\d{4})\\s+(\\d{2}:\\d{2} [AP]M)");

    /**
     * Signed copies saved at posting before posting numbered the contract (27 Nov to
     * 1 Dec) print "—" as the contract number. The signed copy is the frozen record,
     * so it is re-rendered only when that is provably the same document with the
     * number filled in: today's render with "—" (and the original print time) must
     * extract to exactly the text of the stored copy. If the lease, its cheques or
     * the template changed since, the copy is KEPT as it is and logged.
     *
     * <p>Only a copy recognisably saved without a number (file name
     * {@code RA-<lease id>-signed-}) and only when it is the lease's sole CONTRACT
     * document; a copy that carries a number is never touched. An executed copy
     * stamped from it ({@code RA-x-executed-}) is stamped again, by the same rule as
     * at posting, from the renumbered copy, so the two keep agreeing; if that cannot
     * be done (no stamp now) neither document changes. Both rows keep their id and
     * creation time (the renter window after an assignment reads them) and point at
     * the new files; the old files are deleted after commit.</p>
     */
    @Transactional
    public SnapshotRenumber renumberUnnumberedSnapshot(UUID leaseId) {
        Lease lease = leaseRepository.findByIdForUpdate(leaseId)
                .orElseThrow(() -> new NotFoundException("Lease not found"));
        UUID tenantId = TenantContextHolder.getTenantId();
        if (tenantId != null && !tenantId.equals(lease.getTenantId())) {
            throw new NotFoundException("Lease not found");
        }
        if (lease.getPostedAt() == null) {
            return SnapshotRenumber.NOT_NEEDED;
        }
        List<LeaseDocument> docs = leaseDocumentRepository.findByLeaseId(leaseId);
        List<LeaseDocument> signed = docs.stream().filter(d -> d.getType() == DocumentType.CONTRACT).toList();
        Optional<LeaseDocument> target = signed.stream().filter(d -> savedWithoutNumber(d, lease)).findFirst();
        if (target.isEmpty()) {
            return SnapshotRenumber.NOT_NEEDED;
        }
        if (signed.size() != 1) {
            log.warn("Signed contract of lease {} saved without a number kept: the lease has {} contract documents",
                    leaseId, signed.size());
            return SnapshotRenumber.KEPT;
        }
        Optional<LeaseDocument> executed = docs.stream()
                .filter(d -> d.getType() == DocumentType.EXECUTED_COPY).findFirst();
        if (executed.isPresent() && !executedWithoutNumber(executed.get())) {
            log.warn("Signed contract of lease {} saved without a number kept: its executed copy has a number", leaseId);
            return SnapshotRenumber.KEPT;
        }
        assignContractNumberIfNull(lease);
        String number = String.valueOf(lease.getContractNumber());

        String storedText;
        try {
            storedText = pdfText(readStoredBytes(target.get()));
        } catch (RuntimeException e) {
            log.warn("Signed contract of lease {} saved without a number kept: it could not be read", leaseId);
            return SnapshotRenumber.KEPT;
        }
        Matcher printed = PRINTED_AT.matcher(storedText);
        if (!printed.find()) {
            log.warn("Signed contract of lease {} saved without a number kept: no print time found in it", leaseId);
            return SnapshotRenumber.KEPT;
        }
        String printDateTime = printed.group(1) + "   " + printed.group(2);
        String asSigned = pdfText(renderPdf(renderContractHtml(lease, "—", false, printDateTime)));
        if (!normaliseText(asSigned).equals(normaliseText(storedText))) {
            log.warn("Signed contract of lease {} saved without a number kept: the contract changed since it was"
                    + " signed, so a re-render would differ in more than the number", leaseId);
            return SnapshotRenumber.KEPT;
        }
        byte[] renumbered = renderPdf(renderContractHtml(lease, number, false, printDateTime));
        byte[] restamped = null;
        if (executed.isPresent()) {
            Optional<byte[]> stamped = stampPrints(lease) ? stampedCopy(lease, renumbered) : Optional.empty();
            if (stamped.isEmpty()) {
                log.warn("Signed contract of lease {} saved without a number kept: its executed copy could not be"
                        + " stamped again (no stamp or stamp area now)", leaseId);
                return SnapshotRenumber.KEPT;
            }
            restamped = stamped.get();
        }

        long now = System.currentTimeMillis();
        replaceStoredFile(lease, target.get(), "RA-" + number + "-signed-" + now + ".pdf", renumbered);
        if (restamped != null) {
            replaceStoredFile(lease, executed.get(), "RA-" + number + "-executed-" + now + ".pdf", restamped);
        }
        log.info("Signed contract of lease {} re-rendered with its contract number {}{}", leaseId, number,
                restamped != null ? " (executed copy stamped again)" : "");
        return SnapshotRenumber.RENUMBERED;
    }

    /** Points {@code doc} at a new file; the old file goes after commit, the new one on rollback. */
    private void replaceStoredFile(Lease lease, LeaseDocument doc, String fileName, byte[] bytes) {
        String url = useAzureStorage()
                ? uploadToAzure(lease.getTenantId(), fileName, bytes)
                : saveToLocalDisk(fileName, bytes);
        String oldUrl = doc.getDocumentUrl();
        if (!scheduleReplacementCleanup(lease.getTenantId(), List.of(oldUrl), url)) {
            throw new IllegalStateException("A stored contract is replaced only inside a transaction");
        }
        doc.setDocumentUrl(url);
        leaseDocumentRepository.saveAndFlush(doc);
    }

    static String pdfText(byte[] pdf) {
        try (org.apache.pdfbox.pdmodel.PDDocument doc = org.apache.pdfbox.Loader.loadPDF(pdf)) {
            return new org.apache.pdfbox.text.PDFTextStripper().getText(doc);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String normaliseText(String text) {
        return text.replaceAll("\\s+", " ").trim();
    }

    /** The organisation's stamp on {@code signedBytes}, marked with the posting date; empty when there is none. */
    private Optional<byte[]> stampedCopy(Lease lease, byte[] signedBytes) {
        LandlordOrg org = landlordOrgRepository.findById(lease.getTenantId()).orElse(null);
        Optional<OrgBrandImages.Image> stamp = org == null ? Optional.empty()
                : OrgBrandImages.load(blobStorageService, lease.getTenantId(), org.getStampImageUrl());
        if (stamp.isEmpty()) {
            return Optional.empty();
        }
        return ExecutedCopyStamper.stamp(signedBytes, stamp.get().bytes(), executedCopyMark(lease));
    }

    private String executedCopyMark(Lease lease) {
        LocalDate on = lease.getPostedAt() != null
                ? lease.getPostedAt().atZone(java.time.ZoneId.systemDefault()).toLocalDate() : LocalDate.now();
        return "Executed copy \u00B7 " + formatDate(on);
    }

    /**
     * The executed copy (Kunal, 2026-09-28, "Executed copy at posting"): once a
     * contract is signed and posted, the organisation's digital stamp is added by
     * issuing a NEW document — the signed CONTRACT PDF is never touched.
     *
     * <p>Made only when there is something to add and something to copy: the
     * organisation has a stamp that loads from our own storage, the lease is in a
     * signed state ({@link #stampPrints}), and it has a stored signed contract
     * (a lease signed without a generated contract, such as a renewal or an
     * imported lease, first has its contract saved as it stands at posting,
     * unstamped, by {@link #saveSignedSnapshot}; 27 Nov). Idempotent: an existing copy is returned as it is
     * (and changeset 158 makes a second row impossible). Tenant-scoped like every
     * other read here.</p>
     *
     * @return the executed copy, or empty when none is due
     */
    @Transactional
    public Optional<LeaseDocumentDTO> createExecutedCopy(UUID leaseId) {
        Lease lease = leaseRepository.findByIdForUpdate(leaseId)
                .orElseThrow(() -> new NotFoundException("Lease not found"));
        UUID tenantId = TenantContextHolder.getTenantId();
        if (tenantId != null && !tenantId.equals(lease.getTenantId())) {
            throw new NotFoundException("Lease not found");
        }
        List<LeaseDocument> docs = leaseDocumentRepository.findByLeaseId(leaseId);
        Optional<LeaseDocument> existing = docs.stream()
                .filter(d -> d.getType() == DocumentType.EXECUTED_COPY).findFirst();
        if (existing.isPresent()) {
            clearSweepAttempts(leaseId);
            return existing.map(this::mapToDTO);
        }
        Optional<LeaseDocument> signed = docs.stream()
                .filter(d -> d.getType() == DocumentType.CONTRACT)
                .max(Comparator.comparing(LeaseDocument::getCreatedAt));
        if (signed.isEmpty()) {
            // 27 Nov (owner): a contract signed without a generated PDF is frozen
            // now, at posting, so later changes to the lease or the template never
            // change what was signed.
            signed = saveSignedSnapshot(lease, docs);
        }
        if (!stampPrints(lease) || signed.isEmpty()) {
            return Optional.empty();
        }
        LandlordOrg org = landlordOrgRepository.findById(lease.getTenantId()).orElse(null);
        Optional<OrgBrandImages.Image> stamp = org == null ? Optional.empty()
                : OrgBrandImages.load(blobStorageService, lease.getTenantId(), org.getStampImageUrl());
        if (stamp.isEmpty()) {
            return Optional.empty();
        }
        // R3-I1: the signed PDF itself, plus the stamp — never a fresh render of
        // today's lease data (which may have drifted since signing).
        byte[] signedBytes;
        try {
            signedBytes = readStoredBytes(signed.get());
        } catch (RuntimeException e) {
            log.warn("Executed copy not issued for lease {}: the signed contract could not be read", leaseId);
            return Optional.empty();
        }
        Optional<byte[]> stamped = ExecutedCopyStamper.stamp(signedBytes, stamp.get().bytes(),
                executedCopyMark(lease));
        if (stamped.isEmpty()) {
            log.warn("Executed copy not issued for lease {}: no stamp area found in the signed contract", leaseId);
            return Optional.empty();
        }
        byte[] pdf = stamped.get();
        String number = lease.getContractNumber() != null ? String.valueOf(lease.getContractNumber()) : "x";
        String fileName = "RA-" + number + "-executed-" + System.currentTimeMillis() + ".pdf";
        String url = useAzureStorage()
                ? uploadToAzure(lease.getTenantId(), fileName, pdf)
                : saveToLocalDisk(fileName, pdf);
        // A rollback (e.g. a concurrent copy won the unique index) removes the file.
        scheduleReplacementCleanup(lease.getTenantId(), List.of(), url);
        LeaseDocument doc = new LeaseDocument();
        doc.setLease(lease);
        doc.setDocumentUrl(url);
        doc.setType(DocumentType.EXECUTED_COPY);
        LeaseDocument saved = leaseDocumentRepository.saveAndFlush(doc);
        log.info("Executed copy issued for lease {}", leaseId);
        clearSweepAttempts(leaseId);
        return Optional.of(mapToDTO(saved));
    }

    /**
     * Stores a PDF the lease issues (a NOC) where the contracts are stored and records it
     * as one of the lease's documents. Joins the caller's transaction: a rollback removes
     * the stored file, so a refused approval never leaves a certificate behind.
     */
    @Transactional
    public LeaseDocument storeLeaseDocument(Lease lease, DocumentType type, String fileName, byte[] pdf) {
        String stored = fileName.replaceAll("[^A-Za-z0-9._-]", "-");
        String name = stored.endsWith(".pdf") ? stored.substring(0, stored.length() - 4) : stored;
        String unique = name + "-" + System.currentTimeMillis() + ".pdf";
        String url = useAzureStorage()
                ? uploadToAzure(lease.getTenantId(), unique, pdf)
                : saveToLocalDisk(unique, pdf);
        scheduleReplacementCleanup(lease.getTenantId(), List.of(), url);
        LeaseDocument doc = new LeaseDocument();
        doc.setLease(lease);
        doc.setDocumentUrl(url);
        doc.setType(type);
        return leaseDocumentRepository.saveAndFlush(doc);
    }

    /**
     * A revoked NOC's certificate: retyped {@code NOC_REVOKED}, so the renter's documents
     * list and download no longer serve it while the landlord keeps it on file.
     */
    @Transactional
    public void markNocRevoked(UUID documentId, UUID leaseId) {
        leaseDocumentRepository.findById(documentId)
                .filter(d -> d.getLease() != null && leaseId.equals(d.getLease().getId()))
                .filter(d -> d.getType() == DocumentType.NOC)
                .ifPresent(d -> {
                    d.setType(DocumentType.NOC_REVOKED);
                    leaseDocumentRepository.save(d);
                });
    }

    private org.springframework.jdbc.core.JdbcTemplate jdbc;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setJdbcTemplate(org.springframework.jdbc.core.JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * The lease has its executed copy — whichever path made it (posting, the
     * manual action, the nightly sweep) — so its failed-sweep record goes: a
     * lease the sweep gave up on and an admin then fixed by hand is no longer
     * "permanently skipped". Keyed by the lease just tenant-checked above.
     */
    private void clearSweepAttempts(UUID leaseId) {
        if (jdbc != null) {
            jdbc.update("DELETE FROM executed_copy_sweep_attempts WHERE lease_id = ?", leaseId);
        }
    }

    /**
     * Changeset 219: the separate parking contract of each additional bay the lease
     * rents, in line order ("12-P1", "12-P2"), rendered but not stored. Empty when the
     * lease rents none. {@code withStamp} as for the contract itself.
     */
    List<ParkingContracts.Rendered> renderParkingContracts(Lease lease, String contractNumberDisplay, boolean withStamp) {
        return renderParkingContracts(lease, contractNumberDisplay, withStamp, null);
    }

    /** @param only the bay lines to render, by id; null renders every one */
    private List<ParkingContracts.Rendered> renderParkingContracts(Lease lease, String contractNumberDisplay,
                                                                  boolean withStamp, Set<UUID> only) {
        List<LeaseLine> lines = chargeLines(lease);
        if (ParkingContracts.bayLines(lines).isEmpty()) return List.of();
        LandlordOrg org = landlordOrgRepository.findById(lease.getTenantId())
                .orElseThrow(() -> new NotFoundException("Landlord organization not found for tenant"));
        Map<String, String> letterhead = new HashMap<>();
        letterhead.put("LANDLORD_NAME", escapeUserText(org.getName()));
        letterhead.put("LANDLORD_ADDRESS", escapeUserText(org.getAddress()));
        letterhead.put("LANDLORD_PHONE", escapeUserText(org.getPhone()));
        letterhead.put("LANDLORD_TRN", trnSuffix(org));
        letterhead.put("LANDLORD_LOGO_CELL", landlordLogoCell(lease.getTenantId(), org));
        letterhead.put("LANDLORD_STAMP", (withStamp && stampPrints(lease)
                ? brandImage(lease.getTenantId(), org.getStampImageUrl()) : java.util.Optional.<String>empty())
                .map(src -> "<div style=\"text-align:center;\"><img src=\"" + escapeUserText(src)
                        + "\" alt=\"\" style=\"max-width:110pt; max-height:34pt;\"/></div>")
                .orElse("&#160;"));
        LocalDate agreementDate = lease.getAgreementDate() != null ? lease.getAgreementDate()
                : lease.getContractDate() != null ? lease.getContractDate() : LocalDate.now();
        letterhead.put("AGREEMENT_DATE", formatDate(agreementDate));
        letterhead.put("PRINT_DATETIME", formatPrintDateTime(java.time.LocalDateTime.now()));
        return ParkingContracts.render(this, loadResource("templates/parking-contract-template.html"), lease, lines,
                contractNumberDisplay, letterhead, only);
    }

    /** The parking contracts as PDFs, for the contract pack. */
    List<byte[]> parkingContractPdfs(Lease lease, String contractNumberDisplay) {
        List<byte[]> out = new ArrayList<>();
        for (ParkingContracts.Rendered r : renderParkingContracts(lease, contractNumberDisplay, true)) {
            out.add(renderPdf(r.html()));
        }
        return out;
    }

    /** Renders and stores each parking contract as a PARKING_CONTRACT lease document. */
    private void storeParkingContracts(Lease lease, String contractNumberDisplay, boolean withStamp) {
        storeParkingContracts(lease, contractNumberDisplay, withStamp, null);
    }

    /**
     * PR #533 review M5: an addendum that rents a bay on a contract already signed
     * stores that bay's parking contract beside the others (the contract's own were
     * stored when it was generated). Nothing when the lines rent no bay or the
     * contract has no number yet.
     */
    @Transactional
    public void storeParkingContractsFor(Lease lease, List<LeaseLine> lines) {
        if (lease.getContractNumber() == null) return;
        Set<UUID> ids = new java.util.HashSet<>();
        for (LeaseLine l : lines) if (l.getParkingSpot() != null && l.getId() != null) ids.add(l.getId());
        if (ids.isEmpty()) return;
        storeParkingContracts(lease, String.valueOf(lease.getContractNumber()), true, ids);
    }

    private void storeParkingContracts(Lease lease, String contractNumberDisplay, boolean withStamp, Set<UUID> only) {
        for (ParkingContracts.Rendered r : renderParkingContracts(lease, contractNumberDisplay, withStamp, only)) {
            LeaseDocument doc = storeLeaseDocument(lease, DocumentType.PARKING_CONTRACT, "PC-" + r.number() + ".pdf",
                    renderPdf(r.html()));
            doc.setReference(r.reference());
            leaseDocumentRepository.save(doc);
        }
    }

    @Transactional
    public byte[] previewContract(UUID leaseId) {
        Lease lease = leaseRepository.findById(leaseId)
                .orElseThrow(() -> new NotFoundException("Lease not found"));
        UUID tenantId = TenantContextHolder.getTenantId();
        if (tenantId != null && !tenantId.equals(lease.getTenantId())) {
            throw new NotFoundException("Lease not found");
        }

        // As in generateContract: previewing writes nothing.

        // Use placeholder for contract number when none assigned yet; do not
        // assign / mutate the lease's contract number on the preview path.
        String contractNumberDisplay = lease.getContractNumber() != null
                ? String.valueOf(lease.getContractNumber())
                : "DRAFT";
        String html = renderContractHtml(lease, contractNumberDisplay);
        return renderPdf(html);
    }

    // Package-private for tests: lets us assert on the substituted HTML without rendering PDF.
    String renderContractHtml(Lease lease, String contractNumberDisplay) {
        return renderContractHtml(lease, contractNumberDisplay, stampPrints(lease));
    }

    /** {@code withStamp} false leaves the stamp area empty: the signed snapshot, stamped once later by the executed copy. */
    String renderContractHtml(Lease lease, String contractNumberDisplay, boolean withStamp) {
        return renderContractHtml(lease, contractNumberDisplay, withStamp, null);
    }

    /**
     * {@code printDateTime} is the "Print Date &amp; Time" as printed (null: now) — given only when a
     * stored copy is re-rendered with its number ({@link #renumberUnnumberedSnapshot}), so the
     * re-rendered copy keeps the print time of the one it replaces.
     */
    String renderContractHtml(Lease lease, String contractNumberDisplay, boolean withStamp, String printDateTime) {
        // Load landlord org for this tenant
        LandlordOrg org = landlordOrgRepository.findById(lease.getTenantId())
                .orElseThrow(() -> new NotFoundException("Landlord organization not found for tenant"));

        // The instruments the contract is collected through: the lease's own
        // cheque register, in schedule order.
        List<Cheque> cheques = chequeRepository.findByLease_IdOrderBySeqNoAsc(lease.getId());

        // Load template + terms partials
        String template = loadResource("templates/contract-template.html");
        String termsEn = loadResource("templates/contract-terms-en.html");
        String termsAr = loadResource("templates/contract-terms-ar.html");

        Unit unit = lease.getUnit();
        Property property = unit.getProperty();
        Renter renter = lease.getRenter();

        // Build dynamic sections
        String section3Rows = buildSection3Rows(lease);
        String section3Total = buildSection3Total(lease);
        String section4Rows = buildSection4Rows(lease, cheques, org.getName());

        // Grand total = every line's net, face amounts. Reading the lines rather
        // than rentAmount + depositAmount + lease_charges is not a refactor: fees
        // are lines now, nothing writes lease_charges any more, and the contract
        // was silently omitting every fee while its total came up short.
        BigDecimal grandTotal = BigDecimal.ZERO;
        for (LeaseLine l : chargeLines(lease)) {
            grandTotal = grandTotal.add(nz(l.getNetAmount()));
        }

        // The figure beside the words carries fils, so the words do too.
        String amountInWords = AmountInWordsUtil.toEnglishWordsWithFils(grandTotal, "AED");

        // Agreement date display (defaults to today only at generation time; preview uses what is stored)
        LocalDate agreementDate = lease.getAgreementDate() != null ? lease.getAgreementDate()
                : lease.getContractDate() != null ? lease.getContractDate() : LocalDate.now();

        // Build the row-aligned terms table: the organisation's own addendum
        // clauses when it has edited them (Settings › Contract addendum), else the
        // two built-in partials exactly as before. Then the grace clause, when this
        // contract asks for it.
        ContractAddendumService.ForContract addendum = contractAddendum == null
                ? new ContractAddendumService.ForContract(null,
                        ContractAddendumService.DEFAULT_GRACE_CLAUSE_EN, ContractAddendumService.DEFAULT_GRACE_CLAUSE_AR)
                : contractAddendum.forContract(lease.getTenantId());
        String termsTable;
        int lastClause;
        if (addendum.clauses() != null) {
            termsTable = buildTermsTable(addendum.clauses());
            lastClause = addendum.clauses().size();
        } else {
            termsTable = buildTermsTable(termsEn, termsAr);
            lastClause = lastTermNumber(termsEn, termsAr);
        }
        List<ParkingSpot> bays = attachedBays(lease, unit);
        termsTable = freeParkingClause(termsTable, bays.size());
        if (lease.isGraceClauseInAddendum() && lease.getGraceStartDate() != null && lease.getGraceEndDate() != null) {
            termsTable = appendTermsRow(termsTable, termsRow(lastClause + 1,
                    graceClause(addendum.graceClauseEn(), formatDate(lease.getGraceStartDate()), formatDate(lease.getGraceEndDate())),
                    graceClause(addendum.graceClauseAr(), NUMERIC_DATE.format(lease.getGraceStartDate()),
                            NUMERIC_DATE.format(lease.getGraceEndDate()))));
        }

        // Substitute placeholders in a single pass so user-provided values can't
        // accidentally introduce new {{...}} tokens that the next replace picks up.
        // User-controlled text fields are HTML-escaped (escapeUserText); pre-built
        // HTML fragments (sections, terms table) are passed through raw.
        Map<String, String> values = new HashMap<>();
        values.put("LANDLORD_NAME", escapeUserText(org.getName()));
        values.put("LANDLORD_ADDRESS", escapeUserText(org.getAddress()));
        values.put("LANDLORD_PHONE", escapeUserText(org.getPhone()));
        // Organisation branding, each only when set — otherwise the placeholder is
        // empty and the page is exactly as before. The TRN rides the phone line so
        // the header keeps its height (no 12-cheque contract gains a page).
        values.put("LANDLORD_TRN", trnSuffix(org));
        values.put("LANDLORD_LOGO_CELL", landlordLogoCell(lease.getTenantId(), org));
        values.put("LANDLORD_STAMP", (withStamp
                ? brandImage(lease.getTenantId(), org.getStampImageUrl()) : java.util.Optional.<String>empty())
                .map(src -> "<div style=\"text-align:right;\"><img src=\"" + escapeUserText(src)
                        + "\" alt=\"\" style=\"max-width:110pt; max-height:34pt;\"/></div>")
                .orElse("&#160;"));
        values.put("CONTRACT_NUMBER", escapeUserText(contractNumberDisplay));
        values.put("AGREEMENT_DATE", formatDate(agreementDate));
        values.put("CONTRACT_KIND", contractKind(lease));
        values.put("BUILDING_NAME", escapeUserText(property.getNameEn()));
        values.put("TENANT_NAME", escapeUserText(renter.getNameEn()));
        values.put("TENANT_EMAIL", escapeUserText(renter.getEmail()));
        values.put("TENANT_PHONE", escapeUserText(renter.getPhone()));
        values.put("LEASE_START_DATE", formatDate(lease.getStartDate()));
        values.put("LEASE_END_DATE", formatDate(lease.getEndDate()));
        values.put("FLAT_NUMBER", escapeUserText(unit.getUnitNumber()));
        values.put("SECTION_3_ROWS", section3Rows);
        values.put("SECTION_3_TOTAL", section3Total);
        values.put("SECTION_4_ROWS", section4Rows);
        values.put("AMOUNT_IN_WORDS", escapeUserText(amountInWords));
        values.put("GRAND_TOTAL", formatAmount(grandTotal));
        values.put("PRINT_DATETIME", printDateTime != null ? escapeUserText(printDateTime)
                : formatPrintDateTime(java.time.LocalDateTime.now()));
        values.put("TERMS_TABLE", termsTable);
        values.put("FORM_GRACE_ROW", graceFormRow(lease));
        values.put("SCHEDULE_GRACE_ROW", graceScheduleRow(lease));
        String parking = parkingText(bays);
        // The form is bilingual: the Arabic on its own line under the English, as the
        // mode of payment does (review of #527). Bay numbers and plates stay as typed.
        String parkingAr = "<div style=\"direction:rtl; text-align:left;\">" + parkingTextAr(bays) + "</div>";
        values.put("FORM_PARKING_ROW", parking.isEmpty() ? ""
                : "<tr><td class=\"k\">Parking</td><td class=\"v\" colspan=\"4\">" + parking + parkingAr
                        + "</td><td class=\"ka\">موقف السيارات</td></tr>");
        values.put("SCHEDULE_PARKING_ROW", parking.isEmpty() ? ""
                : "<tr><td class=\"period-lbl\" colspan=\"8\">Parking : " + parking
                        + "<div style=\"direction:rtl; text-align:left;\">موقف السيارات : " + parkingTextAr(bays)
                        + "</div></td></tr>");
        values.putAll(tenancyFormValues(lease, unit, property, cheques));

        return substituteAll(template, values);
    }

    private static final BigDecimal SQFT_TO_SQM = new BigDecimal("0.09290304");

    /**
     * The bilingual tenancy form on page 1 (27 Nov, the client's Ejari-style layout):
     * values RentAxis holds; anything it does not (Emirates ID, licence, plot number)
     * stays a blank line on the page. Rent and deposit come from the lease's own
     * lines (by charge behaviour), so the form agrees with the schedule.
     */
    Map<String, String> tenancyFormValues(Lease lease, Unit unit, Property property, List<Cheque> cheques) {
        Map<String, String> v = new HashMap<>();
        BigDecimal rent = BigDecimal.ZERO;
        BigDecimal deposit = BigDecimal.ZERO;
        for (LeaseLine l : chargeLines(lease)) {
            var behaviour = l.getChargeType() == null ? null : l.getChargeType().getBehaviour();
            if (behaviour == com.datagami.rentaxis.domain.entity.enums.ChargeBehaviour.RENT) rent = rent.add(nz(l.getNetAmount()));
            else if (behaviour == com.datagami.rentaxis.domain.entity.enums.ChargeBehaviour.DEPOSIT) deposit = deposit.add(nz(l.getNetAmount()));
        }
        // Annual rent is the contract's own rent line (not addendum or extension
        // lines), stated per year when its window is not a year (annualRent). Contract
        // value is every rent line over the term, as the client's contracts state it.
        RentRow rentRow = rentRow(lease, chargeLines(lease));
        v.put("FORM_RENT_LABEL", rentRow.labelEn());
        v.put("FORM_RENT_LABEL_AR", rentRow.labelAr());
        v.put("FORM_ANNUAL_RENT", moneyWithWords(rentRow.amount()));
        v.put("FORM_CONTRACT_VALUE", moneyWithWords(rent));
        List<Cheque> standing = cheques == null ? List.of() : printableCheques(lease, cheques);
        // Client, 7 Dec 2026: the deposit states how it is paid, from its own register
        // rows — a deposit taken in cash beside rent paid by cheque read as a cheque.
        // One mode only: a deposit split over several modes is listed in Section 4.
        List<com.datagami.rentaxis.domain.entity.enums.ChequeMode> depositModes = standing.stream()
                .filter(c -> c.getRowKind() == com.datagami.rentaxis.domain.entity.enums.ChequeRowKind.DEPOSIT)
                .map(Cheque::getMode).filter(java.util.Objects::nonNull).distinct().toList();
        String depositText = deposit.signum() == 0 ? "&#160;" : formatAmount(deposit) + " AED";
        if (deposit.signum() != 0 && depositModes.size() == 1) {
            depositText += " (" + modeLabelEn(depositModes.get(0)) + ")"
                    + "<div style=\"direction:rtl; text-align:left;\">" + modeLabelAr(depositModes.get(0)) + "</div>";
        }
        v.put("FORM_DEPOSIT", depositText);
        long chequeCount = standing.stream().filter(ContractGenerationService::isCheque).count();
        List<com.datagami.rentaxis.domain.entity.enums.ChequeMode> others = standing.stream().map(Cheque::getMode)
                .filter(m -> m != null && m != com.datagami.rentaxis.domain.entity.enums.ChequeMode.PDC)
                .distinct().toList();
        String otherModes = others.stream().map(ContractGenerationService::modeLabelEn)
                .collect(java.util.stream.Collectors.joining(", "));
        String otherModesAr = others.stream().map(ContractGenerationService::modeLabelAr)
                .collect(java.util.stream.Collectors.joining("، "));
        String mode = chequeCount == 0 ? "" : chequeCount + (chequeCount == 1 ? " cheque" : " cheques");
        if (!otherModes.isEmpty()) mode = mode.isEmpty() ? otherModes : mode + " + " + otherModes;
        // The form is bilingual, so the mode is stated in Arabic too, on its own line.
        String modeAr = chequeCount == 0 ? "" : chequeCountAr(chequeCount);
        if (!otherModesAr.isEmpty()) modeAr = modeAr.isEmpty() ? otherModesAr : modeAr + " + " + otherModesAr;
        v.put("FORM_PAYMENT_MODE", mode.isEmpty() ? "&#160;"
                : mode + "<div style=\"direction:rtl; text-align:left;\">" + modeAr + "</div>");
        v.put("FORM_USAGE", usageMarks(property, unit));
        v.put("FORM_BUILDING", escapeUserText(unit.getBuilding() != null && unit.getBuilding().getNameEn() != null
                ? unit.getBuilding().getNameEn() : property.getNameEn()));
        v.put("FORM_LOCATION", blankIfNone(property.getAddress()));
        v.put("FORM_MAKANI", blankIfNone(property.getMakaniNumber()));
        v.put("FORM_DEWA", blankIfNone(unit.getDewaPremiseNumber()));
        v.put("FORM_UNIT_TYPE", unitTypeWords(unit.getType()));
        v.put("FORM_AREA_SQM", unit.getSizeSqft() == null ? "&#160;"
                : unit.getSizeSqft().multiply(SQFT_TO_SQM).setScale(2, java.math.RoundingMode.HALF_UP).toPlainString());
        v.put("FORM_LANDLORD_EMAIL", "&#160;");
        return v;
    }

    /** Page 1's rent row: its label in English and Arabic, and its figure. */
    record RentRow(String labelEn, String labelAr, BigDecimal amount) {
    }

    /**
     * Client, 7 Dec 2026: an 82-day cut-off contract said "Annual Rent". A term
     * shorter than a year (under 360 days, the window {@link #annualise} already
     * treats as a year) states the rent it charges over the term, "Total Rent
     * (82 days)": a per-year figure for a term nobody pays a year of was read as
     * the contract's rent. A year, or longer, keeps "Annual Rent", per year, as the
     * DLD form states it; the Contract Value row beside it carries the total.
     */
    static RentRow rentRow(Lease lease, List<LeaseLine> lines) {
        LeaseLine rentLine = LeaseService.contractRentLine(lease, lines);
        long days = rentLine == null && (lease.getStartDate() == null || lease.getEndDate() == null)
                ? 0 : LeaseService.rentWindowDays(lease, rentLine);
        if (days > 0 && days < 360) {
            BigDecimal total = BigDecimal.ZERO;
            if (rentLine != null) {
                total = nz(rentLine.getNetAmount());
            } else {
                for (LeaseLine l : lines) {
                    if (l.getChargeType() != null && l.getChargeType().getBehaviour() == ChargeBehaviour.RENT) {
                        total = total.add(nz(l.getNetAmount()));
                    }
                }
            }
            return new RentRow("Total Rent (" + days + (days == 1 ? " day)" : " days)"),
                    "إجمالي الإيجار (" + daysAr(days) + ")", total);
        }
        return new RentRow("Annual Rent", "الإيجار السنوي", annualRent(lease, lines));
    }

    /**
     * "82 days" in Arabic, the noun agreeing with the count. Past 100 the noun
     * follows the last two digits (review of #527): 103–110 take the plural
     * (105 أيام), 111–199 the accusative singular (111 يوماً), and 100–102 and
     * every whole hundred the genitive singular (200 يوم).
     */
    static String daysAr(long n) {
        if (n == 1) return "يوم واحد";
        if (n == 2) return "يومان";
        long r = n % 100;
        if (r >= 3 && r <= 10) return n + " أيام";
        if (r >= 11) return n + " يوماً";
        return n + " يوم";
    }

    /**
     * The contract's annual rent as page 1 states it: the contract's own rent line
     * (not addendum or extension lines), stated per year when its window is not a
     * year. With no contract rent line the total rent covers the whole term, so it
     * is stated per year over the lease's own dates. The contract pack's forms read
     * the same figure, so every page of the pack agrees.
     */
    public static BigDecimal annualRent(Lease lease, List<LeaseLine> lines) {
        BigDecimal rent = BigDecimal.ZERO;
        for (LeaseLine l : lines) {
            if (l.getChargeType() != null && l.getChargeType().getBehaviour() == ChargeBehaviour.RENT) {
                rent = rent.add(nz(l.getNetAmount()));
            }
        }
        LeaseLine rentLine = LeaseService.contractRentLine(lease, lines);
        BigDecimal annual = rentLine == null ? rent : nz(rentLine.getNetAmount());
        long days = rentLine == null && (lease.getStartDate() == null || lease.getEndDate() == null)
                ? 0 : LeaseService.rentWindowDays(lease, rentLine);
        return annualise(annual, days);
    }

    /** {@code amount} over {@code days} stated per year; a window of 360–370 days is a year already. */
    public static BigDecimal annualise(BigDecimal amount, long days) {
        if (days > 0 && (days < 360 || days > 370)) {
            return amount.multiply(BigDecimal.valueOf(365)).divide(BigDecimal.valueOf(days), 2, RoundingMode.HALF_UP);
        }
        return amount;
    }

    /**
     * Client, 5 Dec 2026: the lease agreement says whether it is a new contract or a
     * renewal. A renewal is a contract drafted from the one it replaces
     * ({@code renewedFromLeaseId}); anything else — a first letting, a unit transfer —
     * is new.
     */
    static String contractKind(Lease lease) {
        return lease.getRenewedFromLeaseId() != null ? "RENEWAL" : "NEW";
    }

    /** How a non-cheque instalment is paid, as the contract names it. */
    static String modeLabelEn(com.datagami.rentaxis.domain.entity.enums.ChequeMode mode) {
        return switch (mode) {
            case CASH -> "Cash";
            case TRANSFER -> "Bank transfer";
            case ONLINE -> "Online";
            case PDC -> "Cheque";
        };
    }

    static String modeLabelAr(com.datagami.rentaxis.domain.entity.enums.ChequeMode mode) {
        return switch (mode) {
            case CASH -> "نقداً";
            case TRANSFER -> "تحويل بنكي";
            case ONLINE -> "دفع إلكتروني";
            case PDC -> "شيك";
        };
    }

    /** "1 cheque" / "4 cheques" in Arabic, with the noun agreeing with the count. */
    static String chequeCountAr(long n) {
        if (n == 1) return "شيك واحد";
        if (n == 2) return "شيكان";
        if (n <= 10) return n + " شيكات";
        return n + " شيكاً";
    }

    private static boolean isCheque(Cheque c) {
        return c.getMode() == null || c.getMode() == com.datagami.rentaxis.domain.entity.enums.ChequeMode.PDC;
    }

    private String moneyWithWords(BigDecimal amount) {
        if (amount == null || amount.signum() == 0) return "&#160;";
        String words = AmountInWordsUtil.toEnglishWordsWithFils(amount, "AED");
        return formatAmount(amount) + " AED (" + escapeUserText(words) + ")";
    }

    private static String blankIfNone(String s) {
        return s == null || s.isBlank() ? "&#160;" : escapeUserText(s.strip());
    }

    /** Residential / Commercial / Industrial, the property's use marked: a mixed project goes by the unit. */
    static String usageMarks(Property property, Unit unit) {
        boolean commercial = isCommercial(property, unit);
        String on = "<span class=\"tc-dot on\"></span>", off = "<span class=\"tc-dot\"></span>";
        return "<span>" + off + "Industrial / صناعي</span>"
                + "<span>" + (commercial ? on : off) + "Commercial / تجاري</span>"
                + "<span>" + (commercial ? off : on) + "Residential / سكني</span>";
    }

    /** A commercial letting: a commercial property, or a shop or office in a mixed one. */
    static boolean isCommercial(Property property, Unit unit) {
        return property.getType() == com.datagami.rentaxis.domain.entity.enums.PropertyType.COMMERCIAL
                || (property.getType() == com.datagami.rentaxis.domain.entity.enums.PropertyType.MIXED
                    && (unit.getType() == com.datagami.rentaxis.domain.entity.enums.UnitType.RETAIL
                        || unit.getType() == com.datagami.rentaxis.domain.entity.enums.UnitType.OFFICE));
    }

    /** The unit type as a contract states it: "1 Bedroom + Hall", not BHK1. */
    static String unitTypeWords(com.datagami.rentaxis.domain.entity.enums.UnitType type) {
        if (type == null) return "&#160;";
        return switch (type) {
            case STUDIO -> "Studio";
            case BHK1 -> "1 Bedroom + Hall";
            case BHK2 -> "2 Bedrooms + Hall";
            case BHK3 -> "3 Bedrooms + Hall";
            case PENTHOUSE -> "Penthouse";
            case RETAIL -> "Retail / Shop";
            case OFFICE -> "Office";
        };
    }

    /**
     * Whether the organisation's digital stamp may print on this contract (Kunal,
     * 2026-09-28): only once it is signed. DRAFT and PENDING_SIGNATURE never carry
     * it, so a contract awaiting signature cannot look executed and the wet stamp
     * of the hand-signing workflow (5971b0e2) still has its empty space. ACTIVE,
     * NOTICE_GIVEN, RENEWED and EXPIRED were on the books; TERMINATED and CLOSED
     * only when the lease got there after signing (posted, or accepted by the
     * renter) — a draft withdrawn as terminated stays unstamped.
     */
    static boolean stampPrints(Lease lease) {
        LeaseStatus status = lease.getStatus();
        if (status == null) {
            return false;
        }
        return switch (status) {
            case DRAFT, PENDING_SIGNATURE -> false;
            case ACTIVE, NOTICE_GIVEN, RENEWED, ON_HOLD, EXPIRED -> true;
            case TERMINATED, CLOSED -> lease.getPostedAt() != null || lease.getRenterAcceptedAt() != null;
        };
    }

    /** The organisation's logo as a header cell, or nothing without one; the contract pack's forms use it too. */
    String landlordLogoCell(UUID tenantId, LandlordOrg org) {
        return brandImage(tenantId, org.getLogoUrl())
                .map(src -> "<td style=\"width:70pt; text-align:left; vertical-align:middle;\">"
                        + "<img src=\"" + escapeUserText(src) + "\" alt=\"\" style=\"max-width:70pt; max-height:40pt;\"/></td>")
                .orElse("");
    }

    /** "  |  TRN: …" after the phone, "TRN: …" alone without one, or nothing. */
    static String trnSuffix(LandlordOrg org) {
        String trn = org.getTrn();
        if (trn == null || trn.isBlank()) {
            return "";
        }
        String label = "TRN: " + escapeUserText(trn.strip());
        String phone = org.getPhone();
        return phone == null || phone.isBlank() ? label : "&#160;&#160;|&#160;&#160;" + label;
    }

    /**
     * The organisation's logo or stamp as an inline data: image, read only from our
     * own storage for this lease's tenant ({@link OrgBrandImages}); a URL anywhere
     * else is refused and the image is simply left off.
     */
    private java.util.Optional<String> brandImage(UUID tenantId, String url) {
        return OrgBrandImages.dataUri(blobStorageService, tenantId, url);
    }

    private BlobStorageService blobStorageService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setBlobStorageService(BlobStorageService blobStorageService) {
        this.blobStorageService = blobStorageService;
    }

    private static final Pattern TERM_LI = Pattern.compile(
            "<li[^>]*\\bvalue\\s*=\\s*\"(\\d+)\"[^>]*>(.*?)</li>",
            Pattern.DOTALL | Pattern.CASE_INSENSITIVE);

    /**
     * Build a row-aligned terms table from the two language partials. Each
     * <li value="N">CONTENT</li> pair is rendered as a single <tr> with the
     * English cell on the left and the Arabic cell on the right, so clause N
     * stays vertically aligned across both languages even when one language's
     * text is much longer than the other.
     *
     * Falls back to a single row containing each partial as raw HTML if the
     * &lt;li value="..."&gt; markers can't be parsed (no regression vs. the
     * earlier two-column layout).
     */
    static String buildTermsTable(String termsEnHtml, String termsArHtml) {
        java.util.LinkedHashMap<Integer, String> en = extractTerms(termsEnHtml);
        java.util.LinkedHashMap<Integer, String> ar = extractTerms(termsArHtml);
        if (en.isEmpty() && ar.isEmpty()) {
            return "<table class=\"terms-rows\"><tr><td class=\"en\">" + termsEnHtml
                    + "</td><td class=\"ar\">" + termsArHtml + "</td></tr></table>";
        }
        java.util.TreeSet<Integer> keys = new java.util.TreeSet<>();
        keys.addAll(en.keySet());
        keys.addAll(ar.keySet());
        StringBuilder sb = new StringBuilder("<table class=\"terms-rows\">");
        for (Integer n : keys) {
            sb.append(termsRow(n, en.getOrDefault(n, ""), ar.getOrDefault(n, "")));
        }
        sb.append("</table>");
        return sb.toString();
    }

    /**
     * The organisation's own addendum clauses (Settings › Contract addendum),
     * numbered 1..n in order. Plain text, so each is HTML-escaped here.
     */
    static String buildTermsTable(List<com.datagami.rentaxis.domain.entity.ContractAddendumSettings.Clause> clauses) {
        StringBuilder sb = new StringBuilder("<table class=\"terms-rows\">");
        int n = 1;
        for (var c : clauses) {
            sb.append(termsRow(n++, escapeUserText(c.en()), escapeUserText(c.ar())));
        }
        sb.append("</table>");
        return sb.toString();
    }

    /**
     * One clause row. EN cell: "N." (digit then period). AR cell: ".N" (period
     * then digit) — proper RTL Arabic-style numbering, with the marker sitting at
     * the logical start of the line, which renders on the visual right inside an
     * RTL cell. Contents are HTML already.
     */
    static String termsRow(int n, String enHtml, String arHtml) {
        return "<tr>"
                + "<td class=\"en\"><span class=\"num\">" + n + ".</span> " + enHtml + "</td>"
                + "<td class=\"ar\"><span class=\"num\">." + n + "</span> " + arHtml + "</td>"
                + "</tr>";
    }

    /** {@code row} added as the table's last row. */
    static String appendTermsRow(String table, String row) {
        int end = table.lastIndexOf("</table>");
        return end < 0 ? table + "<table class=\"terms-rows\">" + row + "</table>"
                : table.substring(0, end) + row + table.substring(end);
    }

    /** The highest clause number in the built-in partials. */
    private static int lastTermNumber(String termsEnHtml, String termsArHtml) {
        int max = 0;
        for (Integer n : extractTerms(termsEnHtml).keySet()) max = Math.max(max, n);
        for (Integer n : extractTerms(termsArHtml).keySet()) max = Math.max(max, n);
        return max;
    }

    private static final DateTimeFormatter NUMERIC_DATE = DateTimeFormatter.ofPattern("dd/MM/yyyy");

    /** The grace clause template, escaped, with its dates filled in. */
    static String graceClause(String template, String start, String end) {
        return escapeUserText(template).replace("{start}", start).replace("{end}", end);
    }

    /** Page 1, Contract Information: the grace period row, or nothing. */
    private String graceFormRow(Lease lease) {
        if (lease.getGraceStartDate() == null || lease.getGraceEndDate() == null) return "";
        return "<tr><td class=\"k\">Grace Period: From</td><td class=\"v\">" + formatDate(lease.getGraceStartDate())
                + "</td><td class=\"ka\">فترة السماح: من</td><td class=\"k\">To</td><td class=\"v\">"
                + formatDate(lease.getGraceEndDate()) + "</td><td class=\"ka\">إلى</td></tr>";
    }

    private com.datagami.rentaxis.domain.repository.ParkingSpotRepository parkingSpots;

    /** Absent in unit tests built by hand, which then print no parking. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setParkingSpots(com.datagami.rentaxis.domain.repository.ParkingSpotRepository parkingSpots) {
        this.parkingSpots = parkingSpots;
    }

    /**
     * Client, 7 Dec 2026: the parking bays attached to the contract's unit (changeset
     * 175), read for the lease's own organisation. The attachment is the unit's, so
     * the contract prints what the unit has when it is generated.
     */
    List<ParkingSpot> attachedBays(Lease lease, Unit unit) {
        if (parkingSpots == null || unit == null || unit.getId() == null || lease.getTenantId() == null) {
            return List.of();
        }
        return parkingSpots.findActiveAttachedTo(lease.getTenantId(), List.of(unit.getId()));
    }

    /** Clause 17's opening sentence as shipped (contract-terms-en/-ar.html, and every addendum seeded from them). */
    static final String CLAUSE_17_EN = "One Parking Space will be allotted for each Flat.";
    static final String CLAUSE_17_AR = "يتم تخصيص موقف سيارة واحد لكل شقة";

    /**
     * Client answers #4/#6/#8: clause 17 states the free bays the unit actually comes
     * with. Only from two bays up: with one it already says so, and with none recorded
     * the shipped sentence stays — an organisation that does not record its bays in the
     * system would otherwise print "no parking" on a flat that has one. An organisation
     * that has reworded the sentence keeps its own wording.
     */
    static String freeParkingClause(String terms, int freeBays) {
        if (freeBays < 2 || terms == null) return terms;
        String ar;
        if (freeBays == 2) ar = "يتم تخصيص موقفين للسيارات لهذه الشقة";
        else if (freeBays <= 10) ar = "يتم تخصيص " + freeBays + " مواقف سيارات لهذه الشقة";
        else ar = "يتم تخصيص " + freeBays + " موقفاً للسيارات لهذه الشقة";
        return terms.replace(CLAUSE_17_EN, freeBays + " Parking Spaces will be allotted with this Flat.")
                .replace(CLAUSE_17_AR, ar);
    }

    /** "Bay P-12 (Vehicle: Dubai A 12345), Bay P-13", escaped; "" with no bay. */
    static String parkingText(List<ParkingSpot> bays) {
        return bays.stream()
                .map(b -> "Bay " + escapeUserText(b.getSpotNumber())
                        + (b.getVehiclePlate() == null || b.getVehiclePlate().isBlank() ? ""
                                : " (Vehicle: " + escapeUserText(b.getVehiclePlate().strip()) + ")"))
                .collect(Collectors.joining(", "));
    }

    /** {@link #parkingText} in Arabic: "موقف P-12 (المركبة: Dubai A 12345)، موقف P-13". */
    static String parkingTextAr(List<ParkingSpot> bays) {
        return bays.stream()
                .map(b -> "موقف " + escapeUserText(b.getSpotNumber())
                        + (b.getVehiclePlate() == null || b.getVehiclePlate().isBlank() ? ""
                                : " (المركبة: " + escapeUserText(b.getVehiclePlate().strip()) + ")"))
                .collect(Collectors.joining("، "));
    }

    /** Lease schedule, section 2: "Grace period from .. to ..", or nothing. */
    private String graceScheduleRow(Lease lease) {
        if (lease.getGraceStartDate() == null || lease.getGraceEndDate() == null) return "";
        return "<tr><td class=\"period-lbl\" colspan=\"8\">Grace period from " + formatDate(lease.getGraceStartDate())
                + " to " + formatDate(lease.getGraceEndDate()) + "</td></tr>";
    }

    static java.util.LinkedHashMap<Integer, String> extractTerms(String html) {
        java.util.LinkedHashMap<Integer, String> out = new java.util.LinkedHashMap<>();
        if (html == null) return out;
        Matcher m = TERM_LI.matcher(html);
        while (m.find()) {
            try {
                out.put(Integer.parseInt(m.group(1)), m.group(2).trim());
            } catch (NumberFormatException ignored) {
                // skip
            }
        }
        return out;
    }

    private static final DateTimeFormatter PRINT_DATETIME_FORMAT =
            DateTimeFormatter.ofPattern("dd MMM yyyy   hh:mm a", Locale.ENGLISH);

    private static String formatPrintDateTime(java.time.LocalDateTime ldt) {
        return PRINT_DATETIME_FORMAT.format(ldt);
    }

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{([A-Z0-9_]+)}}");

    /** Single-pass replacement of every {{KEY}} occurrence; missing keys are left as-is. */
    static String substituteAll(String template, Map<String, String> values) {
        Matcher m = PLACEHOLDER.matcher(template);
        StringBuilder out = new StringBuilder(template.length());
        while (m.find()) {
            String key = m.group(1);
            String replacement = values.get(key);
            if (replacement == null) {
                m.appendReplacement(out, Matcher.quoteReplacement(m.group(0)));
            } else {
                m.appendReplacement(out, Matcher.quoteReplacement(replacement));
            }
        }
        m.appendTail(out);
        return out.toString();
    }

    /**
     * Build the totals row for Section 3. Sums non-zero rows of amount, VAT amount,
     * and amount-with-VAT. Renders blank VAT % cell.
     */
    // Package-private so the rendering tests can assert on the total without
    // driving a full PDF generation.
    String buildSection3Total(Lease lease) {
        BigDecimal totalAmount = BigDecimal.ZERO;
        BigDecimal totalVat = BigDecimal.ZERO;
        BigDecimal totalWithVat = BigDecimal.ZERO;

        List<Object[]> rows = new ArrayList<>();
        BigDecimal deposit = BigDecimal.ZERO;
        for (LeaseLine l : chargeLines(lease)) {
            rows.add(new Object[]{nz(l.getNetAmount()), vatOn(l)});
            if (l.getChargeType() != null && l.getChargeType().getBehaviour() == ChargeBehaviour.DEPOSIT) {
                deposit = deposit.add(nz(l.getNetAmount()));
            }
        }
        for (Object[] r : rows) {
            BigDecimal amt = (BigDecimal) r[0];
            boolean vat = (Boolean) r[1];
            if (amt.compareTo(BigDecimal.ZERO) == 0) continue;
            BigDecimal vatAmount = vat ? amt.multiply(VAT_RATE).setScale(2, RoundingMode.HALF_UP)
                                       : BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
            totalAmount = totalAmount.add(amt);
            totalVat = totalVat.add(vatAmount);
            totalWithVat = totalWithVat.add(amt.add(vatAmount));
        }

        // QA-16: a refundable deposit is held, not earned. With one on the lines,
        // the contract value is stated without it and the total is what the
        // tenant pays in all (deposits carry no VAT).
        String contractValueRow = deposit.signum() == 0 ? "" : "<tr>"
                + "<td class=\"center\"></td>"
                + "<td style=\"font-weight:bold;\">CONTRACT VALUE (excl. refundable deposit)</td>"
                + "<td class=\"num\" style=\"font-weight:bold;\">" + formatAmount(totalAmount.subtract(deposit)) + "</td>"
                + "<td class=\"center\"></td>"
                + "<td class=\"num\" style=\"font-weight:bold;\">" + formatAmount(totalVat) + "</td>"
                + "<td class=\"num\" style=\"font-weight:bold;\">" + formatAmount(totalWithVat.subtract(deposit)) + "</td>"
                + "</tr>";
        return contractValueRow + "<tr>"
                + "<td class=\"center\"></td>"
                + "<td style=\"font-weight:bold;\">" + (deposit.signum() == 0 ? "TOTAL" : "TOTAL PAYABLE (incl. refundable deposit)") + "</td>"
                + "<td class=\"num\" style=\"font-weight:bold;\">" + formatAmount(totalAmount) + "</td>"
                + "<td class=\"center\"></td>"
                + "<td class=\"num\" style=\"font-weight:bold;\">" + formatAmount(totalVat) + "</td>"
                + "<td class=\"num\" style=\"font-weight:bold;\">" + formatAmount(totalWithVat) + "</td>"
                + "</tr>";
    }

    private String loadResource(String classpathPath) {
        try {
            return new String(new ClassPathResource(classpathPath).getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new RuntimeException("Failed to load " + classpathPath, e);
        }
    }

    /**
     * Build the rows for Section 3 (Property Information). Hides rows where the
     * amount is null or zero. Each row renders S No, Particulars, Amount,
     * VAT %, VAT Amount, Amount With VAT.
     */
    public String buildSection3Rows(Lease lease) {
        StringBuilder sb = new StringBuilder();
        int sNo = 1;
        List<LeaseLine> lines = chargeLines(lease);
        for (LeaseLine l : lines) {
            sNo = appendSection3Row(sb, sNo, labelOf(l), l.getNetAmount(), vatOn(l));
        }
        appendRentFreeRows(sb, lease, lines);
        appendRenewalRow(sb, lease, lines);
        return sb.toString();
    }

    /**
     * Spec §4a: "Rent revised from 85,000.00 to 91,800.00 (+8.00%)", EN and AR. When the
     * two contracts' rents cover terms of different lengths (an extension) the note
     * compares their annual rents instead: see {@link #renewalRevision}.
     */
    private void appendRenewalRow(StringBuilder sb, Lease lease, List<LeaseLine> lines) {
        Lease previous = null;
        List<LeaseLine> previousLines = List.of();
        if (lease.getRenewalPreviousRent() != null && lease.getRenewedFromLeaseId() != null) {
            // The contract this one renews, in this contract's organisation only.
            previous = leaseRepository.findById(lease.getRenewedFromLeaseId())
                    .filter(p -> java.util.Objects.equals(p.getTenantId(), lease.getTenantId())).orElse(null);
            if (previous != null) previousLines = leaseLineRepository.findByLease_IdOrderBySeqNoAsc(previous.getId());
        }
        RenewalRevision r = renewalRevision(lease, lines, previous, previousLines);
        if (r == null) return;
        String signed = (r.percent().signum() >= 0 ? "+" : "") + r.percent().setScale(2, RoundingMode.HALF_UP).toPlainString() + "%";
        appendNoteRow(sb,
                (r.annual() ? "Annual rent revised from AED " : "Rent revised from AED ") + formatAmount(r.from())
                        + " to AED " + formatAmount(r.to()) + " (" + signed + ")",
                (r.annual() ? "تم تعديل الإيجار السنوي من " : "تم تعديل الإيجار من ") + formatAmount(r.from())
                        + " درهم إلى " + formatAmount(r.to()) + " درهم (" + signed + ")");
    }

    /**
     * The renewal's rent change as the contract and the General tab state it.
     *
     * @param annual  the figures are annual rents: the two rents cover terms of different
     *                lengths, so their term amounts are not comparable
     * @param from    the previous rent (term or annual)
     * @param to      the new rent (term or annual)
     * @param percent the change from {@code from} to {@code to}
     */
    public record RenewalRevision(boolean annual, BigDecimal from, BigDecimal to, BigDecimal percent) {
    }

    /**
     * Spec §4a's "rent revised" figures for a renewal; null for any other contract.
     *
     * <p>When both rents cover a year, the stored change, net to net (PR #358 R1 P2-3): the
     * previous rent is what the renter paid. When either does not — an extension shorter
     * than 12 whole months ({@link ContractPackService#isExtension}), or a previous rent
     * priced for another term — a term amount is not comparable with the other contract's,
     * and 85,000 for a year becoming 45,000 for six months is not a 47% cut. The note then
     * compares the two annual rents, {@link #annualRent} on both sides, the same figures and
     * change the renewal approval form prints.</p>
     *
     * @param previous      the contract renewed, or null when it cannot be read (the stored change is used)
     * @param previousLines its lines
     */
    public static RenewalRevision renewalRevision(Lease lease, List<LeaseLine> lines,
                                                  Lease previous, List<LeaseLine> previousLines) {
        if (lease.getRenewalPreviousRent() == null) return null;
        LeaseLine rent = LeaseService.contractRentLine(lease, lines);
        if (rent == null) return null;
        if (previous != null && termsDiffer(lease, rent, previous, previousLines)) {
            BigDecimal from = annualRent(previous, previousLines);
            BigDecimal to = annualRent(lease, lines);
            BigDecimal pct = ContractPackService.increasePercent(from, to);
            if (pct != null) return new RenewalRevision(true, from, to, pct);
        }
        BigDecimal pct = lease.getRenewalChangePercent() == null ? BigDecimal.ZERO : lease.getRenewalChangePercent();
        BigDecimal now = rent.getGrossAmount().subtract(nz(rent.getDiscountAmount()));
        return new RenewalRevision(false, lease.getRenewalPreviousRent(), now, pct);
    }

    /** Whether the renewal's rent and the previous contract's cover terms that are not both a year. */
    private static boolean termsDiffer(Lease lease, LeaseLine rent, Lease previous, List<LeaseLine> previousLines) {
        if (lease.getStartDate() == null || lease.getEndDate() == null
                || previous.getStartDate() == null || previous.getEndDate() == null) return false;
        if (ContractPackService.isExtension(lease.getStartDate(), lease.getEndDate())) return true;
        LeaseLine previousRent = LeaseService.contractRentLine(previous, previousLines);
        return !isYear(LeaseService.rentWindowDays(lease, rent))
                || !isYear(LeaseService.rentWindowDays(previous, previousRent));
    }

    /** A rent window {@link #annualise} leaves as it is: 360–370 days. */
    public static boolean isYear(long days) {
        return days >= 360 && days <= 370;
    }

    private com.datagami.rentaxis.domain.repository.LeaseRentFreePeriodRepository rentFreePeriods;

    private ContractAddendumService contractAddendum;

    /** Settings › Contract addendum; absent in unit tests built by hand, which print the built-in terms. */
    @org.springframework.beans.factory.annotation.Autowired
    public void setContractAddendum(ContractAddendumService contractAddendum) {
        this.contractAddendum = contractAddendum;
    }

    @org.springframework.beans.factory.annotation.Autowired
    public void setRentFreePeriods(com.datagami.rentaxis.domain.repository.LeaseRentFreePeriodRepository repo) {
        this.rentFreePeriods = repo;
    }

    /**
     * Spec §4b: each rent-free window, its days and the concession, under the
     * charges — the rent row above already shows the payable rent. EN and AR.
     */
    private void appendRentFreeRows(StringBuilder sb, Lease lease, List<LeaseLine> lines) {
        if (rentFreePeriods == null) return;
        var periods = rentFreePeriods.findByLease_IdOrderByFromDateAsc(lease.getId());
        if (periods.isEmpty()) return;
        LeaseLine rent = com.datagami.rentaxis.core.service.LeaseService.contractRentLine(lease, lines);
        if (rent == null) return;
        long termDays = com.datagami.rentaxis.core.service.LeaseService.rentWindowDays(lease, rent);
        // Numeric dates: the same text reads correctly in the Arabic line.
        java.time.format.DateTimeFormatter dmy = java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy");
        for (var p : periods) {
            long days = java.time.temporal.ChronoUnit.DAYS.between(p.getFromDate(), p.getToDate()) + 1;
            BigDecimal concession = com.datagami.rentaxis.core.service.LeaseService.concessionOf(p, rent.getGrossAmount(), termDays);
            String en = "Rent-free period " + p.getFromDate().format(dmy) + " – " + p.getToDate().format(dmy)
                    + " (" + days + " days): AED " + formatAmount(concession)
                    + " off the headline rent of AED " + formatAmount(rent.getGrossAmount());
            String ar = "فترة إعفاء من الإيجار " + p.getFromDate().format(dmy) + " – " + p.getToDate().format(dmy)
                    + " (" + days + " يوماً): خصم " + formatAmount(concession)
                    + " درهم من الإيجار الأساسي البالغ " + formatAmount(rent.getGrossAmount()) + " درهم";
            appendNoteRow(sb, en, ar);
        }
    }

    /** A full-width explanatory row in Section 3, English then Arabic. */
    private void appendNoteRow(StringBuilder sb, String en, String ar) {
        sb.append("<tr>")
                .append("<td class=\"center\"></td>")
                .append("<td colspan=\"5\" style=\"font-size:9px;\">").append(escapeUserText(en))
                .append("<br/><span dir=\"rtl\">").append(escapeUserText(ar)).append("</span></td>")
                .append("</tr>");
    }

    /**
     * The lease's charged particulars, in the order they were entered — which is
     * the order the contract lists them in. Rent first is a property of how the
     * lease was built, not something imposed here.
     */
    private List<LeaseLine> chargeLines(Lease lease) {
        return leaseLineRepository.findByLease_IdOrderBySeqNoAsc(lease.getId());
    }

    /** The particular's name as the catalogue spells it. */
    private static String labelOf(LeaseLine line) {
        return line.getChargeType() != null ? line.getChargeType().getNameEn() : null;
    }

    /**
     * A deposit is refundable money held, never a supply, so it never carries VAT
     * whatever the line says. Every other line is taken at its word — the line's
     * own flag, not the lease's {@code rentVatApplicable}, because the flag was
     * copied onto the line when it was created and may have been overridden since.
     *
     * <p>Delegated to {@link LeaseVat} rather than restated: the contract the
     * renter signs, the cheque grid that collects it and the posting journal that
     * books it have to agree, and they only do so if there is one definition of
     * which lines are taxable. Zero-amount rows are skipped by the callers, so
     * "no VAT because the net is zero" never reaches the page.</p>
     */
    private static boolean vatOn(LeaseLine line) {
        return LeaseVat.vatOf(line).signum() > 0;
    }

    private int appendSection3Row(StringBuilder sb, int sNo, String label, BigDecimal amount, boolean vatApplicable) {
        BigDecimal amt = nz(amount);
        if (amt.compareTo(BigDecimal.ZERO) == 0) {
            return sNo;
        }
        BigDecimal vatAmount;
        String vatPctDisplay;
        if (vatApplicable) {
            vatAmount = amt.multiply(VAT_RATE).setScale(2, RoundingMode.HALF_UP);
            vatPctDisplay = "5%";
        } else {
            vatAmount = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
            vatPctDisplay = "Exempt";
        }
        BigDecimal amtWithVat = amt.add(vatAmount);

        sb.append("<tr>")
                .append("<td class=\"center\">").append(sNo).append("</td>")
                .append("<td>").append(escapeUserText(label)).append("</td>")
                .append("<td class=\"num\">").append(formatAmount(amt)).append("</td>")
                .append("<td class=\"center\">").append(vatPctDisplay).append("</td>")
                .append("<td class=\"num\">").append(formatAmount(vatAmount)).append("</td>")
                .append("<td class=\"num\">").append(formatAmount(amtWithVat)).append("</td>")
                .append("</tr>");
        return sNo + 1;
    }

    /**
     * Assigns the next sequential per-tenant contract number to the lease if its
     * current contract number is null. Idempotent for already-assigned leases.
     *
     * <p>Called by "Generate contract" and by posting (a contract posted straight
     * from draft never went through generation and used to stay unnumbered: its
     * signed copy printed "—" and its receipts a short id). Max + 1 races when two
     * contracts of one organisation are numbered at once, so the organisation's
     * numbering is serialised by a transaction-scoped advisory lock taken before
     * the max is read: the second caller waits for the first to commit (or roll
     * back) and then reads a max that includes its number. The lock is released
     * at commit, so callers take it as late in their transaction as they can.
     * Without a JdbcTemplate (narrow unit tests) there is no lock and the unique
     * index {@code uq_lease_contract_number_per_org} remains the backstop.</p>
     */
    public void assignContractNumberIfNull(Lease lease) {
        if (lease.getContractNumber() != null) return;
        if (jdbc != null && lease.getTenantId() != null) {
            jdbc.query("select pg_advisory_xact_lock(hashtextextended(?, 0))",
                    (org.springframework.jdbc.core.ResultSetExtractor<Object>) rs -> null,
                    "contract-number:" + lease.getTenantId());
        }
        Long max = leaseRepository.findMaxContractNumberForTenant(lease.getTenantId());
        long base = max == null ? 0L : max;
        lease.setContractNumber(base + 1L);
    }

    String formatAmount(BigDecimal amount) {
        BigDecimal v = nz(amount).setScale(2, RoundingMode.HALF_UP);
        DecimalFormat df = new DecimalFormat("#,##0.00", DecimalFormatSymbols.getInstance(Locale.ENGLISH));
        return df.format(v);
    }

    String formatDate(LocalDate date) {
        return date != null ? DATE_FORMAT.format(date) : "";
    }

    /**
     * Section 4 (Payment Details): the instruments the renter actually hands over.
     *
     * <p>Rendered from the lease's cheque register rather than a schedule, because
     * the register <em>is</em> the list of instruments — the schedule was a derived
     * plan and a contract that printed one while the renter wrote cheques against
     * the other is exactly the disagreement this rewrite removes.</p>
     *
     * <p><b>Which rows.</b> A contract is generated for a DRAFT or
     * PENDING_SIGNATURE lease, where the grid rows are still {@code DRAFT}: those
     * are what the contract is proposing, so they print. Once a lease is on the
     * books the rows have registered and a DRAFT row would be a half-finished
     * edit, so every non-cancelled row prints instead. Cancelled, returned and
     * superseded instruments never print — the contract is a statement of what is
     * being collected, not a history of what failed.</p>
     *
     * <p>Ordered by the register's own position, not by the date on the paper.
     * That is the order the grid was typed in and the order Section 3 lists the
     * charges in, so the two tables read together: rent instalments first, then
     * the deposit and the booking cheque, which are dated at signing and would
     * otherwise jump to the top of a date-sorted list.</p>
     */
    public String buildSection4Rows(Lease lease, List<Cheque> cheques) {
        String payee = lease.getTenantId() == null ? null
                : landlordOrgRepository.findById(lease.getTenantId()).map(LandlordOrg::getName).orElse(null);
        return buildSection4Rows(lease, cheques, payee);
    }

    /**
     * QA-18: {@code payee} is who the cheques are made out to — the landlord
     * organisation — printed under "In Favour Of".
     */
    /**
     * The register rows a contract prints: a draft or awaiting-signature contract
     * shows its DRAFT rows; any other shows every row still standing (not cancelled,
     * returned, replaced or transferred). One rule for Section 4 and the page-1 form.
     */
    static List<Cheque> printableCheques(Lease lease, List<Cheque> cheques) {
        boolean draftContract = lease == null
                || lease.getStatus() == LeaseStatus.DRAFT
                || lease.getStatus() == LeaseStatus.PENDING_SIGNATURE;
        List<Cheque> printable = new ArrayList<>();
        for (Cheque c : cheques) {
            boolean include = draftContract
                    ? c.getStatus() == ChequeStatus.DRAFT
                    : c.getStatus() != ChequeStatus.CANCELLED
                        && c.getStatus() != ChequeStatus.RETURNED
                        && c.getStatus() != ChequeStatus.REPLACED
                        && c.getStatus() != ChequeStatus.TRANSFERRED;
            if (include) printable.add(c);
        }
        return printable;
    }

    public String buildSection4Rows(Lease lease, List<Cheque> cheques, String payee) {
        if (cheques == null || cheques.isEmpty()) return "";

        List<Cheque> printable = printableCheques(lease, cheques);
        printable.sort(Comparator.comparingInt(Cheque::getSeqNo)
                .thenComparing(Cheque::getChequeDate, Comparator.nullsLast(Comparator.naturalOrder())));

        StringBuilder sb = new StringBuilder();
        int sNo = 1;
        for (Cheque c : printable) {
            appendSection4Row(sb, sNo++, c, payee);
        }
        return sb.toString();
    }

    /**
     * One row. "In Favour Of" is the payee the cheque is made out to (QA-18), as on
     * a UAE post-dated cheque schedule; the narration stays on the cheque grid.
     */
    private void appendSection4Row(StringBuilder sb, int sNo, Cheque c, String payee) {
        // A cash, transfer or online instalment names its mode where a cheque has its
        // number, and carries no bank: it has no cheque details to print. The date is
        // its due date either way.
        boolean cheque = isCheque(c);
        String noOrMode = cheque ? escapeUserText(c.getChequeNumber()) : modeLabelEn(c.getMode());
        String bank = cheque ? escapeUserText(c.getPayeeBank()) : "";
        sb.append("<tr>")
                .append("<td class=\"center\">").append(sNo).append("</td>")
                .append("<td>").append(noOrMode).append("</td>")
                .append("<td>").append(c.getChequeDate() != null ? formatDate(c.getChequeDate()) : "").append("</td>")
                .append("<td>").append(escapeUserText(payee)).append("</td>")
                .append("<td>").append(bank).append("</td>")
                .append("<td class=\"num\">").append(formatAmount(nz(c.getAmount()))).append("</td>")
                .append("</tr>");
    }

    /**
     * HTML-escape a user-provided string before it is embedded in the contract
     * HTML template. Returns "" for null. Apply to every value that originated
     * from user input (names, addresses, phone numbers, cheque numbers, etc.).
     */
    private static String escapeUserText(String s) {
        // UTF-8: escape only the markup characters (< > & " '). The default
        // (ISO-8859-1) turns an em dash, curly quotes or accented letters into
        // HTML-4 named entities (&mdash;, &rsquo;, &eacute;), which the renderer's
        // XML parser does not know, so the whole PDF failed with a 500. The "—"
        // shown for a renewal's missing contract number did exactly that (#75).
        return s == null ? "" : HtmlUtils.htmlEscape(s, "UTF-8");
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    // Package-private for tests: lets us stub PDF rendering via Mockito spy.
    byte[] renderPdf(String html) {
        try (ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            PdfRendererBuilder builder = new PdfRendererBuilder();
            builder.useFastMode();

            // Register fonts for Arabic support
            try {
                ClassPathResource arabicFont = new ClassPathResource("fonts/NotoSansArabic.ttf");
                ClassPathResource latinFont = new ClassPathResource("fonts/NotoSans.ttf");
                builder.useFont(() -> {
                    try { return arabicFont.getInputStream(); } catch (IOException ex) { throw new UncheckedIOException(ex); }
                }, "Noto Sans Arabic");
                builder.useFont(() -> {
                    try { return latinFont.getInputStream(); } catch (IOException ex) { throw new UncheckedIOException(ex); }
                }, "Noto Sans");
            } catch (Exception e) {
                log.warn("Could not load custom fonts, Arabic text may not render: {}", e.getMessage());
            }

            // Only inline data: URIs load; no http(s), no file:, no jar:.
            com.datagami.rentaxis.core.util.PdfResourcePolicy.apply(builder);
            // Break-it R3 portal3 F11: no bidi controls or glyph-less characters (emoji).
            builder.withHtmlContent(com.datagami.rentaxis.core.util.PdfText.clean(html), null);
            builder.toStream(baos);
            builder.run();
            return baos.toByteArray();
        } catch (Exception e) {
            throw new RuntimeException("Failed to generate PDF contract", e);
        }
    }

    private String uploadToAzure(UUID tenantId, String fileName, byte[] pdfBytes) {
        String containerName = containerPrefix + tenantId.toString();
        BlobServiceClient blobServiceClient = new BlobServiceClientBuilder()
                .connectionString(azureConnectionString)
                .buildClient();

        BlobContainerClient containerClient = blobServiceClient.getBlobContainerClient(containerName);
        if (!containerClient.exists()) {
            containerClient.create();
        }

        String blobPath = "contracts/" + fileName;
        BlobClient blobClient = containerClient.getBlobClient(blobPath);
        blobClient.upload(new ByteArrayInputStream(pdfBytes), pdfBytes.length, true);

        // Generate a 30-day SAS token so the URL in emails is directly downloadable
        // without requiring the recipient to be logged into the app.
        // The raw blob URL (without SAS) is still usable for backend-authenticated reads.
        try {
            com.azure.storage.blob.sas.BlobSasPermission permission =
                    new com.azure.storage.blob.sas.BlobSasPermission().setReadPermission(true);
            com.azure.storage.blob.sas.BlobServiceSasSignatureValues values =
                    new com.azure.storage.blob.sas.BlobServiceSasSignatureValues(
                            java.time.OffsetDateTime.now().plusDays(30), permission);
            String sasToken = blobClient.generateSas(values);
            String sasUrl = blobClient.getBlobUrl() + "?" + sasToken;
            log.info("Uploaded contract to Azure Blob (SAS URL generated): {}", blobClient.getBlobUrl());
            return sasUrl;
        } catch (Exception e) {
            // Fallback: return the raw URL if SAS generation fails (e.g. local dev with fake creds).
            log.warn("SAS token generation failed, falling back to raw blob URL: {}", e.getMessage());
            String accountUrl = blobServiceClient.getAccountUrl();
            return accountUrl + "/" + containerName + "/" + blobPath;
        }
    }

    private String saveToLocalDisk(String fileName, byte[] pdfBytes) {
        Path dirPath = Path.of(storagePath);
        try {
            Files.createDirectories(dirPath);
            Path filePath = dirPath.resolve(fileName);
            Files.write(filePath, pdfBytes);
            return filePath.toString();
        } catch (IOException e) {
            throw new RuntimeException("Failed to save contract to disk", e);
        }
    }

    /**
     * Best-effort delete of a stored contract PDF. Used during regeneration
     * to avoid accumulating stale blobs/files.
     * <p>
     * Errors are logged and swallowed: if the underlying file is already
     * missing or unreachable, the regeneration should still proceed.
     */
    private void deleteStoredFile(UUID tenantId, String documentUrl) {
        if (documentUrl == null || documentUrl.isBlank()) return;
        try {
            if (documentUrl.startsWith("https://") && documentUrl.contains(".blob.core.windows.net")) {
                if (!useAzureStorage()) {
                    log.warn("Cannot delete Azure blob {} — Azure storage not configured", documentUrl);
                    return;
                }
                java.net.URI uri = java.net.URI.create(documentUrl);
                String accountUrl = uri.getScheme() + "://" + uri.getHost();
                String[] segments = uri.getPath().substring(1).split("/", 2);
                if (segments.length < 2) {
                    log.warn("Unparseable Azure blob URL, skipping delete: {}", documentUrl);
                    return;
                }
                String containerName = segments[0];
                String expectedContainer = containerPrefix + tenantId;
                if (!expectedContainer.equals(containerName)) {
                    log.warn("Skipping contract blob outside tenant container {}: {}",
                            expectedContainer, documentUrl);
                    return;
                }
                String blobPath = java.net.URLDecoder.decode(segments[1], StandardCharsets.UTF_8);
                BlobServiceClient client = new BlobServiceClientBuilder()
                        .endpoint(accountUrl)
                        .connectionString(azureConnectionString)
                        .buildClient();
                BlobContainerClient container = client.getBlobContainerClient(containerName);
                BlobClient blob = container.getBlobClient(blobPath);
                blob.deleteIfExists();
                log.info("Deleted Azure blob {}/{}", containerName, blobPath);
            } else {
                Path root = Path.of(storagePath).toAbsolutePath().normalize();
                Path p = Path.of(documentUrl).toAbsolutePath().normalize();
                if (!p.startsWith(root)) {
                    log.warn("Skipping contract file outside configured storage path {}: {}", root, p);
                    return;
                }
                boolean removed = Files.deleteIfExists(p);
                if (removed) {
                    log.info("Deleted local contract file {}", p);
                } else {
                    log.warn("Local contract file did not exist (already removed?): {}", p);
                }
            }
        } catch (Exception ex) {
            log.warn("Failed to delete stored contract file {} — continuing regeneration: {}",
                    documentUrl, ex.getMessage());
        }
    }

    /**
     * Best-effort removal of the exact contract documents captured before a
     * tenant is deleted. Every path is tenant/container scoped by
     * {@link #deleteStoredFile(UUID, String)} before any external mutation.
     */
    public void cleanupTenantDocuments(UUID tenantId, List<String> documentUrls) {
        if (tenantId == null || documentUrls == null) return;
        documentUrls.forEach(url -> deleteStoredFile(tenantId, url));
    }

    /**
     * The contract for one lease, as a PDF (#38): the stored, generated contract
     * when there is one, otherwise the same template rendered on the fly from the
     * posted lease.
     *
     * <p>Why the fallback: a renewal is posted without a generated contract, so a
     * renter in their second year had nothing to download — the only stored
     * contract sat on the RENEWED predecessor. Rendering writes nothing (the same
     * path as {@link #previewContract}) and only for a <em>posted</em> contract;
     * a draft has not been issued to anybody.</p>
     *
     * <p>Access is {@link LeaseAccessPolicy#requireReadable}: a renter reaches only
     * a lease whose renter is them, a property manager only their buildings, and
     * everyone else gets the same 404 as for a lease that does not exist. The
     * tenant comparison is explicit as well, because a primary-key load is only
     * narrowed by the filter inside a transaction.</p>
     */
    @Transactional(readOnly = true)
    public byte[] currentContractPdf(UUID leaseId) {
        UUID tenantId = TenantContextHolder.getTenantId();
        Lease lease = leaseRepository.findById(leaseId)
                .filter(l -> tenantId == null || tenantId.equals(l.getTenantId()))
                .orElse(null);
        leaseAccessPolicy.requireReadable(lease);

        // The executed copy (the signed PDF plus the stamp) when there is one and the
        // caller may see it, else the signed contract — never a 404 while a signed
        // contract the caller may see exists (R3-I1). PR #359 R1 applies to both: a
        // renter after an assignment sees only documents of their own side, and the
        // executed copy counts as dated like the contract it copies.
        List<LeaseDocument> docs = leaseDocumentRepository.findByLeaseId(leaseId);
        var window = leaseAccessPolicy.renterWindow(lease);
        for (DocumentType type : List.of(DocumentType.EXECUTED_COPY, DocumentType.CONTRACT)) {
            Optional<LeaseDocument> candidate = docs.stream()
                    .filter(d -> d.getType() == type)
                    .filter(d -> visibleInWindow(window, effectiveDate(d, docs)))
                    .max(Comparator.comparing(LeaseDocument::getCreatedAt));
            if (candidate.isEmpty()) continue;
            try {
                return readStoredBytes(candidate.get());
            } catch (RuntimeException e) {
                if (type == DocumentType.CONTRACT) throw e;
                log.warn("Executed copy of lease {} unreadable; serving the signed contract", leaseId);
            }
        }
        // PR #359 R1: a rendered contract names today's renter over the whole term;
        // after an assignment neither side's portal gets it.
        if (window != null && window.bounded()) {
            throw new NotFoundException("No contract has been issued for this lease yet");
        }
        if (lease.getPostedAt() == null) {
            throw new NotFoundException("No contract has been issued for this lease yet");
        }
        String number = lease.getContractNumber() != null ? String.valueOf(lease.getContractNumber()) : "—";
        try {
            return renderPdf(renderContractHtml(lease, number));
        } catch (NotFoundException e) {
            throw e;
        } catch (RuntimeException e) {
            // A contract that cannot be produced is the caller's answer, not a
            // server fault page (#75). Logged with the lease so it can be fixed.
            log.error("Could not render the contract for lease {}", leaseId, e);
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.CONFLICT,
                    "The contract for this lease could not be produced. Contact your landlord.");
        }
    }

    @Transactional(readOnly = true)
    public List<LeaseDocumentDTO> getDocuments(UUID leaseId) {
        // Granted to RENTER, and nothing below asked whose lease it is — the
        // same exposure as lease attachments, for generated contracts.
        Lease lease = leaseRepository.findById(leaseId).orElse(null);
        leaseAccessPolicy.requireReadable(lease);
        // PR #359 R1: after an assignment each renter sees their own side of the date.
        var window = leaseAccessPolicy.renterWindow(lease);

        List<LeaseDocument> all = leaseDocumentRepository.findByLeaseId(leaseId);
        boolean renter = leaseAccessPolicy.callerIsRenter();
        return all.stream()
                .filter(d -> visibleInWindow(window, effectiveDate(d, all)))
                // A revoked NOC stays on the landlord's file; the renter no longer holds it.
                .filter(d -> !(renter && d.getType() == DocumentType.NOC_REVOKED))
                // The executed copy first (it is what "the contract" means once issued), then the signed one.
                .sorted(Comparator.comparingInt((LeaseDocument d) -> d.getType() == DocumentType.EXECUTED_COPY ? 0
                        : d.getType() == DocumentType.CONTRACT ? 1 : 2))
                .map(this::mapToDTO)
                .collect(Collectors.toList());
    }

    @Transactional(readOnly = true)
    public byte[] getDocumentContent(UUID docId) {
        LeaseDocument doc = leaseDocumentRepository.findById(docId)
                .orElseThrow(() -> new NotFoundException("Document not found"));

        // The download takes a document id directly, so guarding the list alone
        // would leave it reachable.
        leaseAccessPolicy.requireReadable(doc.getLease());
        if (doc.getType() == DocumentType.NOC_REVOKED && leaseAccessPolicy.callerIsRenter()) {
            throw new NotFoundException("Document not found");
        }
        leaseAccessPolicy.requireInRenterWindow(doc.getLease(),
                effectiveDate(doc, leaseDocumentRepository.findByLeaseId(doc.getLease().getId())));

        log.info("Downloading document {}", docId);
        try {
            return readStoredBytes(doc);
        } catch (RuntimeException e) {
            // Break-it R4 brand4 F3: an executed copy that cannot be read serves the
            // signed contract it copies, as GET /leases/{id}/contract already does.
            if (doc.getType() != DocumentType.EXECUTED_COPY) throw e;
            List<LeaseDocument> all = leaseDocumentRepository.findByLeaseId(doc.getLease().getId());
            var window = leaseAccessPolicy.renterWindow(doc.getLease());
            Optional<LeaseDocument> signed = all.stream()
                    .filter(d -> d.getType() == DocumentType.CONTRACT)
                    .filter(d -> visibleInWindow(window, effectiveDate(d, all)))
                    .max(Comparator.comparing(LeaseDocument::getCreatedAt,
                            Comparator.nullsFirst(Comparator.naturalOrder())));
            if (signed.isEmpty()) throw e;
            log.warn("Executed copy {} unreadable; serving the signed contract {}", docId, signed.get().getId());
            return readStoredBytes(signed.get());
        }
    }

    /**
     * The date a document counts as made on for the PR #359 renter window: its own,
     * except an executed copy, which is the signed contract plus a stamp and so
     * belongs to that contract's side of an assignment (the earliest CONTRACT).
     */
    static java.time.Instant effectiveDate(LeaseDocument doc, List<LeaseDocument> all) {
        if (doc.getType() != DocumentType.EXECUTED_COPY) return doc.getCreatedAt();
        return all.stream().filter(d -> d.getType() == DocumentType.CONTRACT)
                .map(LeaseDocument::getCreatedAt).filter(java.util.Objects::nonNull)
                .min(Comparator.naturalOrder()).orElse(doc.getCreatedAt());
    }

    private static boolean visibleInWindow(com.datagami.rentaxis.core.security.LeaseAccessPolicy.RenterWindow window,
                                           java.time.Instant madeAt) {
        return window == null || !window.bounded()
                || (madeAt != null && window.contains(madeAt.atZone(java.time.ZoneOffset.UTC).toLocalDate()));
    }

    /** Break-it R4 layout4 F1: what a document that cannot be read says — never its storage or SAS URL. */
    static final String DOCUMENT_UNREADABLE = "This document could not be read from storage.";

    /**
     * The stored bytes of a lease document (blob storage or local disk), without
     * access checks.
     *
     * <p>Break-it R4 layout4 F1: any URL of the <em>configured</em> blob account is
     * read through the storage client — not only {@code https://*.blob.core.windows.net}.
     * Azurite ({@code http://127.0.0.1:10000/devstoreaccount1/…}), a private
     * endpoint or another Azure cloud used to fall through to the local-file branch
     * and 404 with the full SAS URL in the message. A URL outside the configured
     * account, or outside the document's own tenant container, is not fetched.</p>
     */
    private byte[] readStoredBytes(LeaseDocument doc) {
        UUID docId = doc.getId();
        String url = doc.getDocumentUrl();
        // documentUrl can contain a bearer-style SAS signature. Never write it
        // to application logs or a response; the document id correlates failures.
        if (url == null || url.isBlank()) {
            throw new NotFoundException(DOCUMENT_UNREADABLE);
        }
        if (url.regionMatches(true, 0, "http://", 0, 7) || url.regionMatches(true, 0, "https://", 0, 8)) {
            Optional<String[]> location = storedBlobLocation(url, doc.getTenantId());
            if (location.isEmpty() && useAzureStorage() && isAzureCloudBlobUrl(url)) {
                // As before this fix: an Azure blob URL is read from the configured
                // account by its container and path, whatever its host — documents
                // written before a storage-account move keep downloading.
                // Review of R4-B M6: but only from the document's own tenant container,
                // exactly as the configured-account path requires.
                try {
                    String container = extractContainerName(url);
                    String blobPath = extractBlobPath(url);
                    UUID tenantId = doc.getTenantId();
                    location = tenantId != null && container != null
                            && container.equalsIgnoreCase(containerPrefix + tenantId)
                            && blobPath != null && !blobPath.isBlank() && !blobPath.contains("..")
                            ? Optional.of(new String[]{container.toLowerCase(java.util.Locale.ROOT), blobPath})
                            : Optional.empty();
                } catch (RuntimeException e) {
                    location = Optional.empty();
                }
            }
            if (location.isEmpty()) {
                log.error("Document {} is not in the configured blob storage (or not in its tenant's container)", docId);
                throw new NotFoundException(DOCUMENT_UNREADABLE);
            }
            try {
                return downloadBlob(location.get()[0], location.get()[1]);
            } catch (RuntimeException e) {
                log.error("Blob download failed for document {}: {}", docId, e.getClass().getSimpleName());
                throw new NotFoundException(DOCUMENT_UNREADABLE);
            }
        }

        // Local file
        File file = new File(url);
        if (!file.exists()) {
            log.error("Local file for document {} not found", docId);
            throw new NotFoundException(DOCUMENT_UNREADABLE);
        }
        try {
            return Files.readAllBytes(file.toPath());
        } catch (IOException e) {
            throw new RuntimeException("Failed to read document file", e);
        }
    }

    /**
     * {container, blobPath} when {@code url} names a blob in the configured account
     * (same scheme and host:port, under the account URL's own path — Azurite puts the
     * account name there) and in {@code tenantId}'s container; else empty.
     */
    Optional<String[]> storedBlobLocation(String url, UUID tenantId) {
        if (!useAzureStorage()) return Optional.empty();
        try {
            java.net.URI actual = java.net.URI.create(url);
            java.net.URI expected = java.net.URI.create(new BlobServiceClientBuilder()
                    .connectionString(azureConnectionString).buildClient().getAccountUrl());
            if (actual.getScheme() == null || !actual.getScheme().equalsIgnoreCase(expected.getScheme())
                    || actual.getRawAuthority() == null
                    || !actual.getRawAuthority().equalsIgnoreCase(expected.getRawAuthority())
                    || actual.getUserInfo() != null) {
                return Optional.empty();
            }
            String base = trimSlashes(expected.getPath());
            String path = trimSlashes(actual.getPath());   // decoded: contracts%2Fx.pdf -> contracts/x.pdf
            if (!base.isEmpty()) {
                if (!path.startsWith(base + "/")) return Optional.empty();
                path = path.substring(base.length() + 1);
            }
            int slash = path.indexOf('/');
            if (slash <= 0 || slash == path.length() - 1) return Optional.empty();
            String container = path.substring(0, slash);
            String blobPath = path.substring(slash + 1);
            if (tenantId == null || !container.equalsIgnoreCase(containerPrefix + tenantId)
                    || blobPath.contains("..")) {
                return Optional.empty();
            }
            return Optional.of(new String[]{container.toLowerCase(java.util.Locale.ROOT), blobPath});
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    private static boolean isAzureCloudBlobUrl(String url) {
        try {
            java.net.URI uri = java.net.URI.create(url);
            return "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null
                    && uri.getHost().toLowerCase(java.util.Locale.ROOT).endsWith(".blob.core.windows.net");
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static String trimSlashes(String p) {
        if (p == null) return "";
        int from = 0, to = p.length();
        while (from < to && p.charAt(from) == '/') from++;
        while (to > from && p.charAt(to - 1) == '/') to--;
        return p.substring(from, to);
    }

    private byte[] downloadBlob(String container, String blobPath) {
        return new BlobServiceClientBuilder()
                .connectionString(azureConnectionString)
                .buildClient()
                .getBlobContainerClient(container)
                .getBlobClient(blobPath)
                .downloadContent()
                .toBytes();
    }

    /**
     * @deprecated Use getDocumentContent() instead. Kept for backward compatibility.
     */
    @Transactional(readOnly = true)
    public File getDocumentFile(UUID docId) {
        LeaseDocument doc = leaseDocumentRepository.findById(docId)
                .orElseThrow(() -> new NotFoundException("Document not found"));

        String url = doc.getDocumentUrl();

        // For Azure URLs, download to temp file
        if (url.startsWith("https://")) {
            byte[] content = downloadFromAzure(url);
            try {
                Path tempFile = Files.createTempFile("contract-", ".pdf");
                Files.write(tempFile, content);
                return tempFile.toFile();
            } catch (IOException e) {
                throw new RuntimeException("Failed to create temp file for document", e);
            }
        }

        File file = new File(url);
        if (!file.exists()) {
            throw new RuntimeException("Document file not found on disk");
        }
        return file;
    }

    private byte[] downloadFromAzure(String blobUrl) {
        String container = extractContainerName(blobUrl);
        String blobPath = extractBlobPath(blobUrl);
        log.info("Azure download - container: '{}', blobPath: '{}'", container, blobPath);

        BlobClient blobClient = new BlobServiceClientBuilder()
                .connectionString(azureConnectionString)
                .buildClient()
                .getBlobContainerClient(container)
                .getBlobClient(blobPath);

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        blobClient.downloadStream(baos);
        return baos.toByteArray();
    }

    String extractContainerName(String blobUrl) {
        String rawPath = azureBlobRawPath(blobUrl);
        int slash = rawPath.indexOf('/', 1);
        String container = slash > 1 ? rawPath.substring(1, slash) : rawPath.substring(1);
        if (container.isBlank()) {
            throw new RuntimeException("Invalid Azure Blob URL (missing container)");
        }
        return URLDecoder.decode(container, StandardCharsets.UTF_8);
    }

    String extractBlobPath(String blobUrl) {
        String rawPath = azureBlobRawPath(blobUrl);
        int firstSlash = rawPath.indexOf('/', 1);
        if (firstSlash < 0 || firstSlash == rawPath.length() - 1) {
            throw new RuntimeException("Invalid Azure Blob URL (missing blob path)");
        }
        // URI#getRawPath deliberately excludes the SAS query string. The old
        // substring parser included ?sv=...&sig=... in the blob name, which
        // made every backend-authenticated download return BlobNotFound.
        // Decode the encoded slash emitted by BlobClient#getBlobUrl().
        return URLDecoder.decode(rawPath.substring(firstSlash + 1), StandardCharsets.UTF_8);
    }

    private String azureBlobRawPath(String blobUrl) {
        java.net.URI uri;
        try {
            uri = java.net.URI.create(blobUrl);
        } catch (IllegalArgumentException ex) {
            throw new RuntimeException("Invalid Azure Blob URL", ex);
        }
        String host = uri.getHost();
        String rawPath = uri.getRawPath();
        if (!"https".equalsIgnoreCase(uri.getScheme())
                || host == null
                || !host.toLowerCase(java.util.Locale.ROOT).endsWith(".blob.core.windows.net")
                || rawPath == null
                || !rawPath.startsWith("/")
                || rawPath.length() == 1) {
            throw new RuntimeException("Invalid Azure Blob URL");
        }
        return rawPath;
    }

    private LeasePayload buildLeasePayload(Lease lease, String contractUrl) {
        BigDecimal monthly = LeaseService.monthlyRentOf(lease);
        return new LeasePayload(
                lease.getId(),
                lease.getRenter().getUserId(),
                null,  // propertyManagerUserId — not stored on Lease; RecipientResolver falls back to tenant admins
                lease.getUnit().getUnitNumber(),
                lease.getUnit().getProperty().getNameEn(),
                lease.getStartDate() != null ? lease.getStartDate().toString() : null,
                lease.getEndDate() != null ? lease.getEndDate().toString() : null,
                monthly != null ? monthly.toPlainString() : null,
                contractUrl
        );
    }

    private LeaseDocumentDTO mapToDTO(LeaseDocument doc) {
        LeaseDocumentDTO dto = new LeaseDocumentDTO();
        dto.setId(doc.getId());
        dto.setLeaseId(doc.getLease().getId());
        dto.setDocumentUrl(doc.getDocumentUrl());
        dto.setType(doc.getType());
        dto.setCreatedAt(doc.getCreatedAt());
        dto.setReference(doc.getReference());
        dto.setLabel(switch (doc.getType()) {
            // Not "signed" while nobody has signed it yet (R3 minor 4).
            case CONTRACT -> doc.getLease() != null && (doc.getLease().getStatus() == LeaseStatus.DRAFT
                    || doc.getLease().getStatus() == LeaseStatus.PENDING_SIGNATURE) ? "Contract" : "Signed contract";
            case EXECUTED_COPY -> "Executed copy";
            case NOC -> "No objection certificate";
            case NOC_REVOKED -> "No objection certificate (revoked)";
            case PARKING_CONTRACT -> doc.getReference() == null ? "Parking contract" : "Parking contract " + doc.getReference();
            default -> doc.getType().name();
        });
        return dto;
    }
}

package com.datagami.rentaxis.domain.entity;

import jakarta.persistence.*;
import java.util.UUID;

@Entity
@Table(name = "org_settings")
public class OrgSettings extends BaseTenantEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.AUTO)
    private UUID id;

    @OneToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "landlord_org_id", insertable = false, updatable = false)
    private LandlordOrg landlordOrg;

    /**
     * The same column as {@link #landlordOrg}, writable.
     *
     * <p>{@code landlord_org_id} is NOT NULL (changeset 01) and the association
     * above is {@code insertable = false}, so nothing in this entity could supply
     * it: {@code repo.save(new OrgSettings())} INSERTed a null and came back a 409.
     * That is why the PUT below could only ever edit a row somebody else had
     * created — the create branch it appeared to have never worked. Mapping the
     * FK as a plain value alongside the read-only association is the standard way
     * to have both, and it is a column write, not a schema change: nothing is
     * added to the table, so no changeset is needed in a hotfix.</p>
     */
    @Column(name = "landlord_org_id", nullable = false)
    private UUID landlordOrgId;

    @Column(name = "default_currency")
    private String defaultCurrency = "AED";

    @Column(name = "default_locale")
    private String defaultLocale = "en";

    @Column(name = "timezone")
    private String timezone = "Asia/Dubai";

    @Column(name = "reminder_days")
    private Integer reminderDays = 30;

    @Column(name = "penalty_payment_instructions", columnDefinition = "TEXT")
    private String penaltyPaymentInstructions;

    /** Settings › Organisation: "Check the payee name on scanned cheques" (changeset 162). */
    /**
     * The office's opening hours, for office-visit meeting slots (changeset 164).
     * Null until a Company Admin sets them; {@code OrgSettingsService#getOfficeHours}
     * then answers 09:00–18:00.
     */
    @Column(name = "office_hours_start")
    private java.time.LocalTime officeHoursStart;

    @Column(name = "office_hours_end")
    private java.time.LocalTime officeHoursEnd;

    @Column(name = "payee_check_enabled", nullable = false)
    private boolean payeeCheckEnabled = false;

    /** The payee names a cheque may be made out to; the check passes on ANY of them. */
    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.JSON)
    @Column(name = "valid_payee_names", nullable = false, columnDefinition = "jsonb")
    private java.util.List<String> validPayeeNames = new java.util.ArrayList<>();

    public java.time.LocalTime getOfficeHoursStart() {
        return officeHoursStart;
    }

    public void setOfficeHoursStart(java.time.LocalTime officeHoursStart) {
        this.officeHoursStart = officeHoursStart;
    }

    public java.time.LocalTime getOfficeHoursEnd() {
        return officeHoursEnd;
    }

    public void setOfficeHoursEnd(java.time.LocalTime officeHoursEnd) {
        this.officeHoursEnd = officeHoursEnd;
    }

    /**
     * Settings › Organisation: "Contracts need accounts approval before posting" (client
     * answer #2, changeset 218). ON by default; an organisation with no settings row is ON too.
     */
    @Column(name = "contracts_need_accounts_approval", nullable = false)
    private boolean contractsNeedAccountsApproval = true;

    public boolean isContractsNeedAccountsApproval() {
        return contractsNeedAccountsApproval;
    }

    public void setContractsNeedAccountsApproval(boolean contractsNeedAccountsApproval) {
        this.contractsNeedAccountsApproval = contractsNeedAccountsApproval;
    }

    /** Review #536 r1: who last switched the approval on or off, and when (changeset 218). */
    @Column(name = "contracts_approval_changed_at")
    private java.time.Instant contractsApprovalChangedAt;

    @Column(name = "contracts_approval_changed_by")
    private UUID contractsApprovalChangedBy;

    public java.time.Instant getContractsApprovalChangedAt() {
        return contractsApprovalChangedAt;
    }

    public void setContractsApprovalChangedAt(java.time.Instant contractsApprovalChangedAt) {
        this.contractsApprovalChangedAt = contractsApprovalChangedAt;
    }

    public UUID getContractsApprovalChangedBy() {
        return contractsApprovalChangedBy;
    }

    public void setContractsApprovalChangedBy(UUID contractsApprovalChangedBy) {
        this.contractsApprovalChangedBy = contractsApprovalChangedBy;
    }

    public boolean isPayeeCheckEnabled() {
        return payeeCheckEnabled;
    }

    public void setPayeeCheckEnabled(boolean payeeCheckEnabled) {
        this.payeeCheckEnabled = payeeCheckEnabled;
    }

    public java.util.List<String> getValidPayeeNames() {
        return validPayeeNames == null ? java.util.List.of() : validPayeeNames;
    }

    public void setValidPayeeNames(java.util.List<String> validPayeeNames) {
        this.validPayeeNames = validPayeeNames == null ? new java.util.ArrayList<>() : new java.util.ArrayList<>(validPayeeNames);
    }

    // Getters and Setters
    public UUID getId() {
        return id;
    }

    public void setId(UUID id) {
        this.id = id;
    }

    public LandlordOrg getLandlordOrg() {
        return landlordOrg;
    }

    public void setLandlordOrg(LandlordOrg landlordOrg) {
        this.landlordOrg = landlordOrg;
    }

    public UUID getLandlordOrgId() {
        return landlordOrgId;
    }

    public void setLandlordOrgId(UUID landlordOrgId) {
        this.landlordOrgId = landlordOrgId;
    }

    public String getDefaultCurrency() {
        return defaultCurrency;
    }

    public void setDefaultCurrency(String defaultCurrency) {
        this.defaultCurrency = defaultCurrency;
    }

    public String getDefaultLocale() {
        return defaultLocale;
    }

    public void setDefaultLocale(String defaultLocale) {
        this.defaultLocale = defaultLocale;
    }

    public String getTimezone() {
        return timezone;
    }

    public void setTimezone(String timezone) {
        this.timezone = timezone;
    }

    public Integer getReminderDays() {
        return reminderDays;
    }

    public void setReminderDays(Integer reminderDays) {
        this.reminderDays = reminderDays;
    }

    public String getPenaltyPaymentInstructions() {
        return penaltyPaymentInstructions;
    }

    public void setPenaltyPaymentInstructions(String penaltyPaymentInstructions) {
        this.penaltyPaymentInstructions = penaltyPaymentInstructions;
    }
}

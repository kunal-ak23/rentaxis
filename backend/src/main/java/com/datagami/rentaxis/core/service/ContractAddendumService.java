package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.ContractAddendumSettings;
import com.datagami.rentaxis.domain.entity.ContractAddendumSettings.Clause;
import com.datagami.rentaxis.domain.repository.ContractAddendumSettingsRepository;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Settings › Contract addendum (client meeting 1 Dec 2026, plan items 1e and 1g).
 *
 * <p>The contract prints a fixed tenancy form (page 1), then the landlord's own
 * numbered "Additional Terms and Conditions" — the addendum — and the lease
 * schedule. Only the addendum is editable here: the form's wording follows the
 * registered tenancy contract and stays fixed. The grace clause a contract can add
 * to the addendum ("add grace clause to addendum" on the contract form) is one more
 * editable text, with {@code {start}} and {@code {end}} filled in when printed.</p>
 *
 * <p>Plain text only: every clause is HTML-escaped when the contract is rendered.
 * An organisation that never saved here, or that reset, prints the built-in terms
 * from {@code templates/contract-terms-en.html} / {@code -ar.html} exactly as
 * before. Text saved identical to the built-in text is stored as "built-in".</p>
 */
@Service
public class ContractAddendumService {

    public static final String DEFAULT_GRACE_CLAUSE_EN =
            "The grace period from {start} to {end} applies to this contract only. Any renewal will be for a term"
                    + " of twelve (12) months without a grace period, unless agreed otherwise in writing.";
    public static final String DEFAULT_GRACE_CLAUSE_AR =
            "تسري فترة السماح من {start} إلى {end} على هذا العقد فقط، ويكون أي تجديد لمدة اثني عشر (12) شهراً"
                    + " دون فترة سماح، ما لم يُتفق على خلاف ذلك كتابةً.";

    public static final int MAX_CLAUSES = 150;
    public static final int MAX_CLAUSE_LENGTH = 4000;
    public static final int MAX_GRACE_CLAUSE_LENGTH = 1000;

    /** What the settings page shows and saves. */
    public record AddendumSettings(List<Clause> clauses, String graceClauseEn, String graceClauseAr,
                                   boolean clausesCustomized, boolean graceClauseCustomized) { }

    /** Body of a save: null clauses / grace text = the built-in text. */
    public record UpdateRequest(List<Clause> clauses, String graceClauseEn, String graceClauseAr) { }

    /** What a contract prints: {@code clauses} null = the built-in partials, untouched. */
    public record ForContract(List<Clause> clauses, String graceClauseEn, String graceClauseAr) { }

    private final ContractAddendumSettingsRepository repo;
    private volatile List<Clause> defaults;

    public ContractAddendumService(ContractAddendumSettingsRepository repo) {
        this.repo = repo;
    }

    /** The built-in clauses, read from the contract's term partials. */
    public List<Clause> defaultClauses() {
        List<Clause> d = defaults;
        if (d == null) {
            Map<Integer, String> en = ContractGenerationService.extractTerms(load("templates/contract-terms-en.html"));
            Map<Integer, String> ar = ContractGenerationService.extractTerms(load("templates/contract-terms-ar.html"));
            TreeSet<Integer> keys = new TreeSet<>(en.keySet());
            keys.addAll(ar.keySet());
            List<Clause> out = new ArrayList<>();
            for (Integer k : keys) out.add(new Clause(en.getOrDefault(k, ""), ar.getOrDefault(k, "")));
            d = List.copyOf(out);
            defaults = d;
        }
        return d;
    }

    @Transactional(readOnly = true)
    public AddendumSettings get() {
        return view(repo.findByTenantId(requireTenant()).orElse(null));
    }

    @Transactional
    public AddendumSettings update(UpdateRequest body) {
        UUID tenantId = requireTenant();
        if (body == null) throw new BusinessRuleViolationException("Nothing to save.");
        List<Clause> clauses = body.clauses() == null ? null : cleanClauses(body.clauses());
        if (clauses != null && clauses.equals(defaultClauses())) clauses = null;
        String graceEn = cleanGrace(body.graceClauseEn(), "English");
        String graceAr = cleanGrace(body.graceClauseAr(), "Arabic");
        if (DEFAULT_GRACE_CLAUSE_EN.equals(graceEn)) graceEn = null;
        if (DEFAULT_GRACE_CLAUSE_AR.equals(graceAr)) graceAr = null;

        ContractAddendumSettings s = repo.findByTenantId(tenantId).orElse(null);
        if (clauses == null && graceEn == null && graceAr == null) {
            if (s != null) repo.delete(s);
            return view(null);
        }
        if (s == null) {
            s = new ContractAddendumSettings();
            s.setTenantId(tenantId);
        }
        s.setClauses(clauses);
        s.setGraceClauseEn(graceEn);
        s.setGraceClauseAr(graceAr);
        s.setUpdatedAt(Instant.now());
        return view(repo.save(s));
    }

    /** Back to the built-in text, clauses and grace clause both. */
    @Transactional
    public AddendumSettings reset() {
        repo.findByTenantId(requireTenant()).ifPresent(repo::delete);
        return view(null);
    }

    /** The wording a contract of {@code tenantId} prints. Named tenant, not the context: renders run in jobs too. */
    @Transactional(readOnly = true)
    public ForContract forContract(UUID tenantId) {
        ContractAddendumSettings s = tenantId == null ? null : repo.findByTenantId(tenantId).orElse(null);
        if (s == null) return new ForContract(null, DEFAULT_GRACE_CLAUSE_EN, DEFAULT_GRACE_CLAUSE_AR);
        return new ForContract(s.getClauses(),
                Objects.requireNonNullElse(s.getGraceClauseEn(), DEFAULT_GRACE_CLAUSE_EN),
                Objects.requireNonNullElse(s.getGraceClauseAr(), DEFAULT_GRACE_CLAUSE_AR));
    }

    private AddendumSettings view(ContractAddendumSettings s) {
        List<Clause> clauses = s == null || s.getClauses() == null ? defaultClauses() : s.getClauses();
        String en = s == null || s.getGraceClauseEn() == null ? DEFAULT_GRACE_CLAUSE_EN : s.getGraceClauseEn();
        String ar = s == null || s.getGraceClauseAr() == null ? DEFAULT_GRACE_CLAUSE_AR : s.getGraceClauseAr();
        return new AddendumSettings(clauses, en, ar,
                s != null && s.getClauses() != null,
                s != null && (s.getGraceClauseEn() != null || s.getGraceClauseAr() != null));
    }

    private static List<Clause> cleanClauses(List<Clause> in) {
        if (in.isEmpty()) {
            throw new BusinessRuleViolationException("The addendum needs at least one clause.",
                    "addendum.empty", Map.of());
        }
        if (in.size() > MAX_CLAUSES) {
            throw new BusinessRuleViolationException("The addendum can hold at most " + MAX_CLAUSES + " clauses.",
                    "addendum.tooMany", Map.of("max", MAX_CLAUSES));
        }
        List<Clause> out = new ArrayList<>(in.size());
        for (int i = 0; i < in.size(); i++) {
            Clause c = in.get(i);
            String en = plain(c == null ? null : c.en());
            String ar = plain(c == null ? null : c.ar());
            if (en.isEmpty() || ar.isEmpty()) {
                throw new BusinessRuleViolationException("Clause " + (i + 1) + " needs both its English and Arabic text.",
                        "addendum.clauseBlank", Map.of("n", i + 1));
            }
            if (en.length() > MAX_CLAUSE_LENGTH || ar.length() > MAX_CLAUSE_LENGTH) {
                throw new BusinessRuleViolationException("Clause " + (i + 1) + " is longer than "
                        + MAX_CLAUSE_LENGTH + " characters.",
                        "addendum.clauseTooLong", Map.of("n", i + 1, "max", MAX_CLAUSE_LENGTH));
            }
            out.add(new Clause(en, ar));
        }
        return List.copyOf(out);
    }

    private static String cleanGrace(String text, String language) {
        if (text == null) return null;
        String t = plain(text);
        if (t.isEmpty()) return null;
        if (t.length() > MAX_GRACE_CLAUSE_LENGTH) {
            throw new BusinessRuleViolationException("The " + language + " grace clause is longer than "
                    + MAX_GRACE_CLAUSE_LENGTH + " characters.",
                    "addendum.graceTooLong", Map.of("max", MAX_GRACE_CLAUSE_LENGTH));
        }
        if (!t.contains("{start}") || !t.contains("{end}")) {
            throw new BusinessRuleViolationException("The " + language
                    + " grace clause must contain {start} and {end}, where the dates are printed.",
                    "addendum.gracePlaceholders", Map.of());
        }
        return t;
    }

    /** Trimmed, control characters (line breaks included) turned into spaces. Escaping happens at render. */
    static String plain(String s) {
        if (s == null) return "";
        return s.replaceAll("[\\p{Cntrl}&&[^\\t]]+", " ").replace('\t', ' ').trim();
    }

    private static UUID requireTenant() {
        UUID tenantId = TenantContextHolder.getTenantId();
        if (tenantId == null) throw new IllegalArgumentException("Select an organisation first.");
        return tenantId;
    }

    private static String load(String path) {
        try {
            return new String(new ClassPathResource(path).getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to load " + path, e);
        }
    }
}

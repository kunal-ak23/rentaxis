package com.datagami.rentaxis.core.service.cutover;

import com.datagami.rentaxis.domain.entity.Renter;
import com.datagami.rentaxis.domain.repository.RenterRepository;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * S16-10 (PR #369 R1 P2-2): whether a cut-over workbook may attach a contract to a
 * renter the organisation already holds — the one rule the validator and the persist
 * phase both ask, so the renter the validator approved is the renter persist attaches.
 *
 * <p><b>Ruling 10 Dec 2026: reuse, don't refuse</b> — the portfolio import's rule since
 * #524, so the two imports agree:</p>
 * <ul>
 *   <li>exactly one renter of the organisation holds the email — compared trimmed and
 *       case-insensitive — and that renter is used, their details unchanged;</li>
 *   <li>a name on the row (the Renters sheet's Name, or the Contracts sheet's optional
 *       {@code RenterName}) that is not theirs is a warning, not a refusal: the existing
 *       renter is used and is not renamed;</li>
 *   <li>who made the renter no longer matters. A renter a DRAFT or REVERSED batch made
 *       may be reused too: the reusing batch never records the renter as its own, so
 *       discarding either batch leaves them to the other (a discard keeps any renter a
 *       lease still names).</li>
 * </ul>
 * <p>Refused only when more than one renter holds the email ({@code renters.email} is
 * not unique — a group's {@code accounts@} address): a contract is never attached to a
 * guess.</p>
 */
@Component
public class CutoverRenterMatcher {

    /**
     * @param renterId    the renter to attach, when {@code problem} is null
     * @param problem     why the existing renter may not be used, phrased for the row
     * @param nameProblem the problem is the name, not the email
     * @param warning     a fact to report beside a match that is used (the row names somebody else)
     * @param phoneMissing the matched renter has no mobile on record, so a Renters row's
     *                     phone fills it in (#454); the preview lists that as a change
     */
    public record Match(UUID renterId, String name, String problem, boolean nameProblem, String warning,
                        boolean phoneMissing) {
        public Match(UUID renterId, String name, String problem) {
            this(renterId, name, problem, false, null, false);
        }

        public Match(UUID renterId, String name, String problem, boolean nameProblem) {
            this(renterId, name, problem, nameProblem, null, false);
        }

        public Match(UUID renterId, String name, String problem, boolean nameProblem, String warning) {
            this(renterId, name, problem, nameProblem, warning, false);
        }

        public boolean reusable() {
            return problem == null;
        }
    }

    private final RenterRepository renters;

    public CutoverRenterMatcher(RenterRepository renters) {
        this.renters = renters;
    }

    /**
     * The organisation's renter for this email, or null when it has none.
     *
     * @param sheetName the name the workbook gives this renter; blank when none is given
     */
    public Match match(UUID tenantId, String email, String sheetName) {
        if (tenantId == null) throw new IllegalStateException("Renter match without a tenant");
        if (email == null || email.isBlank()) return null;
        List<Renter> held = renters.findByTenantIdAndEmailNormalised(tenantId, email.trim());
        if (held.isEmpty()) return null;
        String shown = email.trim();
        if (held.size() > 1) {
            return new Match(null, null, held.size() + " tenants of this organisation share the email '" + shown + "' ("
                    + held.stream().map(Renter::getNameEn).collect(Collectors.joining(", "))
                    + "), so the contract cannot be attached to one of them; give this tenant an email of their own.");
        }
        Renter r = held.get(0);
        boolean phoneMissing = r.getPhone() == null || r.getPhone().isBlank();
        if (sheetName != null && !sheetName.isBlank() && !sameName(r.getNameEn(), sheetName)) {
            return new Match(r.getId(), r.getNameEn(), null, false, "The email '" + shown
                    + "' belongs to the existing tenant '" + r.getNameEn() + "', so that tenant is used, not"
                    + " created again, and is not renamed. This row names '" + sheetName.trim()
                    + "': if that is somebody else, give them an email of their own.", phoneMissing);
        }
        return new Match(r.getId(), r.getNameEn(), null, false, null, phoneMissing);
    }

    /** Names compared as a person would: case, repeated spaces and surrounding blanks ignored. */
    public static boolean sameName(String a, String b) {
        return norm(a).equals(norm(b));
    }

    private static String norm(String s) {
        return s == null ? "" : s.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

}

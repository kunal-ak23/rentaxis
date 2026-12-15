package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.core.service.lease.LeaseVat;
import com.datagami.rentaxis.domain.entity.enums.ChargeBehaviour;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * What a portfolio contract's Cheques-sheet rows pay for (client report, 15 Dec 2026).
 *
 * <p>A Leases row charges rent and, beside it, a security deposit, an admin fee and a
 * parking/remote fee. Each becomes a line of the contract, and posting requires the
 * cheque grid to total every line, VAT included ({@code LeasePostingService}: Σ cheques
 * = gross). The landlord's Cheques sheet is what the renter handed over, and it does not
 * always stop at the rent: the cheques often pay the admin fee as well, and the deposit
 * too, as a cheque of its own or folded into an instalment. Before this the import
 * compared the sheet with the rent alone and refused every such contract.</p>
 *
 * <p>The rule: the sheet pays the rent (VAT on rent included) plus some of the other
 * charges, each at its gross. The charges the sheet pays get no row of their own; the
 * import generates one for each of the others, as it always did. Which charges the
 * sheet pays is read off its total — the first of {@link #ORDER} whose figures add up to
 * it exactly. A deposit the row says is paid another way (DepositPaymentMethod CASH,
 * BANK_TRANSFER, ONLINE) is never taken to be in the sheet.</p>
 *
 * <p>The rent is the typed RentAmount. A MonthlyRent keeps the rounding rule the
 * validator has always applied (PR #344 review I2): 12 cheques of 8,166.67 are a rent of
 * 98,000.04, because those are the cheques the renter wrote.</p>
 *
 * <p>When no combination adds up, the closest one is taken and {@link Match#difference()}
 * says by how much the sheet is over (positive) or short (negative).</p>
 */
final class ChequeCover {

    private ChequeCover() {
    }

    /** A charge beside the rent that the Cheques sheet may pay. */
    enum Part {
        DEPOSIT("security deposit"), ADMIN("admin fee"), PARKING("parking/remote fee");

        final String label;

        Part(String label) {
            this.label = label;
        }
    }

    /**
     * The order the combinations are tried in. Nothing first, so a sheet of rent
     * cheques reads as it always did; then the fees, which the client's sheets carry
     * most often; then the fees and the deposit; then the rest.
     */
    static final List<Set<Part>> ORDER = List.of(
            EnumSet.noneOf(Part.class),
            EnumSet.of(Part.ADMIN, Part.PARKING),
            EnumSet.of(Part.ADMIN, Part.PARKING, Part.DEPOSIT),
            EnumSet.of(Part.ADMIN),
            EnumSet.of(Part.ADMIN, Part.DEPOSIT),
            EnumSet.of(Part.DEPOSIT),
            EnumSet.of(Part.PARKING),
            EnumSet.of(Part.PARKING, Part.DEPOSIT));

    /**
     * A Leases row's money, as the persist turns it into lines.
     *
     * @param rentAmount          RentAmount as typed, or null
     * @param monthlyRent         MonthlyRent as typed, or null (one of the two is set)
     * @param depositMayBeInSheet DepositPaymentMethod blank or CHEQUE
     */
    record Terms(BigDecimal rentAmount, BigDecimal monthlyRent, long months, boolean rentVat,
                 BigDecimal deposit, boolean depositMayBeInSheet,
                 BigDecimal adminFee, boolean adminVat, BigDecimal parkingFee, boolean parkingVat) {

        static Terms rentOnly(BigDecimal rentAmount, BigDecimal monthlyRent, long months, boolean rentVat) {
            return new Terms(rentAmount, monthlyRent, months, rentVat, null, false, null, false, null, false);
        }

        /** What the renter pays for {@code part}, VAT included; zero when the row charges none. */
        BigDecimal gross(Part part) {
            return switch (part) {
                case DEPOSIT -> nz(deposit);
                case ADMIN -> nz(adminFee).add(LeaseVat.vatOfNet(nz(adminFee), adminVat, ChargeBehaviour.FEE));
                case PARKING -> nz(parkingFee).add(LeaseVat.vatOfNet(nz(parkingFee), parkingVat, ChargeBehaviour.FEE));
            };
        }

        /** The rent the typed figures give, without a sheet: RentAmount, or the MonthlyRent rule. */
        BigDecimal typedRent() {
            return rentAmount != null ? rentAmount
                    : PortfolioImportPersistService.rentFromMonthly(monthlyRent, months);
        }

        BigDecimal rentGross(BigDecimal rent) {
            return rent.add(LeaseVat.vatOfNet(rent, rentVat, ChargeBehaviour.RENT));
        }
    }

    /**
     * What the sheet was read as paying.
     *
     * @param rent       the contract's rent, net of VAT
     * @param covered    the charges the sheet's rows pay besides the rent
     * @param expected   what those rows should add up to: the rent's gross plus each covered charge's
     * @param difference Σ sheet − expected: zero when the sheet adds up; positive over, negative short
     */
    record Match(BigDecimal rent, Set<Part> covered, BigDecimal expected, BigDecimal difference) {
        boolean exact() {
            return difference.signum() == 0;
        }

        /** "rent incl. 5% VAT + admin fee + security deposit", for the sentences. */
        String basis(boolean rentVat) {
            StringBuilder s = new StringBuilder(rentVat ? "rent incl. 5% VAT" : "rent");
            for (Part p : Part.values()) {
                if (covered.contains(p)) s.append(" + ").append(p.label);
            }
            return s.toString();
        }
    }

    /** The combination the sheet's total is read as, or the closest one when none adds up. */
    static Match match(BigDecimal sheetTotal, Terms t) {
        return match(sheetTotal, t, null);
    }

    /**
     * As {@link #match(BigDecimal, Terms)}, knowing the rows' amounts (#556 review M2).
     * When nothing adds up, a deposit or fee is read as paid by the sheet only when a
     * row is of exactly its amount (admin + parking: a row of the two together counts
     * for both); otherwise the closest such reading wins and the rest is the accepted
     * difference. Rent 60,000 and a 5,000 deposit with rows of 62,600: rent, 2,600 over
     * — not the deposit in the sheet and 2,400 short.
     *
     * @param amounts the rows' amounts, or null to read the total alone
     */
    static Match match(BigDecimal sheetTotal, Terms t, List<BigDecimal> amounts) {
        Match closest = null;
        for (Set<Part> parts : ORDER) {
            if (!possible(parts, t)) continue;
            BigDecimal others = BigDecimal.ZERO;
            for (Part p : parts) others = others.add(t.gross(p));
            BigDecimal rest = sheetTotal.subtract(others);
            BigDecimal rent = rentFor(rest, t);
            if (rent != null) {
                return new Match(rent, Set.copyOf(parts), sheetTotal, BigDecimal.ZERO);
            }
            if (!rowBacked(parts, t, amounts)) continue;
            BigDecimal typed = t.typedRent();
            BigDecimal expected = t.rentGross(typed).add(others);
            Match m = new Match(typed, Set.copyOf(parts), expected, sheetTotal.subtract(expected));
            if (closest == null || m.difference().abs().compareTo(closest.difference().abs()) < 0) closest = m;
        }
        return closest;
    }

    /**
     * Whether {@code parts} can be what the sheet pays: every part is charged (a part
     * the row does not charge adds nothing, so it would only repeat a shorter
     * combination), and the deposit only when it may be paid by cheque.
     */
    private static boolean possible(Set<Part> parts, Terms t) {
        for (Part p : parts) {
            if (t.gross(p).signum() <= 0) return false;
            if (p == Part.DEPOSIT && !t.depositMayBeInSheet()) return false;
        }
        return true;
    }

    /** Whether every part has a row of exactly its amount (no amounts: not asked). */
    private static boolean rowBacked(Set<Part> parts, Terms t, List<BigDecimal> amounts) {
        if (amounts == null) return true;
        boolean both = parts.contains(Part.ADMIN) && parts.contains(Part.PARKING)
                && hasRow(amounts, t.gross(Part.ADMIN).add(t.gross(Part.PARKING)));
        for (Part p : parts) {
            if (both && p != Part.DEPOSIT) continue;
            if (!hasRow(amounts, t.gross(p))) return false;
        }
        return true;
    }

    private static boolean hasRow(List<BigDecimal> amounts, BigDecimal amount) {
        for (BigDecimal a : amounts) {
            if (a != null && a.compareTo(amount) == 0) return true;
        }
        return false;
    }

    /** The rent {@code rentGross} pays for under the row's typed figure, or null when it is not that rent. */
    private static BigDecimal rentFor(BigDecimal rentGross, Terms t) {
        if (rentGross.signum() <= 0) return null;
        if (t.rentAmount() != null) {
            return t.rentGross(t.rentAmount()).compareTo(rentGross) == 0 ? t.rentAmount() : null;
        }
        if (t.monthlyRent() == null || t.months() <= 0) return null;
        BigDecimal net = PortfolioImportPersistService.rentFromSheet(rentGross, t.rentVat());
        if (net == null) return null;
        return net.divide(BigDecimal.valueOf(t.months()), 2, RoundingMode.HALF_UP).compareTo(t.monthlyRent()) == 0
                ? net : null;
    }

    // ---- which rows pay what --------------------------------------------------

    /** What a Cheques-sheet row is taken to collect. */
    enum Kind { RENT, MIXED, DEPOSIT, FEE }

    /** A row's kind and the labels of the charges folded into it (MIXED rows only). */
    record RowCover(Kind kind, List<Part> parts) {
    }

    /**
     * Which of the sheet's rows pay the covered charges (client report, 15 Dec 2026),
     * mirroring what the cheque generator writes for a contract made on the screen:
     * a charge paid by a cheque of its own gets a DEPOSIT or FEE row, and one folded
     * into the instalments rides on them (MIXED), first instalment first.
     *
     * <ul>
     *   <li>the deposit: the earliest row of exactly the deposit's amount;</li>
     *   <li>the fees: the earliest remaining row of exactly admin + parking, else of
     *       each fee's own amount;</li>
     *   <li>anything not matched to a row of its own is folded: it is taken off the
     *       rows in date order, and each row it reaches is MIXED.</li>
     * </ul>
     *
     * @param amounts the rows' amounts, in date order
     * @return one entry per row, in the same order
     */
    static List<RowCover> allocate(List<BigDecimal> amounts, Match match, Terms t) {
        return allocate(amounts, null, null, match, t);
    }

    /**
     * As {@link #allocate(List, Match, Terms)}, with each row's date and InstallmentNo
     * (same order; either list may be null). #556 review M1: when rows of a charge's
     * amount tie on the earliest such date — a 15,000 deposit beside the first 15,000
     * rent cheque — the charge's row is the one numbered outside the rent run
     * (InstallmentNo 1 to the number of rent rows), else the first, as before.
     */
    static List<RowCover> allocate(List<BigDecimal> amounts, List<java.time.LocalDate> dates,
                                   List<Integer> installmentNos, Match match, Terms t) {
        int n = amounts.size();
        int rentRun = Math.max(0, n - match.covered().size());
        Kind[] kinds = new Kind[n];
        List<List<Part>> parts = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            kinds[i] = Kind.RENT;
            parts.add(new ArrayList<>());
        }
        BigDecimal folded = BigDecimal.ZERO;
        List<Part> foldedParts = new ArrayList<>();
        if (match.covered().contains(Part.DEPOSIT)) {
            int i = pick(amounts, dates, installmentNos, rentRun, kinds, t.gross(Part.DEPOSIT));
            if (i >= 0) {
                kinds[i] = Kind.DEPOSIT;
                parts.get(i).add(Part.DEPOSIT);
            } else {
                folded = folded.add(t.gross(Part.DEPOSIT));
                foldedParts.add(Part.DEPOSIT);
            }
        }
        boolean admin = match.covered().contains(Part.ADMIN);
        boolean parking = match.covered().contains(Part.PARKING);
        if (admin && parking) {
            int i = pick(amounts, dates, installmentNos, rentRun, kinds, t.gross(Part.ADMIN).add(t.gross(Part.PARKING)));
            if (i >= 0) {
                kinds[i] = Kind.FEE;
                parts.get(i).add(Part.ADMIN);
                parts.get(i).add(Part.PARKING);
                admin = false;
                parking = false;
            }
        }
        for (Part p : new Part[]{Part.ADMIN, Part.PARKING}) {
            if (!(p == Part.ADMIN ? admin : parking)) continue;
            int i = pick(amounts, dates, installmentNos, rentRun, kinds, t.gross(p));
            if (i >= 0) {
                kinds[i] = Kind.FEE;
                parts.get(i).add(p);
            } else {
                folded = folded.add(t.gross(p));
                foldedParts.add(p);
            }
        }
        for (int i = 0; i < n && folded.signum() > 0; i++) {
            if (kinds[i] != Kind.RENT) continue;
            kinds[i] = Kind.MIXED;
            parts.get(i).addAll(foldedParts);
            folded = folded.subtract(amounts.get(i));
        }
        List<RowCover> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) out.add(new RowCover(kinds[i], List.copyOf(parts.get(i))));
        return out;
    }

    /**
     * The row that pays a charge of {@code amount}: of the rows still RENT with exactly
     * that amount, the earliest (rows are in date order) — unless others share its
     * date, when one of those numbered outside the rent run wins. -1 when none.
     */
    private static int pick(List<BigDecimal> amounts, List<java.time.LocalDate> dates, List<Integer> installmentNos,
                            int rentRun, Kind[] kinds, BigDecimal amount) {
        int first = -1;
        for (int i = 0; i < amounts.size(); i++) {
            if (!(kinds[i] == Kind.RENT && amounts.get(i) != null && amounts.get(i).compareTo(amount) == 0)) continue;
            if (first < 0) {
                first = i;
                if (dates == null || installmentNos == null || dates.get(i) == null) return first;
            } else if (!dates.get(first).equals(dates.get(i))) {
                break;
            }
            Integer no = installmentNos.get(i);
            if (no != null && (no < 1 || no > rentRun)) return i;
        }
        return first;
    }

    // ---- the VAT columns --------------------------------------------------------

    private static final Set<String> TRUE = Set.of("true", "yes", "1");
    private static final Set<String> FALSE = Set.of("false", "no", "0");

    /** Whether a *VatApplicable cell holds something other than blank or a yes/no word. */
    static boolean notABoolean(String cell) {
        if (cell == null) return false;
        String v = cell.trim().toLowerCase(Locale.ROOT);
        return !v.isEmpty() && !TRUE.contains(v) && !FALSE.contains(v);
    }

    /** The cell's yes/no, or {@code fallback} for a blank or a value that is neither (reported apart). */
    static boolean boolOr(String cell, boolean fallback) {
        if (cell == null) return fallback;
        String v = cell.trim().toLowerCase(Locale.ROOT);
        if (TRUE.contains(v)) return true;
        if (FALSE.contains(v)) return false;
        return fallback;
    }

    /**
     * Client report, 15 Dec 2026: "RentVatApplicable should be Yes/No; '56800' was
     * ignored, so VAT on rent follows the property type (residential: no VAT)".
     *
     * @param commercial whether the row's property is COMMERCIAL, whose default is VAT
     */
    static String ignoredSentence(String header, String value, boolean commercial) {
        String what = switch (header) {
            case "RentVatApplicable" -> "VAT on rent";
            case "AdminFeeVatApplicable" -> "VAT on the admin fee";
            case "ParkingRemoteVatApplicable" -> "VAT on the parking/remote fee";
            default -> null;
        };
        String head = header + " should be Yes/No; '" + value.trim() + "' was ignored";
        if (what == null) return head + " (a security deposit never carries VAT)";
        return head + ", so " + what + " follows the property type ("
                + (commercial ? "commercial: 5% VAT" : "residential: no VAT") + ")";
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }
}

package rw.terimbere.csams.modules.membercredit;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import rw.terimbere.csams.modules.contribution.entity.Contribution;
import rw.terimbere.csams.modules.contribution.obligation.ContributionDueDates;
import rw.terimbere.csams.modules.cooperative.entity.Cooperative;
import rw.terimbere.csams.modules.ledger.entity.LedgerEntry;
import rw.terimbere.csams.modules.ledger.service.LedgerService;
import rw.terimbere.csams.shared.financial.LedgerTransactionType;
import rw.terimbere.csams.shared.utilities.MoneyUtils;

/**
 * The journal side of a contribution advance: money paid on a month above what that month needs.
 *
 * <p>The extra is held for the member as {@link CreditPurpose#ADVANCE_CONTRIBUTION} credit (a MEMBER_CREDIT_RECEIVED
 * ledger entry, never group income), and is then applied to the following month's contribution (a
 * MEMBER_CREDIT_APPLIED entry together with that month's ordinary contribution credit). Which rows receive it, and when,
 * is decided by the contribution service; this class only writes and reads the entries. Every method runs inside the
 * caller's transaction, after the caller has taken the locks it needs.
 */
@Service
@RequiredArgsConstructor
public class ContributionAdvanceService {

    private final MemberCreditEntryRepository repository;
    private final LedgerService ledgerService;
    private final Clock clock;

    /** What the member holds as advance right now (receipts less applications and reversals). */
    @Transactional(readOnly = true)
    public BigDecimal held(UUID cooperativeId, UUID memberUserId) {
        BigDecimal sum = BigDecimal.ZERO;
        for (MemberCreditEntry e : repository.findByCooperativeIdAndMemberUserIdOrderByCreatedAtAscIdAsc(cooperativeId, memberUserId)) {
            if (e.getPurpose() == CreditPurpose.ADVANCE_CONTRIBUTION) {
                sum = e.getEntryType() == CreditEntryType.RECEIVED || e.getEntryType() == CreditEntryType.APPLY_REVERSED
                        ? sum.add(e.getAmount())
                        : sum.subtract(e.getAmount());
            }
        }
        return MoneyUtils.scaleForStorage(sum.max(BigDecimal.ZERO));
    }

    /** The extra this row produced that is still recorded (its receipts not taken back). */
    @Transactional(readOnly = true)
    public BigDecimal carriedForwardFrom(UUID contributionId) {
        if (contributionId == null) {
            return MoneyUtils.scaleForStorage(BigDecimal.ZERO);
        }
        List<MemberCreditEntry> entries = repository.findBySourceContributionIdOrderByCreatedAtAscIdAsc(contributionId);
        BigDecimal sum = BigDecimal.ZERO;
        for (MemberCreditEntry e : entries) {
            if (e.getEntryType() == CreditEntryType.RECEIVED) {
                sum = sum.add(e.getAmount());
            } else if (e.getEntryType() == CreditEntryType.RECEIPT_REVERSED) {
                sum = sum.subtract(e.getAmount());
            }
        }
        return MoneyUtils.scaleForStorage(sum.max(BigDecimal.ZERO));
    }

    /** How much of this row was paid from an earlier month's advance. */
    @Transactional(readOnly = true)
    public BigDecimal broughtForwardInto(UUID contributionId) {
        if (contributionId == null) {
            return MoneyUtils.scaleForStorage(BigDecimal.ZERO);
        }
        BigDecimal sum = BigDecimal.ZERO;
        for (MemberCreditEntry e : repository.findByAppliedContributionId(contributionId)) {
            if (e.getPurpose() != CreditPurpose.ADVANCE_CONTRIBUTION) {
                continue;
            }
            if (e.getEntryType() == CreditEntryType.APPLIED) {
                sum = sum.add(e.getAmount());
            } else if (e.getEntryType() == CreditEntryType.APPLY_REVERSED) {
                sum = sum.subtract(e.getAmount());
            }
        }
        return MoneyUtils.scaleForStorage(sum.max(BigDecimal.ZERO));
    }

    /** Holds {@code amount} paid on {@code source} above what its month needs. */
    @Transactional(propagation = Propagation.MANDATORY)
    public MemberCreditEntry receive(Cooperative cooperative, Contribution source, BigDecimal amount, UUID actorId) {
        BigDecimal stored = MoneyUtils.scaleForStorage(amount);
        MoneyUtils.assertPositive(stored);
        UUID token = UUID.randomUUID(); // makes the ledger and journal keys of this entry unique
        LocalDate date = source.getPaymentDate() != null ? source.getPaymentDate() : ContributionDueDates.today(clock);
        LedgerEntry ledger = ledgerService.appendApproved(LedgerService.AppendRequest.builder()
                .cooperativeId(cooperative.getId())
                .memberUserId(source.getMemberUserId())
                .transactionType(LedgerTransactionType.MEMBER_CREDIT_RECEIVED)
                .debitAmount(BigDecimal.ZERO)
                .creditAmount(stored)
                .currency(cooperative.getCurrency())
                .transactionDate(date)
                .reference(source.getPaymentReference())
                .sourceEntityType(LedgerService.SOURCE_MEMBER_CREDIT)
                .sourceEntityId(source.getId())
                .description("Advance held: paid above the " + period(source) + " contribution, for the following month")
                .recordedBy(actorId)
                .approvedBy(actorId)
                .idempotencyKey(LedgerService.SOURCE_MEMBER_CREDIT + ":" + token + ":ADVANCE_RECEIVED:v1")
                .build());
        return repository.saveAndFlush(MemberCreditEntry.builder()
                .cooperativeId(cooperative.getId())
                .memberUserId(source.getMemberUserId())
                .entryType(CreditEntryType.RECEIVED)
                .purpose(CreditPurpose.ADVANCE_CONTRIBUTION)
                .amount(stored)
                .sourceContributionId(source.getId())
                .ledgerEntryId(ledger.getId())
                .idempotencyKey("ADVANCE-IN:" + token)
                .note("Paid above the " + period(source) + " contribution")
                .createdBy(actorId)
                .build());
    }

    /**
     * Takes back every advance receipt of {@code source} that is not taken back yet (the officer corrected that month's
     * amount). The caller has checked that the member still holds at least that much.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void reverseAll(Cooperative cooperative, Contribution source, UUID actorId) {
        List<MemberCreditEntry> entries = repository.findBySourceContributionIdOrderByCreatedAtAscIdAsc(source.getId());
        Set<UUID> reversed = new HashSet<>();
        for (MemberCreditEntry e : entries) {
            if (e.getEntryType() == CreditEntryType.RECEIPT_REVERSED && e.getReversesEntryId() != null) {
                reversed.add(e.getReversesEntryId());
            }
        }
        for (MemberCreditEntry receipt : entries) {
            if (receipt.getEntryType() != CreditEntryType.RECEIVED || reversed.contains(receipt.getId())) {
                continue;
            }
            LedgerEntry ledger = ledgerService.appendApproved(LedgerService.AppendRequest.builder()
                    .cooperativeId(cooperative.getId())
                    .memberUserId(source.getMemberUserId())
                    .transactionType(LedgerTransactionType.MEMBER_CREDIT_REVERSED)
                    .debitAmount(receipt.getAmount())
                    .creditAmount(BigDecimal.ZERO)
                    .currency(cooperative.getCurrency())
                    .transactionDate(ContributionDueDates.today(clock))
                    .sourceEntityType(LedgerService.SOURCE_MEMBER_CREDIT)
                    .sourceEntityId(source.getId())
                    .description("Advance taken back: the " + period(source) + " contribution was corrected")
                    .recordedBy(actorId)
                    .approvedBy(actorId)
                    .reversesEntryId(receipt.getLedgerEntryId())
                    .idempotencyKey(LedgerService.SOURCE_MEMBER_CREDIT + ":" + receipt.getId() + ":ADVANCE_REVERSED:v1")
                    .build());
            repository.saveAndFlush(MemberCreditEntry.builder()
                        .cooperativeId(cooperative.getId())
                    .memberUserId(source.getMemberUserId())
                    .entryType(CreditEntryType.RECEIPT_REVERSED)
                    .purpose(CreditPurpose.ADVANCE_CONTRIBUTION)
                    .amount(receipt.getAmount())
                    .sourceContributionId(source.getId())
                    .reversesEntryId(receipt.getId())
                    .ledgerEntryId(ledger.getId())
                    .createdBy(actorId)
                    .build());
        }
    }

    /**
     * Records that {@code amount} of the member's advance paid part of {@code target}. The caller has already raised the
     * target's paid amount through the ordinary contribution path (which credits the ledger for it).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public MemberCreditEntry recordApplied(
            Cooperative cooperative, String note, Contribution target, BigDecimal amount, UUID actorId) {
        BigDecimal stored = MoneyUtils.scaleForStorage(amount);
        MoneyUtils.assertPositive(stored);
        UUID token = UUID.randomUUID(); // makes the ledger and journal keys of this entry unique
        String key = "ADVANCE-OUT:" + token;
        LedgerEntry ledger = ledgerService.appendApproved(LedgerService.AppendRequest.builder()
                .cooperativeId(cooperative.getId())
                .memberUserId(target.getMemberUserId())
                .transactionType(LedgerTransactionType.MEMBER_CREDIT_APPLIED)
                .debitAmount(stored)
                .creditAmount(BigDecimal.ZERO)
                .currency(cooperative.getCurrency())
                .transactionDate(ContributionDueDates.today(clock))
                .sourceEntityType(LedgerService.SOURCE_MEMBER_CREDIT)
                .sourceEntityId(target.getId())
                .description("Advance applied to the " + period(target) + " contribution")
                .recordedBy(actorId)
                .approvedBy(actorId)
                .idempotencyKey(LedgerService.memberCreditAppliedKey(cooperative.getId(), key))
                .build());
        return repository.saveAndFlush(MemberCreditEntry.builder()
                .cooperativeId(cooperative.getId())
                .memberUserId(target.getMemberUserId())
                .entryType(CreditEntryType.APPLIED)
                .purpose(CreditPurpose.ADVANCE_CONTRIBUTION)
                .amount(stored)
                .appliedContributionId(target.getId())
                .ledgerEntryId(ledger.getId())
                .idempotencyKey(key)
                .note(note)
                .createdBy(actorId)
                .build());
    }

    /**
     * The applications made from {@code source}'s advance that are not taken back yet (identified by their note, which
     * names the month the advance came from).
     */
    @Transactional(readOnly = true)
    public List<MemberCreditEntry> openApplicationsFrom(Contribution source) {
        List<MemberCreditEntry> all = repository.findByCooperativeIdAndMemberUserIdOrderByCreatedAtAscIdAsc(
                source.getCooperativeId(), source.getMemberUserId());
        Set<UUID> undone = new HashSet<>();
        for (MemberCreditEntry e : all) {
            if (e.getEntryType() == CreditEntryType.APPLY_REVERSED && e.getReversesEntryId() != null) {
                undone.add(e.getReversesEntryId());
            }
        }
        String note = appliedNote(source);
        return all.stream()
                .filter(e -> e.getEntryType() == CreditEntryType.APPLIED
                        && e.getPurpose() == CreditPurpose.ADVANCE_CONTRIBUTION
                        && note.equals(e.getNote())
                        && !undone.contains(e.getId()))
                .toList();
    }

    /**
     * Gives an application back to the member's balance: the caller has already lowered the target month's paid amount
     * through the ordinary contribution path (which reverses that much of its ledger credit).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public MemberCreditEntry reverseApplication(Cooperative cooperative, Contribution target, MemberCreditEntry applied, UUID actorId) {
        LedgerEntry ledger = ledgerService.appendApproved(LedgerService.AppendRequest.builder()
                .cooperativeId(cooperative.getId())
                .memberUserId(target.getMemberUserId())
                .transactionType(LedgerTransactionType.MEMBER_CREDIT_RECEIVED)
                .debitAmount(BigDecimal.ZERO)
                .creditAmount(applied.getAmount())
                .currency(cooperative.getCurrency())
                .transactionDate(ContributionDueDates.today(clock))
                .sourceEntityType(LedgerService.SOURCE_MEMBER_CREDIT)
                .sourceEntityId(target.getId())
                .description("Advance taken back from the " + period(target) + " contribution (the month it came from was corrected)")
                .recordedBy(actorId)
                .approvedBy(actorId)
                .reversesEntryId(applied.getLedgerEntryId())
                .idempotencyKey(LedgerService.SOURCE_MEMBER_CREDIT + ":" + applied.getId() + ":ADVANCE_APPLY_REVERSED:v1")
                .build());
        return repository.saveAndFlush(MemberCreditEntry.builder()
                .cooperativeId(cooperative.getId())
                .memberUserId(target.getMemberUserId())
                .entryType(CreditEntryType.APPLY_REVERSED)
                .purpose(CreditPurpose.ADVANCE_CONTRIBUTION)
                .amount(applied.getAmount())
                .appliedContributionId(target.getId())
                .reversesEntryId(applied.getId())
                .ledgerEntryId(ledger.getId())
                .note("Taken back: " + applied.getNote())
                .createdBy(actorId)
                .build());
    }

    public static String appliedNote(Contribution source) {
        return "Advance from " + period(source);
    }

    /** What paid applications carried from a fine payment's extra are noted with. */
    public static String appliedNote(UUID finePaymentId) {
        return "Advance from fine payment " + finePaymentId;
    }

    /** Holds {@code amount} of a fine payment that was above what the fine still owed. */
    @Transactional(propagation = Propagation.MANDATORY)
    public MemberCreditEntry receiveFromFinePayment(
            Cooperative cooperative,
            UUID memberUserId,
            UUID finePaymentId,
            LocalDate paymentDate,
            String reference,
            BigDecimal amount,
            UUID actorId) {
        BigDecimal stored = MoneyUtils.scaleForStorage(amount);
        MoneyUtils.assertPositive(stored);
        LedgerEntry ledger = ledgerService.appendApproved(LedgerService.AppendRequest.builder()
                .cooperativeId(cooperative.getId())
                .memberUserId(memberUserId)
                .transactionType(LedgerTransactionType.MEMBER_CREDIT_RECEIVED)
                .debitAmount(BigDecimal.ZERO)
                .creditAmount(stored)
                .currency(cooperative.getCurrency())
                .transactionDate(paymentDate != null ? paymentDate : ContributionDueDates.today(clock))
                .reference(reference)
                .sourceEntityType(LedgerService.SOURCE_MEMBER_CREDIT)
                .sourceEntityId(finePaymentId)
                .description("Advance held: fine payment above what the fine owed, for the next contribution")
                .recordedBy(actorId)
                .approvedBy(actorId)
                .idempotencyKey(LedgerService.SOURCE_MEMBER_CREDIT + ":" + finePaymentId + ":FINE_ADVANCE_RECEIVED:v1")
                .build());
        return repository.saveAndFlush(MemberCreditEntry.builder()
                .cooperativeId(cooperative.getId())
                .memberUserId(memberUserId)
                .entryType(CreditEntryType.RECEIVED)
                .purpose(CreditPurpose.ADVANCE_CONTRIBUTION)
                .amount(stored)
                .sourceFinePaymentId(finePaymentId)
                .ledgerEntryId(ledger.getId())
                .idempotencyKey("ADVANCE-FINE:" + finePaymentId)
                .note("Fine payment above what the fine owed")
                .createdBy(actorId)
                .build());
    }

    public static String period(Contribution c) {
        return c.getYear() + "-" + String.format(Locale.ROOT, "%02d", c.getMonth());
    }
}

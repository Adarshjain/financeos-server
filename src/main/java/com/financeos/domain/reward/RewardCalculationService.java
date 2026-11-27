package com.financeos.domain.reward;

import com.financeos.core.observability.Ops;
import com.financeos.core.observability.Timing;
import com.financeos.api.reward.dto.RewardLineResponse;
import com.financeos.api.reward.dto.RewardReportResponse;
import com.financeos.api.reward.dto.RewardTotalResponse;
import com.financeos.core.exception.ResourceNotFoundException;
import com.financeos.core.exception.ValidationException;
import com.financeos.core.security.UserContext;
import com.financeos.core.time.AppTime;
import com.financeos.domain.account.Account;
import com.financeos.domain.account.AccountRepository;
import com.financeos.domain.account.AccountType;
import com.financeos.domain.account.card.Cardholder;
import com.financeos.domain.account.card.CardholderRepository;
import com.financeos.domain.account.cycle.BillingCycles;
import com.financeos.domain.statement.Statement;
import com.financeos.domain.statement.StatementRepository;
import com.financeos.domain.transaction.Transaction;
import com.financeos.domain.transaction.TransactionChannel;
import com.financeos.domain.transaction.TransactionRepository;
import com.financeos.domain.transaction.TransactionType;
import com.financeos.domain.transaction.link.LinkType;
import com.financeos.domain.transaction.link.TransactionLink;
import com.financeos.domain.transaction.link.TransactionLinkMember;
import com.financeos.domain.transaction.link.TransactionLinkRepository;

import com.financeos.core.observability.Events;
import net.logstash.logback.argument.StructuredArguments;
import lombok.extern.slf4j.Slf4j;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Pure compute-on-read rewards calculator. No persisted reward state: every request
 * re-evaluates the account's rules over the transactions, so edits, refund links and
 * rule changes are always reflected.
 *
 * Correctness invariant: caps are evaluated over FULL cap windows intersecting the
 * requested display range (a filter starting mid-month must still see the cap headroom
 * consumed earlier in that month). Only lines whose effective date falls inside the
 * display range are summed into the report.
 */
@Service
@Slf4j
public class RewardCalculationService {

    private static final Set<LinkType> NEVER_EARN_LINK_TYPES =
            Set.of(LinkType.TRANSFER, LinkType.CC_PAYMENT, LinkType.REVERSAL);

    static final String UNIT_RUPEES = "RUPEES";
    private static final LocalDate NO_DATE = LocalDate.MIN;
    static final String UNIT_POINTS = "POINTS";
    /** Label of the counter / breakdown row for spend that cannot be tied to a cardholder. */
    static final String UNATTRIBUTED_LABEL = "Unattributed";

    private final RewardRuleRepository rewardRuleRepository;
    private final RewardRuleService rewardRuleService;
    private final RewardMilestoneRepository rewardMilestoneRepository;
    private final RewardMilestoneService rewardMilestoneService;
    private final TransactionRepository transactionRepository;
    private final TransactionLinkRepository transactionLinkRepository;
    private final StatementRepository statementRepository;
    private final AccountRepository accountRepository;
    private final CardholderRepository cardholderRepository;

    public RewardCalculationService(RewardRuleRepository rewardRuleRepository,
                                    RewardRuleService rewardRuleService,
                                    RewardMilestoneRepository rewardMilestoneRepository,
                                    RewardMilestoneService rewardMilestoneService,
                                    TransactionRepository transactionRepository,
                                    TransactionLinkRepository transactionLinkRepository,
                                    StatementRepository statementRepository,
                                    AccountRepository accountRepository,
                                    CardholderRepository cardholderRepository) {
        this.rewardRuleRepository = rewardRuleRepository;
        this.rewardRuleService = rewardRuleService;
        this.rewardMilestoneRepository = rewardMilestoneRepository;
        this.rewardMilestoneService = rewardMilestoneService;
        this.transactionRepository = transactionRepository;
        this.transactionLinkRepository = transactionLinkRepository;
        this.statementRepository = statementRepository;
        this.accountRepository = accountRepository;
        this.cardholderRepository = cardholderRepository;
    }

    // ---------- public API ----------

    @Transactional(readOnly = true)
    public RewardReportResponse report(UUID accountId, LocalDate from, LocalDate to) {
        long startMs = System.currentTimeMillis();
        Evaluation eval = evaluate(accountId, from, to, true, "manual");
        RewardReportResponse response = Timing.call(Ops.REWARDS_BUILD_REPORT, () -> buildReport(eval, from, to)).withWindow(from, to, false, false);
        long durationMs = System.currentTimeMillis() - startMs;

        log.info("Reward report viewed: cardId={}, durationMs={}", accountId, durationMs,
                StructuredArguments.keyValue("event", Events.REWARD_REPORT_VIEWED),
                StructuredArguments.keyValue("cardId", accountId != null ? accountId.toString() : ""),
                StructuredArguments.keyValue("cycleStart", from != null ? from.toString() : ""),
                StructuredArguments.keyValue("cycleEnd", to != null ? to.toString() : ""),
                StructuredArguments.keyValue("txnCount", eval.lines.size()),
                StructuredArguments.keyValue("durationMs", durationMs));

        return response;
    }

    /**
     * {@link #report} over the card's current reward year (anniversary year, calendar year when it has no
     * anniversary), the same window {@link #totals()} reports for it; the response says which window it used.
     */
    @Transactional(readOnly = true)
    public RewardReportResponse reportForCurrentRewardYear(UUID accountId) {
        Account account = accountRepository.findById(accountId)
                .orElseThrow(() -> new ResourceNotFoundException("Account", accountId));
        RewardYear year = currentRewardYear(account, AppTime.today());
        Evaluation eval = evaluate(account, year.from(), year.to(), true, "manual");
        return Timing.call(Ops.REWARDS_BUILD_REPORT, () -> buildReport(eval, year.from(), year.to())).withWindow(year.from(), year.to(), true, year.fallback());
    }

    private record RewardYear(LocalDate from, LocalDate to, boolean fallback) {
    }

    private static RewardYear currentRewardYear(Account card, LocalDate today) {
        LocalDate anniversary = card.getRewardAnniversaryDate();
        if (anniversary == null) {
            return new RewardYear(LocalDate.of(today.getYear(), 1, 1), LocalDate.of(today.getYear(), 12, 31), true);
        }
        LocalDate from = anniversaryOnYear(anniversary, today.getYear());
        if (from.isAfter(today)) {
            from = anniversaryOnYear(anniversary, today.getYear() - 1);
        }
        return new RewardYear(from, anniversaryOnYear(anniversary, from.getYear() + 1).minusDays(1), false);
    }

    /**
     * Every credit card's total, then every other account of the user that has at least one reward
     * rule, for its current anniversary year (calendar year when it has no anniversary), using the
     * same report math as {@link #report}.
     */
    @Transactional(readOnly = true)
    public List<RewardTotalResponse> totals() {
        LocalDate today = AppTime.today();
        UUID userId = UserContext.getCurrentUserId();
        List<Account> cards = new ArrayList<>(accountRepository.findByUserIdAndType(userId, AccountType.credit_card));
        // Other accounts with reward rules: one query for the ids (scoped to the user) and one for the accounts,
        // re-filtered to the user so a stray id can never surface another user's account.
        Set<UUID> cardIdSet = cards.stream().map(Account::getId).collect(Collectors.toSet());
        List<UUID> otherRuleIds = rewardRuleRepository.findDistinctAccountIdsByUserId(userId).stream()
                .filter(id -> !cardIdSet.contains(id)).toList();
        if (!otherRuleIds.isEmpty()) {
            accountRepository.findAllById(otherRuleIds).stream()
                    .filter(a -> a.getUser() != null && userId.equals(a.getUser().getId()))
                    .sorted(Comparator.comparing(a -> String.valueOf(a.getName()), String.CASE_INSENSITIVE_ORDER))
                    .forEach(cards::add);
        }
        if (cards.isEmpty()) {
            return List.of();
        }
        // One query per kind of input for all cards (the per-card report() pays them card by card, which
        // is a remote round trip each); every card then runs through the same prepare/run/buildReport path.
        List<UUID> cardIds = cards.stream().map(Account::getId).toList();
        Map<UUID, List<RewardRule>> rulesByCard = rewardRuleRepository.findByAccountIdInOrderByPriorityDesc(cardIds).stream()
                .collect(Collectors.groupingBy(r -> r.getAccount().getId()));
        Map<UUID, List<RewardMilestone>> milestonesByCard = rewardMilestoneRepository
                .findByAccountIdInOrderByCreatedAtAsc(cardIds).stream()
                .collect(Collectors.groupingBy(m -> m.getAccount().getId()));
        Map<UUID, List<Cardholder>> cardholdersByCard = cardholderRepository == null ? Map.of()
                : cardholderRepository.findByAccountIdIn(cardIds).stream()
                        .collect(Collectors.groupingBy(ch -> ch.getAccount().getId()));
        Map<UUID, List<Statement>> statementsByCard = statementRepository
                .findByAccountIdInOrderByPeriodEndDescNullsLast(cardIds).stream()
                .collect(Collectors.groupingBy(st -> st.getAccount().getId()));

        record Planned(Account card, LocalDate from, LocalDate to, boolean fallback, Evaluation eval) {
        }
        List<Planned> planned = new ArrayList<>();
        for (Account card : cards) {
            RewardYear year = currentRewardYear(card, today);
            LocalDate from = year.from();
            LocalDate to = year.to();
            boolean fallback = year.fallback();
            Evaluation eval = Timing.call(Ops.REWARDS_PREPARE, () -> prepare(new CardInputs(card,
                    rulesByCard.getOrDefault(card.getId(), List.of()),
                    milestonesByCard.getOrDefault(card.getId(), List.of()),
                    cardholdersByCard.getOrDefault(card.getId(), List.of()),
                    statementsByCard.getOrDefault(card.getId(), List.of())), from, to));
            planned.add(new Planned(card, from, to, fallback, eval));
        }

        // A card with neither a usable rule nor a milestone earns nothing whatever its transactions are,
        // so its transactions are not loaded (its report summary is the zero summary either way).
        List<Planned> needTxns = planned.stream()
                .filter(p -> !p.eval().rules.isEmpty() || !p.eval().milestones.isEmpty())
                .toList();
        Map<UUID, List<Transaction>> txnsByCard = new HashMap<>();
        if (!needTxns.isEmpty()) {
            LocalDate minFrom = needTxns.stream().map(p -> p.eval().expandedFrom).min(Comparator.naturalOrder()).orElseThrow();
            LocalDate maxTo = needTxns.stream().map(p -> p.eval().expandedTo).max(Comparator.naturalOrder()).orElseThrow();
            Map<UUID, Planned> byCard = new HashMap<>();
            needTxns.forEach(p -> byCard.put(p.card().getId(), p));
            for (Transaction txn : Timing.call(Ops.REWARDS_LOAD_TRANSACTIONS, () -> transactionRepository.findForRewardEvaluationIn(byCard.keySet(), minFrom, maxTo))) {
                Planned p = byCard.get(txn.getAccount().getId());
                LocalDate effective = effectiveDate(txn);
                if (p != null && !effective.isBefore(p.eval().expandedFrom) && !effective.isAfter(p.eval().expandedTo)) {
                    txnsByCard.computeIfAbsent(p.card().getId(), k -> new ArrayList<>()).add(txn);
                }
            }
            txnsByCard.replaceAll((k, v) -> sortedForEvaluation(v));
        }
        List<UUID> allTxnIds = txnsByCard.values().stream().flatMap(List::stream).map(Transaction::getId).toList();
        LinkEffects links = allTxnIds.isEmpty() ? new LinkEffects(Map.of(), Set.of()) : Timing.call(Ops.REWARDS_LOAD_LINKS, () -> loadLinkEffects(allTxnIds));

        List<RewardTotalResponse> totals = new ArrayList<>();
        for (Planned p : planned) {
            run(p.eval(), txnsByCard.getOrDefault(p.card().getId(), List.of()), links);
            List<Map.Entry<RewardReportResponse.MilestoneStatus, LocalDate>> ms =
                    evaluateMilestonesWithAchievedOn(p.eval(), p.from(), p.to());
            RewardReportResponse.Summary summary = Timing.call(Ops.REWARDS_BUILD_REPORT, () -> buildReport(p.eval(), p.from(), p.to())).summary();
            totals.add(new RewardTotalResponse(p.card().getId(), p.from(), p.to(), p.fallback(),
                    summary.points(), summary.grossValueInr(), p.card().getPointValueInr(),
                    summary.milestonesPts(), summary.milestonesInr(),
                    nearestCap(p.eval(), today),
                    nextMilestone(ms, today), lastMet(ms, p.from(), p.to().isAfter(today) ? today : p.to())));
        }
        return totals;
    }

    /**
     * The period cap closest to exhaustion in its window containing {@code today}, from the already-run
     * evaluation (no queries). A shared bucket counts once; a per-cardholder cap uses its fullest cardholder.
     */
    private RewardTotalResponse.NearestCap nearestCap(Evaluation eval, LocalDate today) {
        Map<String, RewardRule> ruleByOwner = new LinkedHashMap<>();
        for (RewardRule rule : eval.rules) {
            if (rule.hasPeriodCap() && rule.isActiveOn(today)) {
                ruleByOwner.putIfAbsent(capOwner(rule), rule);
            }
        }
        RewardTotalResponse.NearestCap best = null;
        BigDecimal bestRatio = null;
        for (RewardRule rule : ruleByOwner.values()) {
            BigDecimal cap = effectiveCap(rule);
            if (cap == null || cap.signum() <= 0) {
                continue;
            }
            Window window = windowContaining(effectiveCapWindow(rule), today, eval, false);
            BigDecimal used = BigDecimal.ZERO;
            for (Map.Entry<CounterKey, BigDecimal> e : eval.capUsed.entrySet()) {
                if (capOwner(rule).equals(e.getKey().owner()) && window.start().equals(e.getKey().windowStart())
                        && e.getValue().compareTo(used) > 0) {
                    used = e.getValue();
                }
            }
            BigDecimal ratio = used.divide(cap, 6, RoundingMode.HALF_UP).min(BigDecimal.ONE);
            boolean better = best == null || ratio.compareTo(bestRatio) > 0
                    || (ratio.compareTo(bestRatio) == 0 && window.end().isBefore(best.windowEnd()));
            if (better) {
                String label = rule.getCapBucket() != null ? rule.getCapBucket().getName() : rule.getName();
                best = new RewardTotalResponse.NearestCap(label, used, cap, unitOf(rule), window.end());
                bestRatio = ratio;
            }
        }
        return best;
    }

    private RewardTotalResponse.NextMilestone nextMilestone(
            List<Map.Entry<RewardReportResponse.MilestoneStatus, LocalDate>> statuses, LocalDate today) {
        RewardReportResponse.MilestoneStatus best = null;
        BigDecimal bestRatio = null;
        for (Map.Entry<RewardReportResponse.MilestoneStatus, LocalDate> entry : statuses) {
            RewardReportResponse.MilestoneStatus s = entry.getKey();
            if (s.achieved() || s.windowEnd().isBefore(today) || s.threshold() == null || s.threshold().signum() <= 0) {
                continue;
            }
            BigDecimal ratio = s.progress().divide(s.threshold(), 6, RoundingMode.HALF_UP);
            if (best == null || ratio.compareTo(bestRatio) > 0
                    || (ratio.compareTo(bestRatio) == 0 && s.windowEnd().isBefore(best.windowEnd()))) {
                best = s;
                bestRatio = ratio;
            }
        }
        return best == null ? null : new RewardTotalResponse.NextMilestone(
                best.name(), best.progress(), best.threshold(), best.basis(), best.windowEnd());
    }

    private RewardTotalResponse.LastMet lastMet(
            List<Map.Entry<RewardReportResponse.MilestoneStatus, LocalDate>> statuses, LocalDate from, LocalDate until) {
        RewardTotalResponse.LastMet last = null;
        for (Map.Entry<RewardReportResponse.MilestoneStatus, LocalDate> e : statuses) {
            if (!NO_DATE.equals(e.getValue()) && !e.getValue().isBefore(from) && !e.getValue().isAfter(until) && (last == null || e.getValue().isAfter(last.achievedOn()))) {
                last = new RewardTotalResponse.LastMet(e.getKey().name(), e.getValue());
            }
        }
        return last;
    }

    @Transactional(readOnly = true)
    public List<RewardLineResponse> lines(UUID accountId, LocalDate from, LocalDate to, UUID ruleId) {
        // Lines never use milestone results — skip their loading and window expansion
        // (a CALENDAR_YEAR milestone would otherwise force a whole-year fetch per page click).
        Evaluation eval = evaluate(accountId, from, to, false);
        return eval.lines.stream()
                .filter(l -> !l.effectiveDate().isBefore(from) && !l.effectiveDate().isAfter(to))
                .filter(l -> ruleId == null || ruleId.equals(l.ruleId()))
                .sorted(Comparator.comparing(RewardLineResponse::effectiveDate).reversed()
                        .thenComparing(l -> l.transactionId().toString()))
                .toList();
    }

    /**
     * One reward line plus the per-transaction facts the report datasources need.
     * A transaction can produce several lines (one EXCLUSIVE + any ADDITIVE); only its first
     * line is {@code primary}, and once-per-transaction measures must be read off that line
     * so sums never double-count spend.
     */
    public record ReportLine(
            RewardLineResponse line,
            boolean primary,
            /** False for transfer/payment legs, excluded and fully refunded transactions. */
            boolean eligible,
            /** Eligible spend net of refunds (the summary's basisSpend); zero when not eligible. */
            BigDecimal spend,
            @Nullable BigDecimal instantDiscount,
            @Nullable BigDecimal convenienceFee,
            /** Category names of the transaction, sorted; empty when uncategorised. */
            List<String> categories,
            LocalDate cycleStart,
            LocalDate cycleEnd,
            LocalDate rewardYearStart,
            LocalDate rewardYearEnd) {
    }

    /**
     * Usage of one period cap (a rule's own cap, or a shared bucket) in one window, per
     * cardholder when the cap counts per cardholder. Only windows with usage exist.
     */
    public record CapUsage(
            @Nullable UUID ruleId,
            @Nullable UUID bucketId,
            @Nullable String bucketName,
            String ruleName,
            CapWindow window,
            LocalDate windowStart,
            LocalDate windowEnd,
            boolean cycleFallback,
            @Nullable UUID cardholderId,
            @Nullable String cardholderLabel,
            String unit,
            BigDecimal cap,
            BigDecimal used) {
    }

    /** Reward lines with effective date inside [from, to], enriched for reporting. */
    @Transactional(readOnly = true)
    public List<ReportLine> reportLines(UUID accountId, LocalDate from, LocalDate to) {
        return reportLines(evaluate(accountId, from, to, false, "report"), from, to);
    }

    /** {@link #reportLines(UUID, LocalDate, LocalDate)} over an evaluation the caller already ran. */
    List<ReportLine> reportLines(Evaluation eval, LocalDate from, LocalDate to) {
        Map<UUID, EligibleTxn> eligibleById = new HashMap<>();
        for (EligibleTxn e : eval.eligible) {
            eligibleById.putIfAbsent(e.id(), e);
        }
        Set<UUID> seen = new HashSet<>();
        List<ReportLine> out = new ArrayList<>();
        for (RewardLineResponse l : eval.lines) {
            if (l.effectiveDate().isBefore(from) || l.effectiveDate().isAfter(to)) {
                continue;
            }
            boolean primary = seen.add(l.transactionId());
            EligibleTxn e = eligibleById.get(l.transactionId());
            Transaction txn = eval.txnById.get(l.transactionId());
            List<String> categories = txn == null || txn.getTags() == null ? List.of()
                    : txn.getTags().stream()
                            .map(tc -> tc.getTag().getName())
                            .filter(Objects::nonNull)
                            .distinct()
                            .sorted(String.CASE_INSENSITIVE_ORDER)
                            .toList();
            Window cycle = windowContaining(CapWindow.STATEMENT_CYCLE, l.effectiveDate(), eval, false);
            Window year = windowContaining(CapWindow.ANNIVERSARY_YEAR, l.effectiveDate(), eval, false);
            out.add(new ReportLine(l, primary, e != null,
                    e != null ? e.basis() : BigDecimal.ZERO,
                    e != null ? e.instantDiscount() : null,
                    e != null ? e.convenienceFee() : null,
                    categories, cycle.start(), cycle.end(), year.start(), year.end()));
        }
        return out;
    }

    /** Every milestone window status intersecting [from, to] (same windows the Rewards page shows). */
    @Transactional(readOnly = true)
    public List<RewardReportResponse.MilestoneStatus> milestoneStatuses(UUID accountId, LocalDate from, LocalDate to) {
        Evaluation eval = evaluate(accountId, from, to, true, "report");
        return evaluateMilestones(eval, from, to);
    }

    /** Milestone statuses and cap usage for the windows containing {@code today}, from ONE evaluation (the daily alert pass). */
    public record AlertSnapshot(List<RewardReportResponse.MilestoneStatus> milestones, List<CapUsage> caps) {
    }

    @Transactional(readOnly = true)
    public AlertSnapshot alertSnapshot(UUID accountId, LocalDate today) {
        Evaluation eval = evaluate(accountId, today, today, true, "alerts");
        return new AlertSnapshot(evaluateMilestones(eval, today, today), capUsageFrom(eval, today, today));
    }

    /** Period-cap usage per window intersecting [from, to], ordered by window then cap name. */
    @Transactional(readOnly = true)
    public List<CapUsage> capUsage(UUID accountId, LocalDate from, LocalDate to) {
        return capUsageFrom(evaluate(accountId, from, to, false, "report"), from, to);
    }

    private List<CapUsage> capUsageFrom(Evaluation eval, LocalDate from, LocalDate to) {
        Map<String, RewardRule> ruleByOwner = new LinkedHashMap<>();
        for (RewardRule rule : eval.rules) {
            if (rule.hasPeriodCap()) {
                ruleByOwner.putIfAbsent(capOwner(rule), rule);
            }
        }
        List<CapUsage> out = new ArrayList<>();
        for (Map.Entry<CounterKey, BigDecimal> entry : eval.capUsed.entrySet()) {
            RewardRule rule = ruleByOwner.get(entry.getKey().owner());
            if (rule == null) {
                continue;
            }
            Window window = windowContaining(effectiveCapWindow(rule), entry.getKey().windowStart(), eval, false);
            if (window.end().isBefore(from) || window.start().isAfter(to)) {
                continue;
            }
            UUID cardholderId = entry.getKey().cardholderId();
            boolean bucket = rule.getCapBucket() != null;
            out.add(new CapUsage(
                    bucket ? null : rule.getId(),
                    bucket ? rule.getCapBucket().getId() : null,
                    bucket ? rule.getCapBucket().getName() : null,
                    rule.getName(),
                    effectiveCapWindow(rule), window.start(), window.end(), window.cycleFallback(),
                    cardholderId,
                    cardholderId != null ? eval.cardholderLabels.getOrDefault(cardholderId, "Cardholder") : null,
                    unitOf(rule), effectiveCap(rule), entry.getValue()));
        }
        out.sort(Comparator.comparing(CapUsage::windowStart)
                .thenComparing(c -> c.bucketName() != null ? c.bucketName() : c.ruleName())
                .thenComparing(c -> c.cardholderLabel() != null ? c.cardholderLabel() : ""));
        return out;
    }

    // ---------- evaluation ----------

    record Window(LocalDate start, LocalDate end, boolean cycleFallback) {
    }

    record CounterKey(String owner, UUID cardholderId, LocalDate windowStart) {
    }

    record MilestoneWithEligibility(RewardMilestone milestone, MilestoneEligibility eligibility) {
    }

    static final class Evaluation {
        final List<RewardRule> rules;
        final List<MilestoneWithEligibility> milestones;
        final List<RewardLineResponse> lines = new ArrayList<>();
        /** capKey (owner, cardholderId, windowStart) -> used amount in the rule's output unit. */
        final Map<CounterKey, BigDecimal> capUsed = new HashMap<>();
        /** tiered rules: (ruleId, cardholderId, tierWindowStart) -> running matched basis in the window. */
        final Map<CounterKey, BigDecimal> tierProgress = new HashMap<>();
        /** parsed tier schedules per tiered rule. */
        final Map<UUID, List<RewardTier>> tierSchedules = new HashMap<>();
        /** eligible debit txn id -> netted basis, display-range membership decided later. */
        final List<EligibleTxn> eligible = new ArrayList<>();
        final Map<UUID, String> cardholderLabels = new HashMap<>();
        /**
         * Every cardholder on the account, open AND closed.
         */
        List<Cardholder> allCardholders = List.of();
        int cardholderCount = 0;
        /**
         * Distinct transactions whose missing attribution affected a cardholder-scoped decision.
         */
        final Set<UUID> perCardAttributionIncompleteTxnIds = new HashSet<>();
        /** Scratch flag for the transaction currently being evaluated; collected by evaluateTransaction. */
        boolean currentTxnAttributionIncomplete = false;
        boolean cycleFallback = false;
        boolean anniversaryFallback = false;
        /** The card's billing cycles (statements, projected between and after them). */
        BillingCycles cycles = BillingCycles.fromStatements(List.of());
        LocalDate anniversaryDate;
        /** Unit stamped on zero lines: the card's default reward type. */
        String zeroLineUnit = UNIT_RUPEES;
        @Nullable BigDecimal pointValueInr;
        /** Evaluated debit transactions by id (report enrichment reads their categories). */
        final Map<UUID, Transaction> txnById = new HashMap<>();
        UUID primaryCardholderId;
        UUID soleCardholderId;
        /** The transaction range the evaluation needs (display range widened to full cap/tier/milestone windows). */
        LocalDate expandedFrom;
        LocalDate expandedTo;

        Evaluation(List<RewardRule> rules, List<MilestoneWithEligibility> milestones) {
            this.rules = rules;
            this.milestones = milestones;
        }
    }

    private record EligibleTxn(UUID id, LocalDate effectiveDate, BigDecimal basis,
                               BigDecimal instantDiscount, BigDecimal convenienceFee,
                               BigDecimal amount, String mcc, Set<UUID> categoryIds,
                               UUID cardholderId) {
    }

    // ---------- predicate input abstraction ----------

    record TxnFacts(
            LocalDate date,
            LocalDate effectiveDate,
            BigDecimal amount,
            BigDecimal basis,
            /** Labeled surcharge inside {@code amount}; null when none was recorded. */
            BigDecimal convenienceFee,
            String mcc,
            TransactionChannel channel,
            Set<UUID> categoryIds,
            String description,
            String sourcedDescription,
            boolean isEmi,
            boolean isIntl,
            UUID cardholderId) {

        static TxnFacts from(Transaction txn, BigDecimal basis, LocalDate effectiveDate) {
            Set<UUID> catIds = txn.getTags() != null ? txn.getTags().stream()
                    .map(tc -> tc.getTag().getId())
                    .collect(Collectors.toSet()) : Set.of();
            UUID cardholderId = (txn.getCard() != null && txn.getCard().getCardholder() != null)
                    ? txn.getCard().getCardholder().getId()
                    : null;
            return new TxnFacts(
                    txn.getDate(),
                    effectiveDate,
                    txn.getAmount(),
                    basis,
                    txn.getConvenienceFee(),
                    txn.getMcc(),
                    txn.getChannel(),
                    catIds,
                    txn.getDescription(),
                    txn.getSourcedDescription(),
                    Boolean.TRUE.equals(txn.getIsEmi()),
                    Boolean.TRUE.equals(txn.getIsInternational()),
                    cardholderId);
        }
    }

    record TxnRuleResolution(
            RewardRule rule,
            BigDecimal earned,
            RewardLineReason reason,
            BigDecimal basis) {
    }

    Evaluation evaluate(UUID accountId, LocalDate from, LocalDate to, boolean includeMilestones) {
        return evaluate(accountId, from, to, includeMilestones, "manual");
    }

    Evaluation evaluate(UUID accountId, LocalDate from, LocalDate to, boolean includeMilestones, String trigger) {
        Account account = accountRepository.findById(accountId)
                .orElseThrow(() -> new ResourceNotFoundException("Account", accountId));
        return evaluate(account, from, to, includeMilestones, trigger);
    }

    /** Same as the id variant for a caller that already holds the account (no per-card lookup); ownership is still checked. */
    Evaluation evaluate(Account account, LocalDate from, LocalDate to, boolean includeMilestones, String trigger) {
        long startMs = System.currentTimeMillis();
        if (from == null || to == null || from.isAfter(to)) {
            throw new ValidationException("A valid from/to date range is required.");
        }
        UUID currentSessionUserId = UserContext.getCurrentUserId();
        if (!account.getUser().getId().equals(currentSessionUserId)) {
            throw new ValidationException("You do not have permission to view rewards for this account.");
        }
        UUID accountId = account.getId();

        CardInputs inputs = Timing.call(Ops.REWARDS_LOAD_INPUTS, () -> new CardInputs(account,
                rewardRuleRepository.findByAccountIdOrderByPriorityDesc(accountId),
                includeMilestones ? rewardMilestoneRepository.findByAccountIdOrderByCreatedAtAsc(accountId) : List.of(),
                cardholderRepository != null ? cardholderRepository.findByAccountId(accountId) : List.of(),
                statementRepository.findByAccountIdOrderByPeriodEndDescNullsLast(accountId)));
        Evaluation eval = Timing.call(Ops.REWARDS_PREPARE, () -> prepare(inputs, from, to));
        List<Transaction> transactions = Timing.call(Ops.REWARDS_LOAD_TRANSACTIONS, () -> transactionRepository.findForRewardEvaluation(
                accountId, eval.expandedFrom, eval.expandedTo));
        run(eval, transactions);
        logRecompute(eval, accountId, from, to, trigger, startMs);
        return eval;
    }

    /** Everything evaluating one card reads besides its transactions, so a batch can load it for many cards at once. */
    record CardInputs(Account account, List<RewardRule> rules, List<RewardMilestone> milestones,
                              List<Cardholder> cardholders, List<Statement> statements) {
    }

    /** {@link #prepare} for a caller that loaded the card's inputs in bulk (the tracker batch); runs no query. */
    Evaluation prepareEvaluation(CardInputs inputs, LocalDate from, LocalDate to) {
        return Timing.call(Ops.REWARDS_PREPARE, () -> prepare(inputs, from, to));
    }

    /** Loads the card's transactions for the evaluation's expanded range (one query) and runs the rules over them. */
    void runEvaluation(Evaluation eval, UUID accountId) {
        List<Transaction> transactions = Timing.call(Ops.REWARDS_LOAD_TRANSACTIONS, () -> transactionRepository.findForRewardEvaluation(
                accountId, eval.expandedFrom, eval.expandedTo));
        run(eval, transactions);
    }

    /** Builds the evaluation up to the transaction range it needs; runs no query. */
    private Evaluation prepare(CardInputs inputs, LocalDate from, LocalDate to) {
        Account account = inputs.account();
        List<RewardRule> rules = inputs.rules();
        // Only milestones whose active range intersects the display range matter here.
        List<MilestoneWithEligibility> milestones = inputs.milestones().stream()
                .filter(m -> (m.getActiveFrom() == null || !m.getActiveFrom().isAfter(to))
                        && (m.getActiveTo() == null || m.getActiveTo().isAfter(from)))
                .map(m -> new MilestoneWithEligibility(m, rewardMilestoneService.parseEligibility(m)))
                .toList();
        List<RewardRule> usableRules = new ArrayList<>();
        Map<UUID, List<RewardTier>> schedules = new HashMap<>();
        for (RewardRule rule : rules) {
            if (rule.isTiered()) {
                List<RewardTier> tiers = rewardRuleService.parseTiers(rule);
                if (tiers.isEmpty() || rule.getTierWindow() == null) {
                    log.warn("Reward rule {} has a broken tier configuration; skipping it in evaluation",
                            rule.getId(),
                            StructuredArguments.keyValue("event", Events.REWARD_RULE_SKIPPED),
                            StructuredArguments.keyValue("ruleId", rule.getId()));
                    continue;
                }
                schedules.put(rule.getId(), tiers);
            }
            usableRules.add(rule);
        }
        Evaluation eval = new Evaluation(usableRules, milestones);
        eval.tierSchedules.putAll(schedules);
        eval.anniversaryDate = account.getRewardAnniversaryDate();
        eval.zeroLineUnit = account.getDefaultRewardType() == RewardType.POINTS ? UNIT_POINTS : UNIT_RUPEES;
        eval.pointValueInr = account.getPointValueInr();

        List<Cardholder> allCardholders = inputs.cardholders();
        eval.allCardholders = allCardholders;
        eval.cardholderCount = allCardholders.size();

        Cardholder primaryCardholder = allCardholders.stream()
                .filter(Cardholder::isPrimary)
                .findFirst()
                .orElse(null);
        eval.primaryCardholderId = primaryCardholder != null ? primaryCardholder.getId() : null;
        eval.soleCardholderId = allCardholders.size() == 1 ? allCardholders.get(0).getId() : null;

        for (Cardholder ch : allCardholders) {
            eval.cardholderLabels.put(ch.getId(), ch.getDisplayName());
        }
        rules = usableRules;
        eval.cycles = BillingCycles.fromStatements(inputs.statements());

        LocalDate expandedFrom = from;
        LocalDate expandedTo = to;
        List<CapWindow> windowTypes = new ArrayList<>();
        for (RewardRule rule : rules) {
            if (rule.hasPeriodCap()) {
                windowTypes.add(effectiveCapWindow(rule));
            }
            if (rule.isTiered() && rule.getTierWindow() != null) {
                windowTypes.add(rule.getTierWindow());
            }
        }
        for (MilestoneWithEligibility milestone : milestones) {
            MilestoneWindow milestoneWindow = milestone.milestone().getWindowType();
            if (milestoneWindow != MilestoneWindow.ONE_TIME) {
                windowTypes.add(milestoneWindow.asCapWindow());
            }
        }
        for (MilestoneWithEligibility entry : milestones) {
            RewardMilestone milestone = entry.milestone();
            if (milestone.getWindowType() == MilestoneWindow.ONE_TIME) {
                if (milestone.getActiveFrom().isBefore(expandedFrom)) {
                    expandedFrom = milestone.getActiveFrom();
                }
                LocalDate oneTimeEnd = milestone.getActiveTo().minusDays(1);
                if (oneTimeEnd.isAfter(expandedTo)) {
                    expandedTo = oneTimeEnd;
                }
            }
        }
        for (CapWindow windowType : windowTypes) {
            Window first = windowContaining(windowType, from, eval, false);
            Window last = windowContaining(windowType, to, eval, false);
            if (first.start().isBefore(expandedFrom)) {
                expandedFrom = first.start();
            }
            if (last.end().isAfter(expandedTo)) {
                expandedTo = last.end();
            }
            if (windowType == CapWindow.STATEMENT_CYCLE) {
                Window monthFirst = windowContaining(CapWindow.CALENDAR_MONTH, from, eval, false);
                Window monthLast = windowContaining(CapWindow.CALENDAR_MONTH, to, eval, false);
                if (monthFirst.start().isBefore(expandedFrom)) {
                    expandedFrom = monthFirst.start();
                }
                if (monthLast.end().isAfter(expandedTo)) {
                    expandedTo = monthLast.end();
                }
            }
        }

        eval.expandedFrom = expandedFrom;
        eval.expandedTo = expandedTo;
        return eval;
    }

    /** Refund totals per anchor transaction and the never-earn transaction ids, from the transactions' links. */
    private record LinkEffects(Map<UUID, BigDecimal> refundTotals, Set<UUID> neverEarnIds) {
    }

    private static final int MAX_IN_LIST = 900;

    private LinkEffects loadLinkEffects(List<UUID> ids) {
        Map<UUID, BigDecimal> refundTotals = new HashMap<>();
        Set<UUID> neverEarnIds = new HashSet<>();
        // Every link id first (a link can have members in several chunks), then each link once.
        Set<UUID> linkIds = new java.util.LinkedHashSet<>();
        for (int i = 0; i < ids.size(); i += MAX_IN_LIST) {
            linkIds.addAll(transactionLinkRepository.findLinkIdsByMemberTransactionIds(
                    ids.subList(i, Math.min(ids.size(), i + MAX_IN_LIST))));
        }
        List<UUID> distinctLinkIds = new ArrayList<>(linkIds);
        for (int i = 0; i < distinctLinkIds.size(); i += MAX_IN_LIST) {
            List<TransactionLink> links = transactionLinkRepository.findWithMembersByIdIn(
                    distinctLinkIds.subList(i, Math.min(distinctLinkIds.size(), i + MAX_IN_LIST)));
            for (TransactionLink link : links) {
                if (NEVER_EARN_LINK_TYPES.contains(link.getType())) {
                    for (TransactionLinkMember member : link.getMembers()) {
                        neverEarnIds.add(member.getTransaction().getId());
                    }
                } else if (link.getType() == LinkType.REFUND) {
                    UUID anchorId = null;
                    BigDecimal creditSum = BigDecimal.ZERO;
                    for (TransactionLinkMember member : link.getMembers()) {
                        if (member.isAnchor()) {
                            anchorId = member.getTransaction().getId();
                        } else if (member.getTransaction().getType() == TransactionType.CREDIT
                                && member.getTransaction().getAmount() != null) {
                            creditSum = creditSum.add(member.getTransaction().getAmount());
                        }
                    }
                    if (anchorId != null && creditSum.signum() > 0) {
                        refundTotals.merge(anchorId, creditSum, BigDecimal::add);
                    }
                }
            }
        }
        return new LinkEffects(refundTotals, neverEarnIds);
    }

    private static List<Transaction> sortedForEvaluation(List<Transaction> transactions) {
        List<Transaction> sorted = new ArrayList<>(transactions);
        sorted.sort(Comparator.comparing(RewardCalculationService::effectiveDate)
                .thenComparing(t -> t.getId().toString()));
        return sorted;
    }

    /** Runs the rules over the transactions of the evaluation's expanded range, filling the evaluation. */
    private void run(Evaluation eval, List<Transaction> transactions) {
        transactions = sortedForEvaluation(transactions);
        List<UUID> ids = transactions.stream().map(Transaction::getId).toList();
        run(eval, transactions, ids.isEmpty() ? new LinkEffects(Map.of(), Set.of()) : Timing.call(Ops.REWARDS_LOAD_LINKS, () -> loadLinkEffects(ids)));
    }

    /** {@code transactions} already sorted by {@link #sortedForEvaluation}; {@code links} cover at least their ids. */
    private void run(Evaluation eval, List<Transaction> transactions, LinkEffects links) {
        Timing.run(Ops.REWARDS_RUN, () -> {
            Map<UUID, BigDecimal> refundTotals = links.refundTotals();
            Set<UUID> neverEarnIds = links.neverEarnIds();

            Map<UUID, Pattern> regexCache = new HashMap<>();
            for (Transaction txn : transactions) {
                if (txn.getType() != TransactionType.DEBIT) {
                    continue;
                }
                eval.txnById.put(txn.getId(), txn);
                evaluateTransaction(txn, refundTotals, neverEarnIds, eval, regexCache);
            }
        });
    }

    private void logRecompute(Evaluation eval, UUID accountId, LocalDate from, LocalDate to, String trigger, long startMs) {
        long durationMs = System.currentTimeMillis() - startMs;
        log.info("Reward recompute completed: cardId={}, trigger={}, durationMs={}", accountId, trigger, durationMs,
                StructuredArguments.keyValue("event", Events.REWARD_RECOMPUTE_COMPLETED),
                StructuredArguments.keyValue("trigger", trigger != null ? trigger : "manual"),
                StructuredArguments.keyValue("cardId", accountId != null ? accountId.toString() : ""),
                StructuredArguments.keyValue("cycleStart", from != null ? from.toString() : ""),
                StructuredArguments.keyValue("cycleEnd", to != null ? to.toString() : ""),
                StructuredArguments.keyValue("txnCount", eval.lines.size()),
                StructuredArguments.keyValue("rulesEvaluated", eval.rules.size()),
                StructuredArguments.keyValue("durationMs", durationMs));
    }

    private void evaluateTransaction(Transaction txn, Map<UUID, BigDecimal> refundTotals,
                                     Set<UUID> neverEarnIds, Evaluation eval, Map<UUID, Pattern> regexCache) {
        if (txn.getAmount() == null) {
            return; // a foreign charge earns once its statement gives the rupee amount
        }
        LocalDate effectiveDate = effectiveDate(txn);

        if (neverEarnIds.contains(txn.getId())) {
            eval.lines.add(zeroLine(txn, effectiveDate, txn.getAmount(), RewardLineReason.TRANSFER_OR_PAYMENT, eval));
            return;
        }
        if (txn.isTransactionExcluded()) {
            eval.lines.add(zeroLine(txn, effectiveDate, txn.getAmount(), RewardLineReason.TXN_EXCLUDED, eval));
            return;
        }

        BigDecimal basis = txn.getAmount().subtract(refundTotals.getOrDefault(txn.getId(), BigDecimal.ZERO));
        if (basis.signum() <= 0) {
            eval.lines.add(zeroLine(txn, effectiveDate, BigDecimal.ZERO, RewardLineReason.FULLY_REFUNDED, eval));
            return;
        }
        Set<UUID> categoryIds = txn.getTags() != null ? txn.getTags().stream()
                .map(tc -> tc.getTag().getId())
                .collect(Collectors.toSet()) : Set.of();
        UUID txnCardholderId = (txn.getCard() != null && txn.getCard().getCardholder() != null)
                ? txn.getCard().getCardholder().getId()
                : null;
        UUID matchedCardholderId = matchCardholderId(txnCardholderId, eval);
        eval.eligible.add(new EligibleTxn(txn.getId(), effectiveDate, basis,
                txn.getInstantDiscount(), txn.getConvenienceFee(),
                txn.getAmount(), txn.getMcc(), categoryIds,
                matchedCardholderId));

        TxnFacts facts = TxnFacts.from(txn, basis, effectiveDate);
        eval.currentTxnAttributionIncomplete = false;
        List<TxnRuleResolution> resolutions = resolveTxnFacts(facts, eval, regexCache);
        if (eval.currentTxnAttributionIncomplete) {
            eval.perCardAttributionIncompleteTxnIds.add(txn.getId());
            eval.currentTxnAttributionIncomplete = false;
        }
        for (TxnRuleResolution res : resolutions) {
            if (res.rule() == null) {
                eval.lines.add(zeroLine(txn, effectiveDate, res.basis(), res.reason(), eval));
            } else {
                eval.lines.add(line(txn, effectiveDate, res.basis(), res.rule(), res.earned(), res.reason(), eval));
            }
        }
    }

    List<TxnRuleResolution> resolveTxnFacts(TxnFacts facts, Evaluation eval, Map<UUID, Pattern> regexCache) {
        List<RewardRule> matching = eval.rules.stream()
                .filter(r -> r.isActiveOn(facts.effectiveDate()))
                .filter(r -> matches(r, facts, regexCache, eval))
                .toList();
        if (matching.isEmpty()) {
            return List.of(new TxnRuleResolution(null, BigDecimal.ZERO, RewardLineReason.NO_RULE, facts.basis()));
        }

        List<TxnRuleResolution> results = new ArrayList<>();

        // 1. EXCLUSIVE chain: first rule (by priority) that can still pay; cap fall-through.
        List<RewardRule> exclusives = matching.stream().filter(r -> r.getStacking() == RuleStacking.EXCLUSIVE).toList();
        boolean emitted = false;
        RewardRule lastCapExhausted = null;
        for (RewardRule rule : exclusives) {
            BigDecimal ruleBasis = basisFor(rule, facts);
            BigDecimal raw = accrue(rule, ruleBasis, facts.effectiveDate(), eval, facts.cardholderId());
            if (raw.signum() == 0) {
                results.add(new TxnRuleResolution(rule, BigDecimal.ZERO, zeroAccrualReason(rule, ruleBasis), ruleBasis));
                recordTierProgress(rule, ruleBasis, facts.effectiveDate(), eval, facts.cardholderId());
                emitted = true;
                break;
            }
            BigDecimal award = clamp(rule, raw, facts.effectiveDate(), eval, facts.cardholderId());
            if (award.signum() > 0) {
                consumeCap(rule, award, facts.effectiveDate(), eval, facts.cardholderId());
                RewardLineReason reason = award.compareTo(raw) < 0 ? RewardLineReason.PARTIAL_CAP : RewardLineReason.MATCHED;
                results.add(new TxnRuleResolution(rule, award, reason, ruleBasis));
                recordTierProgress(rule, ruleBasis, facts.effectiveDate(), eval, facts.cardholderId());
                emitted = true;
                break;
            }
            lastCapExhausted = rule;
            if (rule.getOnCapExhausted() == CapExhaustedBehavior.STOP) {
                results.add(new TxnRuleResolution(rule, BigDecimal.ZERO, RewardLineReason.CAP_EXHAUSTED, ruleBasis));
                recordTierProgress(rule, ruleBasis, facts.effectiveDate(), eval, facts.cardholderId());
                emitted = true;
                break;
            }
            // FALL_THROUGH: try the next matching exclusive rule.
        }
        // Only ADDITIVE rules matched: no NO_RULE line — rules did match, and the additive
        // lines below explain the transaction.
        if (!emitted && lastCapExhausted != null) {
            BigDecimal ruleBasis = basisFor(lastCapExhausted, facts);
            results.add(new TxnRuleResolution(lastCapExhausted, BigDecimal.ZERO, RewardLineReason.CAP_EXHAUSTED, ruleBasis));
            recordTierProgress(lastCapExhausted, ruleBasis, facts.effectiveDate(), eval, facts.cardholderId());
        }

        // 2. ADDITIVE rules: each pays independently with its own caps.
        for (RewardRule rule : matching) {
            if (rule.getStacking() != RuleStacking.ADDITIVE) {
                continue;
            }
            BigDecimal ruleBasis = basisFor(rule, facts);
            BigDecimal raw = accrue(rule, ruleBasis, facts.effectiveDate(), eval, facts.cardholderId());
            if (raw.signum() == 0) {
                results.add(new TxnRuleResolution(rule, BigDecimal.ZERO, zeroAccrualReason(rule, ruleBasis), ruleBasis));
                recordTierProgress(rule, ruleBasis, facts.effectiveDate(), eval, facts.cardholderId());
                continue;
            }
            BigDecimal award = clamp(rule, raw, facts.effectiveDate(), eval, facts.cardholderId());
            if (award.signum() > 0) {
                consumeCap(rule, award, facts.effectiveDate(), eval, facts.cardholderId());
                RewardLineReason reason = award.compareTo(raw) < 0 ? RewardLineReason.PARTIAL_CAP : RewardLineReason.MATCHED;
                results.add(new TxnRuleResolution(rule, award, reason, ruleBasis));
            } else {
                results.add(new TxnRuleResolution(rule, BigDecimal.ZERO, RewardLineReason.CAP_EXHAUSTED, ruleBasis));
            }
            recordTierProgress(rule, ruleBasis, facts.effectiveDate(), eval, facts.cardholderId());
        }

        return results;
    }

    BigDecimal basisFor(RewardRule rule, TxnFacts facts) {
        if (rule.getFeeTreatment() == FeeTreatment.EXCLUDE_FEE && facts.convenienceFee() != null) {
            return facts.basis().subtract(facts.convenienceFee()).max(BigDecimal.ZERO);
        }
        return facts.basis();
    }

    private void recordTierProgress(RewardRule rule, BigDecimal basis, LocalDate effectiveDate, Evaluation eval, UUID txnCardholderId) {
        if (!rule.isTiered() || rule.getTierWindow() == null || basis.signum() <= 0) {
            return;
        }
        eval.tierProgress.merge(tierKey(rule, effectiveDate, eval, txnCardholderId), basis, BigDecimal::add);
    }

    private CounterKey tierKey(RewardRule rule, LocalDate effectiveDate, Evaluation eval, UUID txnCardholderId) {
        Window window = windowContaining(rule.getTierWindow(), effectiveDate, eval, true);
        if (rule.getCounterScope() == CounterScope.PER_CARDHOLDER) {
            UUID effectiveCardholderId = counterCardholderId(txnCardholderId, eval);
            if (txnCardholderId == null && eval.cardholderCount >= 2) {
                eval.currentTxnAttributionIncomplete = true;
            }
            return new CounterKey(rule.getId().toString(), effectiveCardholderId, window.start());
        }
        return new CounterKey(rule.getId().toString(), null, window.start());
    }

    // ---------- predicates ----------

    private boolean matches(RewardRule rule, TxnFacts facts, Map<UUID, Pattern> regexCache, Evaluation eval) {
        // Axis 1: Rule-level cardholder scoping
        if (rule.getCardholder() != null) {
            UUID effectiveCardholderId = matchCardholderId(facts.cardholderId(), eval);
            if (effectiveCardholderId == null) {
                if (eval.cardholderCount >= 2) {
                    eval.currentTxnAttributionIncomplete = true;
                }
                return false;
            }
            if (!rule.getCardholder().getId().equals(effectiveCardholderId)) {
                return false;
            }
        }

        boolean hasCategoryPredicate = !rule.getCategories().isEmpty();
        boolean hasMccPredicate = !rule.getMccs().isEmpty();
        if (hasCategoryPredicate || hasMccPredicate) {
            boolean categoryHit = hasCategoryPredicate && facts.categoryIds().stream()
                    .anyMatch(catId -> rule.getCategories().stream()
                            .anyMatch(c -> c.getId().equals(catId)));
            boolean mccHit = hasMccPredicate && facts.mcc() != null && rule.getMccs().contains(facts.mcc());
            if (!categoryHit && !mccHit) {
                return false;
            }
        }

        if (rule.getMerchantPattern() != null && !matchesMerchant(rule, facts, regexCache)) {
            return false;
        }

        if (!rule.getChannels().isEmpty()
                && (facts.channel() == null || !rule.getChannels().contains(facts.channel()))) {
            return false;
        }

        if (!rule.getDaysOfWeek().isEmpty() && !rule.getDaysOfWeek().contains(facts.date().getDayOfWeek())) {
            return false;
        }

        if (rule.getMinAmount() != null && facts.amount().compareTo(rule.getMinAmount()) < 0) {
            return false;
        }
        if (rule.getMaxAmount() != null && facts.amount().compareTo(rule.getMaxAmount()) > 0) {
            return false;
        }

        boolean isEmi = facts.isEmi();
        if (rule.getEmiTreatment() == EmiTreatment.EXCLUDE_EMI && isEmi) {
            return false;
        }
        if (rule.getEmiTreatment() == EmiTreatment.ONLY_EMI && !isEmi) {
            return false;
        }

        boolean isIntl = facts.isIntl();
        if (rule.getIntlTreatment() == IntlTreatment.EXCLUDE_INTL && isIntl) {
            return false;
        }
        return rule.getIntlTreatment() != IntlTreatment.ONLY_INTL || isIntl;
    }

    private boolean matchesMerchant(RewardRule rule, TxnFacts facts, Map<UUID, Pattern> regexCache) {
        return matchesMerchantText(rule, facts.description(), regexCache)
                || matchesMerchantText(rule, facts.sourcedDescription(), regexCache);
    }

    private boolean matchesMerchantText(RewardRule rule, String text, Map<UUID, Pattern> regexCache) {
        if (text == null || text.isBlank()) {
            return false;
        }
        String haystack = text.toLowerCase(Locale.ROOT);
        String needle = rule.getMerchantPattern().toLowerCase(Locale.ROOT);
        return switch (rule.getMerchantMatch()) {
            case CONTAINS -> haystack.contains(needle);
            case STARTS_WITH -> haystack.startsWith(needle);
            case EXACT -> haystack.trim().equals(needle.trim());
            case REGEX -> {
                try {
                    Pattern pattern = regexCache.computeIfAbsent(rule.getId(),
                            id -> Pattern.compile(rule.getMerchantPattern(), Pattern.CASE_INSENSITIVE));
                    yield pattern.matcher(text).find();
                } catch (Exception e) {
                    log.warn("Reward rule {} has an invalid regex; treating as non-match", rule.getId());
                    yield false;
                }
            }
        };
    }

    // ---------- accrual + caps ----------

    private BigDecimal accrue(RewardRule rule, BigDecimal basis, LocalDate effectiveDate, Evaluation eval, UUID txnCardholderId) {
        if (rule.isTiered()) {
            return accrueTiered(rule, basis, effectiveDate, eval, txnCardholderId);
        }
        if (rule.getAccrualType() == AccrualType.PERCENT) {
            BigDecimal raw = basis.multiply(rule.getPercentRate())
                    .divide(BigDecimal.valueOf(100), 6, RoundingMode.HALF_UP);
            return roundCashback(rule, raw);
        }
        BigDecimal slabs = basis.divide(rule.getSlabSize(), 0, RoundingMode.FLOOR);
        BigDecimal points = slabs.multiply(rule.getPointsPerSlab());
        return floorPoints(rule, points);
    }

    private BigDecimal accrueTiered(RewardRule rule, BigDecimal basis, LocalDate effectiveDate, Evaluation eval, UUID txnCardholderId) {
        List<RewardTier> tiers = eval.tierSchedules.getOrDefault(rule.getId(), List.of());
        if (tiers.isEmpty() || rule.getTierWindow() == null) {
            return BigDecimal.ZERO;
        }
        BigDecimal position = eval.tierProgress.getOrDefault(tierKey(rule, effectiveDate, eval, txnCardholderId), BigDecimal.ZERO);
        BigDecimal remaining = basis;
        BigDecimal total = BigDecimal.ZERO;
        for (RewardTier tier : tiers) {
            if (remaining.signum() <= 0) {
                break;
            }
            BigDecimal tranche;
            if (tier.upTo() == null) {
                tranche = remaining;
            } else {
                BigDecimal headroom = tier.upTo().subtract(position);
                if (headroom.signum() <= 0) {
                    continue;
                }
                tranche = remaining.min(headroom);
            }
            if (rule.getAccrualType() == AccrualType.PERCENT) {
                total = total.add(tranche.multiply(tier.rate())
                        .divide(BigDecimal.valueOf(100), 6, RoundingMode.HALF_UP));
            } else {
                BigDecimal slabs = tranche.divide(rule.getSlabSize(), 0, RoundingMode.FLOOR);
                total = total.add(slabs.multiply(tier.rate()));
            }
            position = position.add(tranche);
            remaining = remaining.subtract(tranche);
        }
        return rule.getAccrualType() == AccrualType.PERCENT ? roundCashback(rule, total) : floorPoints(rule, total);
    }

    private BigDecimal roundCashback(RewardRule rule, BigDecimal raw) {
        CashbackRounding rounding = rule.getRounding() != null ? rule.getRounding() : CashbackRounding.NONE;
        return switch (rounding) {
            case NONE -> raw.setScale(2, RoundingMode.HALF_UP);
            case FLOOR_RUPEE -> raw.setScale(0, RoundingMode.FLOOR);
            case NEAREST_RUPEE -> raw.setScale(0, RoundingMode.HALF_UP);
        };
    }

    private BigDecimal floorPoints(RewardRule rule, BigDecimal raw) {
        int precision = rule.getPointPrecision() != null ? rule.getPointPrecision() : 0;
        return raw.setScale(precision, RoundingMode.FLOOR);
    }

    private static boolean isZeroRate(RewardRule rule) {
        return rule.getAccrualType() == AccrualType.PERCENT
                ? rule.getPercentRate() == null || rule.getPercentRate().signum() == 0
                : rule.getPointsPerSlab() == null || rule.getPointsPerSlab().signum() == 0;
    }

    private RewardLineReason zeroAccrualReason(RewardRule rule, BigDecimal ruleBasis) {
        if (rule.getFeeTreatment() == FeeTreatment.EXCLUDE_FEE && ruleBasis.signum() <= 0) {
            return RewardLineReason.FEE_ONLY;
        }
        if (rule.isTiered()) {
            return RewardLineReason.TIER_ZERO;
        }
        if (isZeroRate(rule)) {
            return RewardLineReason.EXCLUDED_BY_RULE;
        }
        return rule.getAccrualType() == AccrualType.SLAB
                ? RewardLineReason.BELOW_SLAB
                : RewardLineReason.ROUNDED_TO_ZERO;
    }

    BigDecimal effectiveCap(RewardRule rule) {
        return rule.getCapBucket() != null ? rule.getCapBucket().getCap() : rule.getPeriodCap();
    }

    CapWindow effectiveCapWindow(RewardRule rule) {
        return rule.getCapBucket() != null ? rule.getCapBucket().getWindowType() : rule.getCapWindow();
    }

    CounterScope effectiveCounterScope(RewardRule rule) {
        return rule.getCapBucket() != null ? rule.getCapBucket().getCounterScope() : rule.getCounterScope();
    }

    private BigDecimal clamp(RewardRule rule, BigDecimal raw, LocalDate effectiveDate, Evaluation eval, UUID txnCardholderId) {
        BigDecimal award = raw;
        if (rule.getPerTxnCap() != null && award.compareTo(rule.getPerTxnCap()) > 0) {
            award = rule.getPerTxnCap();
        }
        if (rule.hasPeriodCap()) {
            BigDecimal used = eval.capUsed.getOrDefault(capKey(rule, effectiveDate, eval, txnCardholderId), BigDecimal.ZERO);
            BigDecimal remaining = effectiveCap(rule).subtract(used);
            if (remaining.signum() <= 0) {
                return BigDecimal.ZERO;
            }
            if (award.compareTo(remaining) > 0) {
                award = remaining;
            }
        }
        return award;
    }

    private void consumeCap(RewardRule rule, BigDecimal award, LocalDate effectiveDate, Evaluation eval, UUID txnCardholderId) {
        if (rule.hasPeriodCap()) {
            eval.capUsed.merge(capKey(rule, effectiveDate, eval, txnCardholderId), award, BigDecimal::add);
        }
    }

    CounterKey capKey(RewardRule rule, LocalDate effectiveDate, Evaluation eval, UUID txnCardholderId) {
        Window window = windowContaining(effectiveCapWindow(rule), effectiveDate, eval, true);
        if (effectiveCounterScope(rule) == CounterScope.PER_CARDHOLDER) {
            UUID effectiveCardholderId = counterCardholderId(txnCardholderId, eval);
            if (txnCardholderId == null && eval.cardholderCount >= 2) {
                eval.currentTxnAttributionIncomplete = true;
            }
            return new CounterKey(capOwner(rule), effectiveCardholderId, window.start());
        }
        return new CounterKey(capOwner(rule), null, window.start());
    }

    static String capOwner(RewardRule rule) {
        return rule.getCapBucket() != null ? "bucket|" + rule.getCapBucket().getId() : rule.getId().toString();
    }

    // ---------- windows ----------

    Window windowContaining(CapWindow capWindow, LocalDate date, Evaluation eval, boolean markFallback) {
        return switch (capWindow) {
            case DAY -> new Window(date, date, false);
            case CALENDAR_MONTH -> new Window(date.withDayOfMonth(1), date.withDayOfMonth(date.lengthOfMonth()), false);
            case QUARTER -> {
                int month = date.getMonthValue();
                int qStartMonth = ((month - 1) / 3) * 3 + 1;
                LocalDate start = LocalDate.of(date.getYear(), qStartMonth, 1);
                LocalDate end = start.plusMonths(3).minusDays(1);
                yield new Window(start, end, false);
            }
            case CALENDAR_YEAR -> new Window(LocalDate.of(date.getYear(), 1, 1), LocalDate.of(date.getYear(), 12, 31), false);
            case ANNIVERSARY_YEAR -> {
                LocalDate anniversary = eval.anniversaryDate;
                if (anniversary == null) {
                    if (markFallback) {
                        eval.anniversaryFallback = true;
                    }
                    yield new Window(LocalDate.of(date.getYear(), 1, 1), LocalDate.of(date.getYear(), 12, 31), true);
                }
                LocalDate start = anniversaryOnYear(anniversary, date.getYear());
                if (start.isAfter(date)) {
                    start = anniversaryOnYear(anniversary, date.getYear() - 1);
                }
                LocalDate end = anniversaryOnYear(anniversary, start.getYear() + 1).minusDays(1);
                yield new Window(start, end, false);
            }
            case STATEMENT_CYCLE -> {
                // A statement's period, else a cycle projected from the nearest statement (the
                // current cycle has no statement until it closes); the calendar month only when
                // the card has no statements at all.
                BillingCycles.Cycle cycle = eval.cycles.containing(date);
                if (cycle.calendarFallback() && markFallback) {
                    eval.cycleFallback = true;
                }
                yield new Window(cycle.start(), cycle.end(), cycle.calendarFallback());
            }
        };
    }

    private static LocalDate anniversaryOnYear(LocalDate anniversary, int year) {
        int day = Math.min(anniversary.getDayOfMonth(),
                java.time.YearMonth.of(year, anniversary.getMonth()).lengthOfMonth());
        return LocalDate.of(year, anniversary.getMonth(), day);
    }

    // ---------- line + report building ----------

    private static LocalDate effectiveDate(Transaction txn) {
        return txn.getSettlementDate() != null ? txn.getSettlementDate() : txn.getDate();
    }

    private RewardLineResponse zeroLine(Transaction txn, LocalDate effectiveDate, BigDecimal basis, RewardLineReason reason, Evaluation eval) {
        UUID txnCardholderId = (txn.getCard() != null && txn.getCard().getCardholder() != null)
                ? txn.getCard().getCardholder().getId()
                : null;
        UUID effectiveCardholderId = matchCardholderId(txnCardholderId, eval);
        String label = effectiveCardholderId != null ? eval.cardholderLabels.getOrDefault(effectiveCardholderId, "Cardholder")
                : (txn.getCard() != null && txn.getCard().getCardholder() != null ? txn.getCard().getCardholder().getDisplayName() : null);
        return new RewardLineResponse(txn.getId(), txn.getDate(), effectiveDate,
                txn.getDescription(), txn.getSourcedDescription(), txn.getMcc(), txn.getChannel(),
                txn.getAmount(), basis,
                null, null, null, null,
                BigDecimal.ZERO, eval.zeroLineUnit, reason, effectiveCardholderId, label);
    }

    private RewardLineResponse line(Transaction txn, LocalDate effectiveDate, BigDecimal basis,
                                    RewardRule rule, BigDecimal earned, RewardLineReason reason, Evaluation eval) {
        String unit = unitOf(rule);
        UUID txnCardholderId = (txn.getCard() != null && txn.getCard().getCardholder() != null)
                ? txn.getCard().getCardholder().getId()
                : null;
        UUID effectiveCardholderId = matchCardholderId(txnCardholderId, eval);
        String label = effectiveCardholderId != null ? eval.cardholderLabels.getOrDefault(effectiveCardholderId, "Cardholder")
                : (txn.getCard() != null && txn.getCard().getCardholder() != null ? txn.getCard().getCardholder().getDisplayName() : null);
        return new RewardLineResponse(txn.getId(), txn.getDate(), effectiveDate,
                txn.getDescription(), txn.getSourcedDescription(), txn.getMcc(), txn.getChannel(),
                txn.getAmount(), basis,
                rule.getId(), rule.getName(), rule.getStacking(), rule.getAccrualType(),
                earned, unit, reason, effectiveCardholderId, label);
    }

    static String unitOf(RewardRule rule) {
        return rule.getRewardType() == RewardType.POINTS ? UNIT_POINTS : UNIT_RUPEES;
    }

    private RewardReportResponse buildReport(Evaluation eval, LocalDate from, LocalDate to) {
        List<RewardLineResponse> displayLines = eval.lines.stream()
                .filter(l -> !l.effectiveDate().isBefore(from) && !l.effectiveDate().isAfter(to))
                .toList();
        List<EligibleTxn> displayEligible = eval.eligible.stream()
                .filter(e -> !e.effectiveDate().isBefore(from) && !e.effectiveDate().isAfter(to))
                .toList();

        BigDecimal basisSpend = displayEligible.stream().map(EligibleTxn::basis)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal discounts = displayEligible.stream().map(EligibleTxn::instantDiscount)
                .filter(Objects::nonNull).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal fees = displayEligible.stream().map(EligibleTxn::convenienceFee)
                .filter(Objects::nonNull).reduce(BigDecimal.ZERO, BigDecimal::add);

        BigDecimal cashbackInr = BigDecimal.ZERO;
        BigDecimal points = BigDecimal.ZERO;
        Set<UUID> matchedTxnIds = new HashSet<>();
        for (RewardLineResponse lineItem : displayLines) {
            if (lineItem.earned() == null || lineItem.earned().signum() <= 0) {
                continue;
            }
            matchedTxnIds.add(lineItem.transactionId());
            if (UNIT_POINTS.equals(lineItem.earnedUnit())) {
                points = points.add(lineItem.earned());
            } else {
                cashbackInr = cashbackInr.add(lineItem.earned());
            }
        }
        List<RewardReportResponse.MilestoneStatus> milestoneStatuses = evaluateMilestones(eval, from, to);
        BigDecimal milestonesInr = BigDecimal.ZERO;
        BigDecimal milestonesPts = BigDecimal.ZERO;
        for (RewardReportResponse.MilestoneStatus status : milestoneStatuses) {
            if (!status.countedInSummary()) {
                continue;
            }
            if (status.rewardType() == RewardType.POINTS) {
                milestonesPts = milestonesPts.add(status.payoutValue());
            } else {
                milestonesInr = milestonesInr.add(status.payoutValue());
            }
        }

        BigDecimal pointsValueInr = eval.pointValueInr == null ? null
                : points.add(milestonesPts).multiply(eval.pointValueInr).setScale(2, RoundingMode.HALF_UP);
        BigDecimal grossValueInr = cashbackInr.add(milestonesInr)
                .add(pointsValueInr != null ? pointsValueInr : BigDecimal.ZERO);
        BigDecimal effectiveValueInr = grossValueInr.add(discounts).subtract(fees);

        RewardReportResponse.Summary summary = new RewardReportResponse.Summary(
                basisSpend,
                displayEligible.size(),
                matchedTxnIds.size(),
                cashbackInr,
                points,
                milestonesInr,
                milestonesPts,
                grossValueInr,
                discounts,
                fees,
                effectiveValueInr,
                pct(grossValueInr, basisSpend),
                pct(effectiveValueInr, basisSpend),
                pointsValueInr);

        List<RewardReportResponse.RuleBreakdown> breakdowns = new ArrayList<>();
        for (RewardRule rule : eval.rules) {
            List<RewardLineResponse> ruleLines = displayLines.stream()
                    .filter(l -> rule.getId().equals(l.ruleId()))
                    .toList();
            BigDecimal earned = ruleLines.stream().map(RewardLineResponse::earned)
                    .reduce(BigDecimal.ZERO, BigDecimal::add);
            BigDecimal basisMatched = ruleLines.stream()
                    .filter(l -> l.earned() != null && l.earned().signum() > 0)
                    .map(RewardLineResponse::basis)
                    .reduce(BigDecimal.ZERO, BigDecimal::add);
            int matchedCount = (int) ruleLines.stream()
                    .filter(l -> l.earned() != null && l.earned().signum() > 0).count();

            RewardReportResponse.CapStatus capStatus = null;
            if (rule.hasPeriodCap()) {
                Window window = windowContaining(effectiveCapWindow(rule), to, eval, false);
                CounterScope scope = effectiveCounterScope(rule);
                BigDecimal used = null;
                List<RewardReportResponse.PerCardCapUsage> perCard = new ArrayList<>();
                if (scope == CounterScope.PER_CARDHOLDER) {
                    List<Map.Entry<CounterKey, BigDecimal>> entries = eval.capUsed.entrySet().stream()
                            .filter(e -> Objects.equals(e.getKey().owner(), capOwner(rule))
                                    && Objects.equals(e.getKey().windowStart(), window.start()))
                            .toList();
                    for (Map.Entry<CounterKey, BigDecimal> entry : entries) {
                        UUID cid = entry.getKey().cardholderId();
                        String label = cid != null ? eval.cardholderLabels.getOrDefault(cid, "Cardholder") : UNATTRIBUTED_LABEL;
                        perCard.add(new RewardReportResponse.PerCardCapUsage(cid, label, entry.getValue()));
                    }
                    used = null;
                } else {
                    used = eval.capUsed.getOrDefault(new CounterKey(capOwner(rule), null, window.start()), BigDecimal.ZERO);
                }
                capStatus = new RewardReportResponse.CapStatus(
                        effectiveCapWindow(rule), effectiveCap(rule), used,
                        window.start(), window.end(), window.cycleFallback(),
                        rule.getCapBucket() != null ? rule.getCapBucket().getName() : null,
                        scope, perCard);
            }

            boolean activeInRange = rule.isActiveOn(to) || rule.isActiveOn(from)
                    || (rule.getActiveFrom() != null
                        && rule.getActiveFrom().isAfter(from) && rule.getActiveFrom().isBefore(to));
            breakdowns.add(new RewardReportResponse.RuleBreakdown(
                    rule.getId(), rule.getName(), rule.getStacking(), rule.getAccrualType(),
                    activeInRange, matchedCount, basisMatched, earned, unitOf(rule), capStatus));
        }

        List<RewardReportResponse.CardBreakdown> byCard = new ArrayList<>();
        if (eval.cardholderCount >= 2) {
            UUID NULL_KEY = new UUID(0L, 0L);
            Map<UUID, List<EligibleTxn>> txnsByCard = displayEligible.stream()
                    .collect(Collectors.groupingBy(e -> e.cardholderId() != null ? e.cardholderId() : NULL_KEY));

            Map<UUID, List<RewardLineResponse>> linesByCard = displayLines.stream()
                    .filter(l -> l.earned() != null && l.earned().signum() > 0)
                    .collect(Collectors.groupingBy(l -> l.cardId() != null ? l.cardId() : NULL_KEY));

            for (Cardholder cardholder : eval.allCardholders) {
                List<EligibleTxn> cardTxns = txnsByCard.getOrDefault(cardholder.getId(), List.of());
                List<RewardLineResponse> cardLines = linesByCard.getOrDefault(cardholder.getId(), List.of());

                if (cardholder.isEffectivelyClosed() && cardTxns.isEmpty() && cardLines.isEmpty()) {
                    continue;
                }

                BigDecimal basis = cardTxns.stream().map(EligibleTxn::basis).reduce(BigDecimal.ZERO, BigDecimal::add);
                BigDecimal cb = BigDecimal.ZERO;
                BigDecimal pts = BigDecimal.ZERO;
                for (RewardLineResponse l : cardLines) {
                    if ("POINTS".equals(l.earnedUnit())) {
                        pts = pts.add(l.earned());
                    } else {
                        cb = cb.add(l.earned());
                    }
                }
                String label = eval.cardholderLabels.getOrDefault(cardholder.getId(), cardholder.getDisplayName());
                byCard.add(new RewardReportResponse.CardBreakdown(
                        cardholder.getId(), label, false, basis, cb, pts, cardTxns.size()));
            }

            List<EligibleTxn> unattributedTxns = txnsByCard.getOrDefault(NULL_KEY, List.of());
            List<RewardLineResponse> unattributedLines = linesByCard.getOrDefault(NULL_KEY, List.of());
            if (!unattributedTxns.isEmpty() || !unattributedLines.isEmpty()) {
                BigDecimal basis = unattributedTxns.stream().map(EligibleTxn::basis).reduce(BigDecimal.ZERO, BigDecimal::add);
                BigDecimal cb = BigDecimal.ZERO;
                BigDecimal pts = BigDecimal.ZERO;
                for (RewardLineResponse l : unattributedLines) {
                    if ("POINTS".equals(l.earnedUnit())) {
                        pts = pts.add(l.earned());
                    } else {
                        cb = cb.add(l.earned());
                    }
                }
                byCard.add(new RewardReportResponse.CardBreakdown(
                        null, UNATTRIBUTED_LABEL, true, basis, cb, pts, unattributedTxns.size()));
            }
        }

        return new RewardReportResponse(summary, breakdowns, milestoneStatuses,
                eval.cycleFallback, eval.anniversaryFallback, byCard,
                eval.perCardAttributionIncompleteTxnIds.size());
    }

    List<RewardReportResponse.MilestoneStatus> evaluateMilestones(Evaluation eval, LocalDate from, LocalDate to) {
        return evaluateMilestonesWithAchievedOn(eval, from, to).stream().map(Map.Entry::getKey).toList();
    }

    /** Each milestone window status with the date its threshold was reached (null when unmet). */
    List<Map.Entry<RewardReportResponse.MilestoneStatus, LocalDate>> evaluateMilestonesWithAchievedOn(
            Evaluation eval, LocalDate from, LocalDate to) {
        List<Map.Entry<RewardReportResponse.MilestoneStatus, LocalDate>> statuses = new ArrayList<>();
        for (MilestoneWithEligibility entry : eval.milestones) {
            RewardMilestone milestone = entry.milestone();
            MilestoneEligibility eligibility = entry.eligibility();
            if (milestone.getWindowType() == MilestoneWindow.ONE_TIME) {
                statuses.add(milestoneStatus(milestone, eligibility,
                        milestone.getActiveFrom(), milestone.getActiveTo().minusDays(1), eval, from, to));
                continue;
            }
            LocalDate cursor = from;
            boolean firstWindow = true;
            int guard = 0;
            while (!cursor.isAfter(to)) {
                if (guard++ >= 500) {
                    throw new ValidationException(
                            "Date range too large for milestone evaluation — please narrow the range.");
                }
                Window window = windowContaining(milestone.getWindowType().asCapWindow(), cursor, eval, true);
                LocalDate countStart = !firstWindow && window.start().isBefore(cursor) ? cursor : window.start();
                firstWindow = false;
                if (milestone.getActiveFrom() != null && milestone.getActiveFrom().isAfter(countStart)) {
                    countStart = milestone.getActiveFrom();
                }
                LocalDate countEnd = window.end();
                if (milestone.getActiveTo() != null && !milestone.getActiveTo().isAfter(countEnd)) {
                    countEnd = milestone.getActiveTo().minusDays(1);
                }
                if (!countStart.isAfter(countEnd)) {
                    statuses.add(milestoneStatus(milestone, eligibility, countStart, countEnd, eval, from, to));
                }
                cursor = window.end().plusDays(1);
            }
        }
        return statuses;
    }

    private Map.Entry<RewardReportResponse.MilestoneStatus, LocalDate> milestoneStatus(
            RewardMilestone milestone, MilestoneEligibility eligibility,
            LocalDate countStart, LocalDate countEnd, Evaluation eval, LocalDate from, LocalDate to) {
        BigDecimal progress = BigDecimal.ZERO;
        LocalDate achievedOn = null;
        for (EligibleTxn txn : eval.eligible) {
            if (txn.effectiveDate().isBefore(countStart) || txn.effectiveDate().isAfter(countEnd)) {
                continue;
            }
            if (milestone.getCardholder() != null) {
                UUID effectiveCardholderId = matchCardholderId(txn.cardholderId(), eval);
                if (effectiveCardholderId == null) {
                    if (eval.cardholderCount >= 2) {
                        eval.perCardAttributionIncompleteTxnIds.add(txn.id());
                    }
                    continue;
                }
                if (!milestone.getCardholder().getId().equals(effectiveCardholderId)) {
                    continue;
                }
            }
            if (!milestoneEligible(eligibility, txn)) {
                continue;
            }
            if (milestone.getBasis() == MilestoneBasis.SPEND) {
                progress = progress.add(txn.basis());
            } else if (milestone.getMinTxnAmount() == null
                    || txn.amount().compareTo(milestone.getMinTxnAmount()) >= 0) {
                progress = progress.add(BigDecimal.ONE);
            } else {
                continue;
            }
            if (achievedOn == null && progress.compareTo(milestone.getThreshold()) >= 0) {
                achievedOn = txn.effectiveDate();
            }
        }
        boolean achieved = achievedOn != null;
        LocalDate payoutDate = !achieved ? null
                : milestone.getPayoutTiming() == MilestonePayoutTiming.ON_ACHIEVEMENT ? achievedOn : countEnd;
        boolean countedInSummary = achieved
                && milestone.getPayoutType() == MilestonePayoutType.CASH_VALUE
                && !payoutDate.isBefore(from) && !payoutDate.isAfter(to);
        return Map.entry(new RewardReportResponse.MilestoneStatus(
                milestone.getId(), milestone.getName(), milestone.getWindowType(),
                countStart, countEnd,
                milestone.getBasis(), milestone.getThreshold(), milestone.getMinTxnAmount(),
                progress, achieved,
                milestone.getPayoutType(), milestone.getRewardType(), milestone.getPayoutValue(),
                payoutDate, countedInSummary), achievedOn == null ? NO_DATE : achievedOn);
    }

    boolean milestoneEligible(MilestoneEligibility eligibility, TxnFacts facts) {
        return milestoneEligible(eligibility, facts.mcc(), facts.categoryIds());
    }

    private boolean milestoneEligible(MilestoneEligibility eligibility, EligibleTxn txn) {
        return milestoneEligible(eligibility, txn.mcc(), txn.categoryIds());
    }

    private boolean milestoneEligible(MilestoneEligibility eligibility, String mcc, Set<UUID> categoryIds) {
        if (!eligibility.excludeMccs().isEmpty() && mcc != null
                && eligibility.excludeMccs().contains(mcc)) {
            return false;
        }
        if (!eligibility.excludeCategoryIds().isEmpty()
                && categoryIds.stream().anyMatch(eligibility.excludeCategoryIds()::contains)) {
            return false;
        }
        boolean hasInclude = !eligibility.includeCategoryIds().isEmpty() || !eligibility.includeMccs().isEmpty();
        if (hasInclude) {
            boolean categoryHit = !eligibility.includeCategoryIds().isEmpty()
                    && categoryIds.stream().anyMatch(eligibility.includeCategoryIds()::contains);
            boolean mccHit = !eligibility.includeMccs().isEmpty() && mcc != null
                    && eligibility.includeMccs().contains(mcc);
            return categoryHit || mccHit;
        }
        return true;
    }

    UUID matchCardholderId(UUID txnCardholderId, Evaluation eval) {
        if (txnCardholderId != null) {
            return txnCardholderId;
        }
        if (eval.soleCardholderId != null) {
            return eval.soleCardholderId;
        }
        return null;
    }

    UUID counterCardholderId(UUID txnCardholderId, Evaluation eval) {
        if (txnCardholderId != null) {
            return txnCardholderId;
        }
        if (eval.primaryCardholderId != null) {
            return eval.primaryCardholderId;
        }
        if (eval.soleCardholderId != null) {
            return eval.soleCardholderId;
        }
        return null;
    }

    private static BigDecimal pct(BigDecimal value, BigDecimal basis) {
        if (basis == null || basis.signum() == 0) {
            return null;
        }
        return value.multiply(BigDecimal.valueOf(100)).divide(basis, 2, RoundingMode.HALF_UP);
    }
}

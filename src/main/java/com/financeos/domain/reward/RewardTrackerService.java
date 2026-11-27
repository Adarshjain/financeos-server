package com.financeos.domain.reward;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.financeos.api.reward.dto.CapTrackerResponse;
import com.financeos.api.reward.dto.MilestoneTrackerResponse;
import com.financeos.api.reward.dto.RewardTotalCard;
import com.financeos.api.reward.dto.RewardTotalQuery;
import com.financeos.api.reward.dto.RewardTotalTrackerResponse;
import com.financeos.api.reward.dto.RewardTrackerStatus;
import com.financeos.api.reward.dto.RewardTrackersRequest;
import com.financeos.api.reward.dto.RewardTrackersResponse;
import com.financeos.api.reward.dto.RewardReportResponse;
import com.financeos.api.reward.dto.RuleTrackerCap;
import com.financeos.api.reward.dto.RuleTrackerResponse;
import com.financeos.api.reward.dto.TrackerCapUsage;
import com.financeos.core.exception.ValidationException;
import com.financeos.core.security.UserContext;
import com.financeos.core.time.AppTime;
import com.financeos.domain.account.Account;
import com.financeos.domain.account.AccountRepository;
import com.financeos.domain.account.card.Cardholder;
import com.financeos.domain.account.card.CardholderRepository;
import com.financeos.domain.report.engine.DateRange;
import com.financeos.domain.report.engine.DateRangeResolver;
import com.financeos.domain.reward.RewardCalculationService.CardInputs;
import com.financeos.domain.reward.RewardCalculationService.CounterKey;
import com.financeos.domain.reward.RewardCalculationService.Evaluation;
import com.financeos.domain.reward.RewardCalculationService.ReportLine;
import com.financeos.domain.reward.RewardCalculationService.Window;
import com.financeos.domain.statement.Statement;
import com.financeos.domain.statement.StatementRepository;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Answers the dashboard's rule, milestone, cap and rewards-total tiles in one call. Every account any
 * item points at is evaluated ONCE over the union of the windows its items need and each answer is read
 * off that evaluation; every lookup is one batch query, never one per item.
 */
@Service
public class RewardTrackerService {

    static final int MAX_ITEMS = 50;
    static final List<String> PERIODS = List.of("this_month", "previous_month", "current_fy", "prev_fy", "last_12_months");

    private static final String FALLBACK_MONTH = "CALENDAR_MONTH";
    private static final String FALLBACK_YEAR = "CALENDAR_YEAR";

    private final RewardCalculationService calc;
    private final RewardRuleRepository ruleRepository;
    private final RewardMilestoneRepository milestoneRepository;
    private final RewardCapBucketRepository bucketRepository;
    private final AccountRepository accountRepository;
    private final CardholderRepository cardholderRepository;
    private final StatementRepository statementRepository;
    private final DateRangeResolver dateRangeResolver;

    public RewardTrackerService(RewardCalculationService calc, RewardRuleRepository ruleRepository,
                                RewardMilestoneRepository milestoneRepository, RewardCapBucketRepository bucketRepository,
                                AccountRepository accountRepository, CardholderRepository cardholderRepository,
                                StatementRepository statementRepository, DateRangeResolver dateRangeResolver) {
        this.calc = calc;
        this.ruleRepository = ruleRepository;
        this.milestoneRepository = milestoneRepository;
        this.bucketRepository = bucketRepository;
        this.accountRepository = accountRepository;
        this.cardholderRepository = cardholderRepository;
        this.statementRepository = statementRepository;
        this.dateRangeResolver = dateRangeResolver;
    }

    /** What one account has to answer, gathered before its single evaluation. */
    private static final class Need {
        final List<RewardRule> rules = new ArrayList<>();
        final List<RewardMilestone> milestones = new ArrayList<>();
        final List<RewardCapBucket> buckets = new ArrayList<>();
        final List<DateRange> totals = new ArrayList<>();
    }

    /** An account's finished evaluation and its report lines over everything it evaluated. */
    private record Evaluated(Account account, Evaluation eval, List<ReportLine> lines,
                             List<RewardRule> allRules,
                             Map<UUID, RewardReportResponse.MilestoneStatus> milestoneStatuses) {
    }

    @Transactional(readOnly = true)
    public RewardTrackersResponse track(RewardTrackersRequest request) {
        List<UUID> ruleIds = distinct(request.ruleIds());
        List<UUID> milestoneIds = distinct(request.milestoneIds());
        List<UUID> bucketIds = distinct(request.capBucketIds());
        Map<String, RewardTotalQuery> totalQueries = new LinkedHashMap<>();
        if (request.totals() != null) {
            for (RewardTotalQuery q : request.totals()) {
                if (q == null || q.period() == null || !PERIODS.contains(q.period())) {
                    throw new ValidationException("Unknown period. Use one of " + PERIODS + ".");
                }
                totalQueries.putIfAbsent(q.period() + "|" + q.accountId(), q);
            }
        }
        if (ruleIds.size() + milestoneIds.size() + bucketIds.size() + totalQueries.size() > MAX_ITEMS) {
            throw new ValidationException("At most " + MAX_ITEMS + " items can be asked for at once.");
        }

        LocalDate today = AppTime.today();
        UUID userId = UserContext.getCurrentUserId();

        Map<UUID, RewardRule> rules = ownedById(ruleIds.isEmpty() ? List.of() : ruleRepository.findAllById(ruleIds),
                RewardRule::getId, RewardRule::getUser, userId);
        Map<UUID, RewardMilestone> milestones = ownedById(
                milestoneIds.isEmpty() ? List.of() : milestoneRepository.findAllById(milestoneIds),
                RewardMilestone::getId, RewardMilestone::getUser, userId);
        Map<UUID, RewardCapBucket> buckets = ownedById(
                bucketIds.isEmpty() ? List.of() : bucketRepository.findAllById(bucketIds),
                RewardCapBucket::getId, RewardCapBucket::getUser, userId);

        boolean allCardsTotal = totalQueries.values().stream().anyMatch(q -> q.accountId() == null);
        Set<UUID> accountIds = new LinkedHashSet<>();
        rules.values().forEach(r -> accountIds.add(r.getAccount().getId()));
        milestones.values().forEach(m -> accountIds.add(m.getAccount().getId()));
        buckets.values().forEach(b -> accountIds.add(b.getAccount().getId()));
        totalQueries.values().forEach(q -> {
            if (q.accountId() != null) {
                accountIds.add(q.accountId());
            }
        });
        List<UUID> ruleAccountIds = allCardsTotal ? ruleRepository.findDistinctAccountIdsByUserId(userId) : List.of();
        accountIds.addAll(ruleAccountIds);
        Map<UUID, Account> accounts = ownedById(accountIds.isEmpty() ? List.of() : accountRepository.findAllById(accountIds),
                Account::getId, Account::getUser, userId);

        // ---- what each account has to answer
        Map<UUID, Need> needs = new LinkedHashMap<>();
        for (RewardRule rule : rules.values()) {
            UUID accountId = rule.getAccount().getId();
            if (accounts.containsKey(accountId) && rule.isActiveOn(today)) {
                needs.computeIfAbsent(accountId, k -> new Need()).rules.add(rule);
            }
        }
        for (RewardMilestone milestone : milestones.values()) {
            UUID accountId = milestone.getAccount().getId();
            if (accounts.containsKey(accountId) && milestone.isActiveOn(today)) {
                needs.computeIfAbsent(accountId, k -> new Need()).milestones.add(milestone);
            }
        }
        for (RewardCapBucket bucket : buckets.values()) {
            UUID accountId = bucket.getAccount().getId();
            if (accounts.containsKey(accountId)) {
                needs.computeIfAbsent(accountId, k -> new Need()).buckets.add(bucket);
            }
        }
        Map<String, DateRange> totalRanges = new HashMap<>();
        for (Map.Entry<String, RewardTotalQuery> e : totalQueries.entrySet()) {
            RewardTotalQuery q = e.getValue();
            DateRange range = resolvePeriod(q.period(), today);
            totalRanges.put(e.getKey(), range);
            if (q.accountId() != null) {
                if (accounts.containsKey(q.accountId())) {
                    needs.computeIfAbsent(q.accountId(), k -> new Need()).totals.add(range);
                }
            } else {
                for (UUID accountId : ruleAccountIds) {
                    if (accounts.containsKey(accountId)) {
                        needs.computeIfAbsent(accountId, k -> new Need()).totals.add(range);
                    }
                }
            }
        }

        Map<UUID, Evaluated> evaluated = evaluateAll(needs, accounts, today);

        // ---- answers, in the order asked
        List<RuleTrackerResponse> ruleOut = new ArrayList<>();
        for (UUID id : ruleIds) {
            RewardRule rule = rules.get(id);
            Account account = rule == null ? null : accounts.get(rule.getAccount().getId());
            ruleOut.add(rule == null || account == null ? ruleGone(id) : ruleTracker(rule, account, evaluated, today));
        }
        List<MilestoneTrackerResponse> milestoneOut = new ArrayList<>();
        for (UUID id : milestoneIds) {
            RewardMilestone milestone = milestones.get(id);
            Account account = milestone == null ? null : accounts.get(milestone.getAccount().getId());
            milestoneOut.add(milestone == null || account == null ? milestoneGone(id)
                    : milestoneTracker(milestone, account, evaluated, today));
        }
        List<CapTrackerResponse> capOut = new ArrayList<>();
        for (UUID id : bucketIds) {
            RewardCapBucket bucket = buckets.get(id);
            Account account = bucket == null ? null : accounts.get(bucket.getAccount().getId());
            capOut.add(bucket == null || account == null ? capGone(id) : capTracker(bucket, account, evaluated, today));
        }
        List<RewardTotalTrackerResponse> totalOut = new ArrayList<>();
        for (Map.Entry<String, RewardTotalQuery> e : totalQueries.entrySet()) {
            totalOut.add(totalTracker(e.getValue(), totalRanges.get(e.getKey()), accounts, ruleAccountIds, evaluated));
        }
        return new RewardTrackersResponse(today, ruleOut, milestoneOut, capOut, totalOut);
    }

    // ------------------------------------------------------------------ evaluation

    private Map<UUID, Evaluated> evaluateAll(Map<UUID, Need> needs, Map<UUID, Account> accounts, LocalDate today) {
        Map<UUID, Evaluated> out = new LinkedHashMap<>();
        if (needs.isEmpty()) {
            return out;
        }
        List<UUID> ids = new ArrayList<>(needs.keySet());
        Map<UUID, List<RewardRule>> rulesByAccount = ruleRepository.findByAccountIdInOrderByPriorityDesc(ids).stream()
                .collect(Collectors.groupingBy(r -> r.getAccount().getId()));
        Map<UUID, List<Cardholder>> cardholdersByAccount = cardholderRepository.findByAccountIdIn(ids).stream()
                .collect(Collectors.groupingBy(ch -> ch.getAccount().getId()));
        Map<UUID, List<Statement>> statementsByAccount = statementRepository
                .findByAccountIdInOrderByPeriodEndDescNullsLast(ids).stream()
                .collect(Collectors.groupingBy(st -> st.getAccount().getId()));

        for (UUID accountId : ids) {
            Need need = needs.get(accountId);
            Account account = accounts.get(accountId);
            List<RewardRule> allRules = rulesByAccount.getOrDefault(accountId, List.of());
            CardInputs inputs = new CardInputs(account, allRules, need.milestones,
                    cardholdersByAccount.getOrDefault(accountId, List.of()),
                    statementsByAccount.getOrDefault(accountId, List.of()));

            // A throw-away preparation (no query) gives the card's cycles, so the windows the items need
            // can be found; the real evaluation then spans all of them at once.
            Evaluation probe = calc.prepareEvaluation(inputs, today, today);
            LocalDate from = today;
            LocalDate to = today;
            List<Window> windows = new ArrayList<>();
            for (RewardRule rule : need.rules) {
                windows.add(calc.windowContaining(ruleWindowType(rule), today, probe, false));
                CapWindow capWindow = capWindowOf(rule);
                if (capWindow != null) {
                    windows.add(calc.windowContaining(capWindow, today, probe, false));
                }
            }
            for (RewardCapBucket bucket : need.buckets) {
                windows.add(calc.windowContaining(bucket.getWindowType(), today, probe, false));
            }
            for (Window w : windows) {
                from = w.start().isBefore(from) ? w.start() : from;
                to = w.end().isAfter(to) ? w.end() : to;
            }
            for (DateRange range : need.totals) {
                from = range.from().isBefore(from) ? range.from() : from;
                to = range.to().isAfter(to) ? range.to() : to;
            }

            Evaluation eval = calc.prepareEvaluation(inputs, from, to);
            calc.runEvaluation(eval, accountId);
            Map<UUID, RewardReportResponse.MilestoneStatus> statuses = new HashMap<>();
            if (!need.milestones.isEmpty()) {
                for (RewardReportResponse.MilestoneStatus s : calc.evaluateMilestones(eval, today, today)) {
                    statuses.putIfAbsent(s.milestoneId(), s);
                }
            }
            out.put(accountId, new Evaluated(account, eval, calc.reportLines(eval, from, to), allRules, statuses));
        }
        return out;
    }

    private CapWindow ruleWindowType(RewardRule rule) {
        CapWindow capWindow = capWindowOf(rule);
        return capWindow != null && capWindow != CapWindow.DAY ? capWindow : CapWindow.STATEMENT_CYCLE;
    }

    @Nullable
    private CapWindow capWindowOf(RewardRule rule) {
        return rule.hasPeriodCap() ? calc.effectiveCapWindow(rule) : null;
    }

    // ------------------------------------------------------------------ rules

    private RuleTrackerResponse ruleGone(UUID id) {
        return new RuleTrackerResponse(id, RewardTrackerStatus.GONE, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null);
    }

    private RuleTrackerResponse ruleTracker(RewardRule rule, Account account, Map<UUID, Evaluated> evaluated,
                                            LocalDate today) {
        LocalDate lastActiveDay = rule.getActiveTo() == null ? null : rule.getActiveTo().minusDays(1);
        if (!rule.isActiveOn(today)) {
            RewardTrackerStatus status = rule.getActiveFrom() != null && today.isBefore(rule.getActiveFrom())
                    ? RewardTrackerStatus.NOT_STARTED : RewardTrackerStatus.ENDED;
            return new RuleTrackerResponse(rule.getId(), status, account.getId(), account.getName(), rule.getName(),
                    rule.getActiveFrom(), lastActiveDay, null, null, null, null, null, null, null, null, null, null, null);
        }
        Evaluated ev = evaluated.get(account.getId());
        Evaluation eval = ev.eval();
        CapWindow type = ruleWindowType(rule);
        Window window = calc.windowContaining(type, today, eval, false);
        BigDecimal spend = ruleSpend(ev.lines(), rule.getId(), window.start(), window.end());
        BigDecimal earned = BigDecimal.ZERO;
        for (ReportLine rl : ev.lines()) {
            if (rule.getId().equals(rl.line().ruleId()) && inside(rl.line().effectiveDate(), window)
                    && rl.line().earned() != null) {
                earned = earned.add(rl.line().earned());
            }
        }
        String unit = RewardCalculationService.unitOf(rule);
        BigDecimal pointValue = account.getPointValueInr();
        BigDecimal earnedValue = RewardCalculationService.UNIT_POINTS.equals(unit) && pointValue == null ? null
                : RewardLineValues.valueInr(earned, unit, pointValue);

        RuleTrackerCap cap = null;
        CapWindow capWindowType = capWindowOf(rule);
        if (capWindowType != null) {
            Window capWindow = calc.windowContaining(capWindowType, today, eval, false);
            RewardCapBucket bucket = rule.getCapBucket();
            BigDecimal capAmount = calc.effectiveCap(rule);
            String capUnit = bucket != null ? unitOfType(bucket.getRewardType()) : unit;
            int shared = bucket == null ? 1 : (int) ev.allRules().stream()
                    .filter(r -> r.getCapBucket() != null && bucket.getId().equals(r.getCapBucket().getId())).count();
            List<TrackerCapUsage> usage = usage(RewardCalculationService.capOwner(rule), calc.effectiveCounterScope(rule),
                    capAmount, capWindow, eval, rule, capUnit);
            cap = new RuleTrackerCap(capAmount, capUnit, capWindowType, capWindow.start(), capWindow.end(),
                    fallback(capWindowType, capWindow), bucket == null ? null : bucket.getId(),
                    bucket == null ? null : bucket.getName(), shared, usage);
        }
        return new RuleTrackerResponse(rule.getId(), RewardTrackerStatus.OK, account.getId(), account.getName(),
                rule.getName(), rule.getActiveFrom(), lastActiveDay, type, window.start(), window.end(),
                fallback(type, window), daysLeft(today, window.end()), spend, earned, unit, pointValue,
                earnedValue, cap);
    }

    /**
     * Spend the rule counts (the reports' Rule basis measure): the basis of each of its lines dated inside
     * [from, to], each transaction once. The basis is the amount net of refunds, and of the convenience fee
     * when the rule excludes fees; unlike the Transaction amount measure it is not gated to a transaction's
     * first line, so a stacking rule shows its real spend.
     */
    static BigDecimal ruleSpend(Collection<ReportLine> lines, UUID ruleId, LocalDate from, LocalDate to) {
        BigDecimal spend = BigDecimal.ZERO;
        Set<UUID> counted = new java.util.HashSet<>();
        for (ReportLine rl : lines) {
            LocalDate date = rl.line().effectiveDate();
            if (ruleId.equals(rl.line().ruleId()) && !date.isBefore(from) && !date.isAfter(to)
                    && rl.line().basis() != null && counted.add(rl.line().transactionId())) {
                spend = spend.add(rl.line().basis());
            }
        }
        return spend;
    }

    // ------------------------------------------------------------------ milestones

    private MilestoneTrackerResponse milestoneGone(UUID id) {
        return new MilestoneTrackerResponse(id, RewardTrackerStatus.GONE, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null);
    }

    private MilestoneTrackerResponse milestoneTracker(RewardMilestone m, Account account,
                                                      Map<UUID, Evaluated> evaluated, LocalDate today) {
        RewardReportResponse.MilestoneStatus s = null;
        Evaluated ev = evaluated.get(account.getId());
        if (m.isActiveOn(today) && ev != null) {
            s = ev.milestoneStatuses().get(m.getId());
        }
        if (s == null) {
            RewardTrackerStatus status = m.getActiveFrom() != null && today.isBefore(m.getActiveFrom())
                    ? RewardTrackerStatus.NOT_STARTED : RewardTrackerStatus.ENDED;
            return new MilestoneTrackerResponse(m.getId(), status, account.getId(), account.getName(), m.getName(),
                    m.getWindowType(), null, null, null, null, m.getBasis(), null, null, null, null,
                    m.getPayoutType(), m.getRewardType(), null, null, null);
        }
        String fallback = null;
        if (m.getWindowType() != MilestoneWindow.ONE_TIME) {
            CapWindow type = m.getWindowType().asCapWindow();
            fallback = fallback(type, calc.windowContaining(type, today, ev.eval(), false));
        }
        BigDecimal payoutInr = null;
        if (m.getPayoutValue() != null) {
            if (m.getRewardType() == RewardType.POINTS) {
                payoutInr = account.getPointValueInr() == null ? null
                        : RewardLineValues.valueInr(m.getPayoutValue(), RewardCalculationService.UNIT_POINTS,
                        account.getPointValueInr());
            } else {
                payoutInr = RewardLineValues.valueInr(m.getPayoutValue(), RewardCalculationService.UNIT_RUPEES, null);
            }
        }
        return new MilestoneTrackerResponse(m.getId(), RewardTrackerStatus.OK, account.getId(), account.getName(),
                m.getName(), m.getWindowType(), s.windowStart(), s.windowEnd(), fallback,
                daysLeft(today, s.windowEnd()), s.basis(), s.threshold(), s.progress(),
                s.threshold().subtract(s.progress()).max(BigDecimal.ZERO), s.achieved(), s.payoutType(),
                s.rewardType(), s.payoutValue(), payoutInr, s.payoutDate());
    }

    // ------------------------------------------------------------------ caps

    private CapTrackerResponse capGone(UUID id) {
        return new CapTrackerResponse(id, RewardTrackerStatus.GONE, null, null, null, null, null, null, null, null,
                null, null, null, null);
    }

    private CapTrackerResponse capTracker(RewardCapBucket bucket, Account account, Map<UUID, Evaluated> evaluated,
                                          LocalDate today) {
        Evaluated ev = evaluated.get(account.getId());
        Window window = calc.windowContaining(bucket.getWindowType(), today, ev.eval(), false);
        List<String> ruleNames = ev.allRules().stream()
                .filter(r -> r.getCapBucket() != null && bucket.getId().equals(r.getCapBucket().getId()))
                .map(RewardRule::getName)
                .sorted(String.CASE_INSENSITIVE_ORDER)
                .toList();
        List<TrackerCapUsage> usage = usage("bucket|" + bucket.getId(), bucket.getCounterScope(), bucket.getCap(),
                window, ev.eval(), null, null);
        return new CapTrackerResponse(bucket.getId(), RewardTrackerStatus.OK, account.getId(), account.getName(),
                bucket.getName(), unitOfType(bucket.getRewardType()), bucket.getCap(), bucket.getWindowType(),
                window.start(), window.end(), fallback(bucket.getWindowType(), window),
                daysLeft(today, window.end()), ruleNames, usage);
    }

    /**
     * Used and remaining per counter of a cap in one window. The evaluation's counters are read directly
     * (not the capUsage report) so a window nobody has spent in yet still shows used 0.
     */
    private List<TrackerCapUsage> usage(String owner, CounterScope scope, BigDecimal cap, Window window,
                                        Evaluation eval, @Nullable RewardRule rateRule, @Nullable String capUnit) {
        List<TrackerCapUsage> out = new ArrayList<>();
        if (scope == CounterScope.PER_CARDHOLDER) {
            List<Cardholder> cardholders = new ArrayList<>(eval.allCardholders);
            cardholders.sort(Comparator.comparing(Cardholder::getDisplayName, String.CASE_INSENSITIVE_ORDER));
            for (Cardholder ch : cardholders) {
                out.add(usageEntry(ch.getId(), ch.getDisplayName(), used(eval, owner, ch.getId(), window), cap, rateRule,
                        capUnit));
            }
            BigDecimal unattributed = used(eval, owner, null, window);
            if (cardholders.isEmpty()) {
                // No cardholders to split by: the one card-wide counter.
                out.add(usageEntry(null, null, unattributed, cap, rateRule, capUnit));
            } else if (unattributed.signum() > 0) {
                out.add(usageEntry(null, RewardCalculationService.UNATTRIBUTED_LABEL, unattributed, cap, rateRule,
                        capUnit));
            }
        } else {
            out.add(usageEntry(null, null, used(eval, owner, null, window), cap, rateRule, capUnit));
        }
        return out;
    }

    private static BigDecimal used(Evaluation eval, String owner, @Nullable UUID cardholderId, Window window) {
        return eval.capUsed.getOrDefault(new CounterKey(owner, cardholderId, window.start()), BigDecimal.ZERO);
    }

    private static TrackerCapUsage usageEntry(@Nullable UUID cardholderId, @Nullable String label, BigDecimal used,
                                              BigDecimal cap, @Nullable RewardRule rateRule, @Nullable String capUnit) {
        BigDecimal remaining = cap.subtract(used).max(BigDecimal.ZERO);
        return new TrackerCapUsage(cardholderId, label, used, remaining,
                rateRule == null ? null : spendToMax(rateRule, capUnit, remaining));
    }

    /** Extra eligible spend that earns up to the cap; null when the rule's rate cannot be turned into one. */
    @Nullable
    static BigDecimal spendToMax(RewardRule rule, @Nullable String capUnit, BigDecimal remaining) {
        if (rule.isTiered() || capUnit == null || !capUnit.equals(RewardCalculationService.unitOf(rule))) {
            return null;
        }
        BigDecimal spend;
        if (rule.getAccrualType() == AccrualType.PERCENT) {
            BigDecimal rate = rule.getPercentRate();
            if (rate == null || rate.signum() <= 0) {
                return null;
            }
            spend = remaining.multiply(BigDecimal.valueOf(100)).divide(rate, 2, RoundingMode.HALF_UP);
        } else if (rule.getAccrualType() == AccrualType.SLAB) {
            BigDecimal points = rule.getPointsPerSlab();
            BigDecimal slab = rule.getSlabSize();
            if (points == null || points.signum() <= 0 || slab == null || slab.signum() <= 0) {
                return null;
            }
            spend = remaining.multiply(slab).divide(points, 2, RoundingMode.HALF_UP);
        } else {
            return null;
        }
        return remaining.signum() == 0 ? BigDecimal.ZERO.setScale(2) : spend;
    }

    // ------------------------------------------------------------------ totals

    private RewardTotalTrackerResponse totalTracker(RewardTotalQuery q, DateRange range, Map<UUID, Account> accounts,
                                                    List<UUID> ruleAccountIds, Map<UUID, Evaluated> evaluated) {
        List<UUID> cardIds;
        Account single = null;
        if (q.accountId() != null) {
            single = accounts.get(q.accountId());
            if (single == null) {
                return new RewardTotalTrackerResponse(q.period(), q.accountId(), null, RewardTrackerStatus.GONE,
                        null, null, null, null, List.of());
            }
            cardIds = List.of(single.getId());
        } else {
            cardIds = ruleAccountIds;
        }
        BigDecimal zero = RewardLineValues.valueInr(null, null, null);
        BigDecimal valueSum = zero;
        BigDecimal cashSum = zero;
        List<RewardTotalCard> cards = new ArrayList<>();
        for (UUID id : cardIds) {
            Evaluated ev = evaluated.get(id);
            if (ev == null) {
                continue;
            }
            BigDecimal pointValue = ev.account().getPointValueInr();
            BigDecimal cash = zero;
            BigDecimal points = BigDecimal.ZERO;
            BigDecimal pointsValue = zero;
            for (ReportLine rl : ev.lines()) {
                LocalDate date = rl.line().effectiveDate();
                if (date.isBefore(range.from()) || date.isAfter(range.to())) {
                    continue;
                }
                BigDecimal earned = rl.line().earned() != null ? rl.line().earned() : BigDecimal.ZERO;
                BigDecimal value = RewardLineValues.valueInr(earned, rl.line().earnedUnit(), pointValue);
                if (RewardCalculationService.UNIT_POINTS.equals(rl.line().earnedUnit())) {
                    points = points.add(earned);
                    pointsValue = pointsValue.add(value);
                } else {
                    cash = cash.add(value);
                }
            }
            if (cash.signum() == 0 && points.signum() == 0) {
                continue;
            }
            BigDecimal value = cash.add(pointsValue);
            cards.add(new RewardTotalCard(id, ev.account().getName(), cash, points, pointValue,
                    pointValue == null ? null : pointsValue, value));
            valueSum = valueSum.add(value);
            cashSum = cashSum.add(cash);
        }
        cards.sort(Comparator.comparing(RewardTotalCard::valueInr).reversed());
        return new RewardTotalTrackerResponse(q.period(), q.accountId(), single == null ? null : single.getName(),
                RewardTrackerStatus.OK, range.from(), range.to(), valueSum, cashSum, cards);
    }

    private DateRange resolvePeriod(String period, LocalDate today) {
        if ("last_12_months".equals(period)) {
            return dateRangeResolver.resolveRelative("last_x_months",
                    JsonNodeFactory.instance.objectNode().put("amount", 12), today);
        }
        return dateRangeResolver.resolveRelative(period, null, today);
    }

    // ------------------------------------------------------------------ helpers

    private static boolean inside(LocalDate date, Window window) {
        return !date.isBefore(window.start()) && !date.isAfter(window.end());
    }

    private static int daysLeft(LocalDate today, LocalDate windowEnd) {
        return (int) Math.max(0, ChronoUnit.DAYS.between(today, windowEnd));
    }

    @Nullable
    private static String fallback(CapWindow type, Window window) {
        if (!window.cycleFallback()) {
            return null;
        }
        return type == CapWindow.ANNIVERSARY_YEAR ? FALLBACK_YEAR : FALLBACK_MONTH;
    }

    private static String unitOfType(RewardType type) {
        return type == RewardType.POINTS ? RewardCalculationService.UNIT_POINTS : RewardCalculationService.UNIT_RUPEES;
    }

    private static List<UUID> distinct(@Nullable List<UUID> ids) {
        return ids == null ? List.of() : ids.stream().filter(java.util.Objects::nonNull).distinct().toList();
    }

    /** Rows of the current user only, by id: a foreign row is indistinguishable from a missing one. */
    private static <T> Map<UUID, T> ownedById(Collection<T> rows, Function<T, UUID> id,
                                              Function<T, com.financeos.domain.user.User> owner, UUID userId) {
        Map<UUID, T> out = new LinkedHashMap<>();
        for (T row : rows) {
            com.financeos.domain.user.User u = owner.apply(row);
            if (u != null && userId != null && userId.equals(u.getId())) {
                out.put(id.apply(row), row);
            }
        }
        return out;
    }
}

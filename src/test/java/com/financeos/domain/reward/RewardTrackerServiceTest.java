package com.financeos.domain.reward;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.financeos.api.reward.dto.CapTrackerResponse;
import com.financeos.api.reward.dto.MilestoneTrackerResponse;
import com.financeos.api.reward.dto.RewardTotalCard;
import com.financeos.api.reward.dto.RewardTotalQuery;
import com.financeos.api.reward.dto.RewardTotalTrackerResponse;
import com.financeos.api.reward.dto.RewardTrackerStatus;
import com.financeos.api.reward.dto.RewardTrackersRequest;
import com.financeos.api.reward.dto.RewardTrackersResponse;
import com.financeos.api.reward.dto.RuleTrackerResponse;
import com.financeos.api.reward.dto.TrackerCapUsage;
import com.financeos.core.exception.ValidationException;
import com.financeos.core.security.UserContext;
import com.financeos.core.time.AppTime;
import com.financeos.domain.account.Account;
import com.financeos.domain.account.AccountRepository;
import com.financeos.domain.account.AccountType;
import com.financeos.domain.account.card.Card;
import com.financeos.domain.account.card.Cardholder;
import com.financeos.domain.account.card.CardholderRepository;
import com.financeos.domain.account.card.CardholderRole;
import com.financeos.domain.report.datasource.impl.RewardEarningsDatasource;
import com.financeos.domain.report.datasource.impl.RewardReportSupport;
import com.financeos.domain.report.engine.DateRangeResolver;
import com.financeos.domain.statement.Statement;
import com.financeos.domain.statement.StatementRepository;
import com.financeos.domain.statement.StatementVerdict;
import com.financeos.domain.transaction.Transaction;
import com.financeos.domain.transaction.TransactionRepository;
import com.financeos.domain.transaction.TransactionSource;
import com.financeos.domain.transaction.TransactionType;
import com.financeos.domain.transaction.link.TransactionLinkRepository;
import com.financeos.domain.user.User;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * The batched tracker endpoint's service: window rules, cap usage, totals, GONE handling, the
 * one-evaluation-per-account cost guarantee, and parity with the reward_earnings report datasource.
 * Today is 2026-10-19. Names and amounts are invented.
 */
@ExtendWith(MockitoExtension.class)
class RewardTrackerServiceTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 10, 19);

    @Mock private RewardRuleRepository ruleRepository;
    @Mock private RewardRuleService rewardRuleService;
    @Mock private RewardMilestoneRepository milestoneRepository;
    @Mock private RewardMilestoneService rewardMilestoneService;
    @Mock private RewardCapBucketRepository bucketRepository;
    @Mock private TransactionRepository transactionRepository;
    @Mock private TransactionLinkRepository transactionLinkRepository;
    @Mock private StatementRepository statementRepository;
    @Mock private AccountRepository accountRepository;
    @Mock private CardholderRepository cardholderRepository;

    private RewardCalculationService calc;
    private RewardTrackerService service;
    private User user;
    private User other;
    private int seq = 0;

    private final Map<UUID, Account> accounts = new LinkedHashMap<>();
    private final Map<UUID, RewardRule> rules = new LinkedHashMap<>();
    private final Map<UUID, RewardMilestone> milestones = new LinkedHashMap<>();
    private final Map<UUID, RewardCapBucket> buckets = new LinkedHashMap<>();
    private final Map<UUID, List<Transaction>> txns = new LinkedHashMap<>();
    private final Map<UUID, List<Cardholder>> cardholders = new LinkedHashMap<>();
    private final Map<UUID, List<Statement>> statements = new LinkedHashMap<>();

    @BeforeEach
    void setUp() {
        ZoneId zone = ZoneId.of("Asia/Kolkata");
        AppTime.useClock(Clock.fixed(TODAY.atTime(12, 0).atZone(zone).toInstant(), zone));
        user = new User();
        user.setId(UUID.randomUUID());
        other = new User();
        other.setId(UUID.randomUUID());
        UserContext.setCurrentUserId(user.getId());

        lenient().when(rewardMilestoneService.parseEligibility(any())).thenReturn(MilestoneEligibility.EMPTY);
        lenient().when(transactionLinkRepository.findLinkIdsByMemberTransactionIds(any())).thenReturn(List.of());
        lenient().when(accountRepository.findAllById(any())).thenAnswer(i -> pick(accounts, i.getArgument(0)));
        lenient().when(accountRepository.findById(any())).thenAnswer(i -> java.util.Optional.ofNullable(accounts.get(i.getArgument(0))));
        lenient().when(ruleRepository.findAllById(any())).thenAnswer(i -> pick(rules, i.getArgument(0)));
        lenient().when(milestoneRepository.findAllById(any())).thenAnswer(i -> pick(milestones, i.getArgument(0)));
        lenient().when(bucketRepository.findAllById(any())).thenAnswer(i -> pick(buckets, i.getArgument(0)));
        lenient().when(ruleRepository.findByAccountIdInOrderByPriorityDesc(any())).thenAnswer(i -> {
            Collection<UUID> ids = i.getArgument(0);
            return rules.values().stream().filter(r -> ids.contains(r.getAccount().getId()))
                    .sorted(Comparator.comparingInt(RewardRule::getPriority).reversed()).toList();
        });
        // Per-card reads, used by the report datasource the parity test compares against.
        lenient().when(ruleRepository.findByAccountIdOrderByPriorityDesc(any())).thenAnswer(i -> rules.values().stream()
                .filter(r -> r.getAccount().getId().equals(i.getArgument(0)))
                .sorted(Comparator.comparingInt(RewardRule::getPriority).reversed()).toList());
        lenient().when(cardholderRepository.findByAccountId(any())).thenAnswer(i ->
                cardholders.getOrDefault(i.getArgument(0), List.of()));
        lenient().when(statementRepository.findByAccountIdOrderByPeriodEndDescNullsLast(any())).thenAnswer(i ->
                statements.getOrDefault(i.getArgument(0), List.of()));
        lenient().when(ruleRepository.findDistinctAccountIdsByUserId(any())).thenAnswer(i ->
                rules.values().stream().map(r -> r.getAccount().getId()).distinct().toList());
        lenient().when(cardholderRepository.findByAccountIdIn(any())).thenAnswer(i -> {
            Collection<UUID> ids = i.getArgument(0);
            return cardholders.entrySet().stream().filter(e -> ids.contains(e.getKey()))
                    .flatMap(e -> e.getValue().stream()).toList();
        });
        lenient().when(statementRepository.findByAccountIdInOrderByPeriodEndDescNullsLast(any())).thenAnswer(i -> {
            Collection<UUID> ids = i.getArgument(0);
            return statements.entrySet().stream().filter(e -> ids.contains(e.getKey()))
                    .flatMap(e -> e.getValue().stream()).toList();
        });
        lenient().when(transactionRepository.findForRewardEvaluation(any(), any(), any())).thenAnswer(i -> {
            UUID id = i.getArgument(0);
            LocalDate from = i.getArgument(1);
            LocalDate to = i.getArgument(2);
            return txns.getOrDefault(id, List.of()).stream()
                    .filter(t -> !t.getDate().isBefore(from) && !t.getDate().isAfter(to)).toList();
        });
        calc = new RewardCalculationService(ruleRepository, rewardRuleService, milestoneRepository,
                rewardMilestoneService, transactionRepository, transactionLinkRepository, statementRepository,
                accountRepository, cardholderRepository);
        service = new RewardTrackerService(calc, ruleRepository, milestoneRepository, bucketRepository,
                accountRepository, cardholderRepository, statementRepository, new DateRangeResolver(4));
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
        AppTime.reset();
    }

    private static <T> List<T> pick(Map<UUID, T> store, Collection<UUID> ids) {
        return ids.stream().map(store::get).filter(Objects::nonNull).toList();
    }

    // ------------------------------------------------------------------ fixtures

    private Account card(String name) {
        Account a = new Account(name, AccountType.credit_card);
        a.setId(UUID.randomUUID());
        a.setUser(user);
        accounts.put(a.getId(), a);
        return a;
    }

    private RewardRule percentRule(Account card, String name, String rate) {
        RewardRule r = new RewardRule();
        r.setId(UUID.randomUUID());
        r.setUser(user);
        r.setAccount(card);
        r.setName(name);
        r.setPriority(100);
        r.setStacking(RuleStacking.EXCLUSIVE);
        r.setRewardType(RewardType.CASH);
        r.setAccrualType(AccrualType.PERCENT);
        r.setPercentRate(new BigDecimal(rate));
        r.setCounterScope(CounterScope.ACCOUNT);
        rules.put(r.getId(), r);
        return r;
    }

    private RewardCapBucket bucket(Account card, String name, String cap, CapWindow window) {
        RewardCapBucket b = new RewardCapBucket();
        b.setId(UUID.randomUUID());
        b.setUser(user);
        b.setAccount(card);
        b.setName(name);
        b.setCap(new BigDecimal(cap));
        b.setRewardType(RewardType.CASH);
        b.setWindowType(window);
        b.setCounterScope(CounterScope.ACCOUNT);
        buckets.put(b.getId(), b);
        return b;
    }

    private RewardMilestone milestone(Account card, String name, MilestoneWindow window, String threshold) {
        RewardMilestone m = new RewardMilestone();
        m.setId(UUID.randomUUID());
        m.setUser(user);
        m.setAccount(card);
        m.setName(name);
        m.setWindowType(window);
        m.setBasis(MilestoneBasis.SPEND);
        m.setThreshold(new BigDecimal(threshold));
        m.setRewardType(RewardType.CASH);
        m.setPayoutType(MilestonePayoutType.CASH_VALUE);
        m.setPayoutValue(new BigDecimal("100"));
        m.setPayoutTiming(MilestonePayoutTiming.WINDOW_END);
        milestones.put(m.getId(), m);
        return m;
    }

    private Transaction spend(Account card, LocalDate date, String amount) {
        Transaction t = new Transaction();
        t.setId(new UUID(0L, ++seq));
        t.setUser(user);
        t.setAccount(card);
        t.setDate(date);
        t.setAmount(new BigDecimal(amount));
        t.setType(TransactionType.DEBIT);
        t.setSource(TransactionSource.manual);
        t.setDescription("Spend");
        txns.computeIfAbsent(card.getId(), k -> new ArrayList<>()).add(t);
        return t;
    }

    private Cardholder cardholder(Account card, String name, CardholderRole role) {
        Cardholder ch = new Cardholder();
        ch.setId(UUID.randomUUID());
        ch.setUser(user);
        ch.setAccount(card);
        ch.setRole(role);
        ch.setPersonName(name);
        cardholders.computeIfAbsent(card.getId(), k -> new ArrayList<>()).add(ch);
        return ch;
    }

    private void spendBy(Cardholder ch, Account card, LocalDate date, String amount) {
        Transaction t = spend(card, date, amount);
        Card physical = new Card();
        physical.setId(UUID.randomUUID());
        physical.setCardholder(ch);
        t.setCard(physical);
    }

    private void statement(Account card, LocalDate start, LocalDate end) {
        Statement s = new Statement();
        s.setAccount(card);
        s.setPeriodStart(start);
        s.setPeriodEnd(end);
        s.setVerdict(StatementVerdict.AUTO_INGEST);
        statements.computeIfAbsent(card.getId(), k -> new ArrayList<>()).add(s);
    }

    private static RewardTrackersRequest rulesOf(UUID... ids) {
        return new RewardTrackersRequest(List.of(ids), null, null, null);
    }

    private static RewardTrackersRequest milestonesOf(UUID... ids) {
        return new RewardTrackersRequest(null, List.of(ids), null, null);
    }

    private static RewardTrackersRequest capsOf(UUID... ids) {
        return new RewardTrackersRequest(null, null, List.of(ids), null);
    }

    private static RewardTrackersRequest totalsOf(RewardTotalQuery... q) {
        return new RewardTrackersRequest(null, null, null, List.of(q));
    }

    private RuleTrackerResponse rule(RewardRule r) {
        return service.track(rulesOf(r.getId())).rules().get(0);
    }

    // ------------------------------------------------------------------ 1. rule tracker

    @Test
    void uncappedRuleUsesTheStatementCycle() {
        Account a = card("Card A");
        RewardRule r = percentRule(a, "Base", "2");
        statement(a, LocalDate.of(2026, 9, 16), LocalDate.of(2026, 10, 15));
        spend(a, LocalDate.of(2026, 10, 17), "1000");
        spend(a, LocalDate.of(2026, 10, 10), "5000");   // previous cycle: not counted

        RuleTrackerResponse t = rule(r);

        assertThat(t.status()).isEqualTo(RewardTrackerStatus.OK);
        assertThat(t.windowType()).isEqualTo(CapWindow.STATEMENT_CYCLE);
        assertThat(t.windowStart()).isEqualTo(LocalDate.of(2026, 10, 16));
        assertThat(t.windowEnd()).isAfter(TODAY);
        assertThat(t.fallback()).isNull();
        assertThat(t.spend()).isEqualByComparingTo("1000");
        assertThat(t.earned()).isEqualByComparingTo("20");
        assertThat(t.unit()).isEqualTo("RUPEES");
        assertThat(t.earnedValueInr()).isEqualByComparingTo("20.00");
        assertThat(t.cap()).isNull();
        assertThat(t.daysLeft()).isEqualTo((int) java.time.temporal.ChronoUnit.DAYS.between(TODAY, t.windowEnd()));
    }

    @Test
    void cardWithoutStatementsFallsBackToTheCalendarMonth() {
        Account a = card("Card A");
        RewardRule r = percentRule(a, "Base", "2");
        spend(a, LocalDate.of(2026, 10, 3), "1000");

        RuleTrackerResponse t = rule(r);

        assertThat(t.windowStart()).isEqualTo(LocalDate.of(2026, 10, 1));
        assertThat(t.windowEnd()).isEqualTo(LocalDate.of(2026, 10, 31));
        assertThat(t.fallback()).isEqualTo("CALENDAR_MONTH");
        assertThat(t.daysLeft()).isEqualTo(12);
        assertThat(t.spend()).isEqualByComparingTo("1000");
    }

    @Test
    void cappedRuleUsesItsCapWindow_andACapPerDayStillTracksTheCycle() {
        Account a = card("Card A");
        RewardRule quarterly = percentRule(a, "Quarterly", "2");
        quarterly.setPeriodCap(new BigDecimal("500"));
        quarterly.setCapWindow(CapWindow.QUARTER);
        RewardRule daily = percentRule(a, "Daily", "1");
        daily.setPeriodCap(new BigDecimal("500"));
        daily.setCapWindow(CapWindow.DAY);
        daily.setPriority(50);
        spend(a, LocalDate.of(2026, 8, 20), "1000");   // earlier quarter

        RuleTrackerResponse q = rule(quarterly);
        RuleTrackerResponse d = rule(daily);

        assertThat(q.windowType()).isEqualTo(CapWindow.QUARTER);
        assertThat(q.windowStart()).isEqualTo(LocalDate.of(2026, 10, 1));
        assertThat(q.windowEnd()).isEqualTo(LocalDate.of(2026, 12, 31));
        assertThat(q.cap().window()).isEqualTo(CapWindow.QUARTER);
        assertThat(d.windowType()).isEqualTo(CapWindow.STATEMENT_CYCLE);
        assertThat(d.cap().window()).isEqualTo(CapWindow.DAY);
        assertThat(d.cap().windowStart()).isEqualTo(TODAY);
        assertThat(d.cap().windowEnd()).isEqualTo(TODAY);
    }

    @Test
    void bucketCapWinsOverInlineCap_andCountsTheRulesSharingIt() {
        Account a = card("Card A");
        RewardCapBucket b = bucket(a, "Shared cap", "200", CapWindow.CALENDAR_MONTH);
        RewardRule first = percentRule(a, "First", "2");
        first.setPeriodCap(new BigDecimal("50"));
        first.setCapWindow(CapWindow.QUARTER);
        first.setCapBucket(b);
        RewardRule second = percentRule(a, "Second", "5");
        second.setCapBucket(b);
        RewardRule own = percentRule(a, "Own", "1");
        own.setPeriodCap(new BigDecimal("80"));
        own.setCapWindow(CapWindow.CALENDAR_MONTH);

        var shared = rule(first).cap();
        var inline = rule(own).cap();

        assertThat(shared.cap()).isEqualByComparingTo("200");
        assertThat(shared.window()).isEqualTo(CapWindow.CALENDAR_MONTH);
        assertThat(shared.bucketId()).isEqualTo(b.getId());
        assertThat(shared.bucketName()).isEqualTo("Shared cap");
        assertThat(shared.sharedRuleCount()).isEqualTo(2);
        assertThat(inline.cap()).isEqualByComparingTo("80");
        assertThat(inline.bucketId()).isNull();
        assertThat(inline.bucketName()).isNull();
        assertThat(inline.sharedRuleCount()).isEqualTo(1);
    }

    @Test
    void windowWithNoUsageStillShowsUsedZeroAndTheFullCap_withPercentSpendToMax() {
        Account a = card("Card A");
        RewardRule r = percentRule(a, "Capped", "2");
        r.setPeriodCap(new BigDecimal("100"));
        r.setCapWindow(CapWindow.CALENDAR_MONTH);

        TrackerCapUsage u = rule(r).cap().usage().get(0);

        assertThat(rule(r).cap().usage()).hasSize(1);
        assertThat(u.cardholderId()).isNull();
        assertThat(u.used()).isEqualByComparingTo("0");
        assertThat(u.remaining()).isEqualByComparingTo("100");
        assertThat(u.spendToMax()).isEqualByComparingTo("5000.00");
    }

    @Test
    void percentSpendToMaxIsWhatIsLeftDividedByTheRate() {
        Account a = card("Card A");
        RewardRule r = percentRule(a, "Capped", "2");
        r.setPeriodCap(new BigDecimal("100"));
        r.setCapWindow(CapWindow.CALENDAR_MONTH);
        spend(a, LocalDate.of(2026, 10, 2), "1000");
        spend(a, LocalDate.of(2026, 10, 3), "1000");

        TrackerCapUsage u = rule(r).cap().usage().get(0);

        assertThat(u.used()).isEqualByComparingTo("40");
        assertThat(u.remaining()).isEqualByComparingTo("60");
        assertThat(u.spendToMax()).isEqualByComparingTo("3000.00");
    }

    @Test
    void slabSpendToMaxIsWhatIsLeftOverPointsPerSlabTimesSlabSize() {
        Account a = card("Card A");
        RewardRule r = percentRule(a, "Slab", "1");
        r.setAccrualType(AccrualType.SLAB);
        r.setPercentRate(null);
        r.setRewardType(RewardType.POINTS);
        r.setSlabSize(new BigDecimal("100"));
        r.setPointsPerSlab(new BigDecimal("2"));
        r.setPeriodCap(new BigDecimal("50"));
        r.setCapWindow(CapWindow.CALENDAR_MONTH);
        spend(a, LocalDate.of(2026, 10, 2), "1000");   // 10 slabs x 2 = 20 points

        RuleTrackerResponse t = rule(r);

        assertThat(t.unit()).isEqualTo("POINTS");
        assertThat(t.cap().unit()).isEqualTo("POINTS");
        assertThat(t.cap().usage().get(0).used()).isEqualByComparingTo("20");
        assertThat(t.cap().usage().get(0).remaining()).isEqualByComparingTo("30");
        assertThat(t.cap().usage().get(0).spendToMax()).isEqualByComparingTo("1500.00");
    }

    @Test
    void tieredRuleAndRuleWithoutARateHaveNoSpendToMax() {
        Account a = card("Card A");
        RewardRule tiered = percentRule(a, "Tiered", "2");
        tiered.setTiers("[]");
        tiered.setTierWindow(CapWindow.CALENDAR_MONTH);
        tiered.setPeriodCap(new BigDecimal("100"));
        tiered.setCapWindow(CapWindow.CALENDAR_MONTH);
        org.mockito.Mockito.when(rewardRuleService.parseTiers(tiered))
                .thenReturn(List.of(new RewardTier(null, new BigDecimal("2"))));
        RewardRule noRate = percentRule(a, "No rate", "2");
        noRate.setPercentRate(null);
        noRate.setPeriodCap(new BigDecimal("100"));
        noRate.setCapWindow(CapWindow.CALENDAR_MONTH);
        noRate.setPriority(10);
        tiered.setPriority(20);

        assertThat(rule(tiered).cap().usage().get(0).spendToMax()).isNull();
        assertThat(rule(noRate).cap().usage().get(0).spendToMax()).isNull();
        assertThat(rule(tiered).cap().usage().get(0).remaining()).isEqualByComparingTo("100");
    }

    @Test
    void exhaustedCapHasNothingRemainingAndNoSpendLeftToMax() {
        Account a = card("Card A");
        RewardRule r = percentRule(a, "Capped", "2");
        r.setPeriodCap(new BigDecimal("30"));
        r.setCapWindow(CapWindow.CALENDAR_MONTH);
        spend(a, LocalDate.of(2026, 10, 2), "3000");   // 60 earned, clamped to 30

        RuleTrackerResponse t = rule(r);
        TrackerCapUsage u = t.cap().usage().get(0);

        assertThat(t.earned()).isEqualByComparingTo("30");
        assertThat(u.used()).isEqualByComparingTo("30");
        assertThat(u.remaining()).isEqualByComparingTo("0");
        assertThat(u.spendToMax()).isEqualByComparingTo("0");
    }

    @Test
    void perCardholderCapHasOneUsageEntryPerCardholder() {
        Account a = card("Card A");
        Cardholder asha = cardholder(a, "Asha", CardholderRole.PRIMARY);
        Cardholder ravi = cardholder(a, "Ravi", CardholderRole.ADDON);
        RewardRule r = percentRule(a, "Capped", "2");
        r.setPeriodCap(new BigDecimal("100"));
        r.setCapWindow(CapWindow.CALENDAR_MONTH);
        r.setCounterScope(CounterScope.PER_CARDHOLDER);
        spendBy(asha, a, LocalDate.of(2026, 10, 2), "1000");
        spendBy(asha, a, LocalDate.of(2026, 10, 3), "1000");

        List<TrackerCapUsage> usage = rule(r).cap().usage();

        assertThat(usage).extracting(TrackerCapUsage::cardholderLabel).containsExactly("Asha", "Ravi");
        assertThat(usage.get(0).cardholderId()).isEqualTo(asha.getId());
        assertThat(usage.get(0).used()).isEqualByComparingTo("40");
        assertThat(usage.get(0).remaining()).isEqualByComparingTo("60");
        assertThat(usage.get(1).cardholderId()).isEqualTo(ravi.getId());
        assertThat(usage.get(1).used()).isEqualByComparingTo("0");
        assertThat(usage.get(1).remaining()).isEqualByComparingTo("100");
    }

    @Test
    void pointsRuleIsValuedOnlyWhenTheCardHasAPointValue() {
        Account valued = card("Valued");
        valued.setPointValueInr(new BigDecimal("0.5"));
        Account unvalued = card("Unvalued");
        RewardRule v = percentRule(valued, "Pts", "2");
        v.setRewardType(RewardType.POINTS);
        RewardRule u = percentRule(unvalued, "Pts", "2");
        u.setRewardType(RewardType.POINTS);
        spend(valued, LocalDate.of(2026, 10, 2), "1000");
        spend(unvalued, LocalDate.of(2026, 10, 2), "1000");

        RewardTrackersResponse r = service.track(rulesOf(v.getId(), u.getId()));

        assertThat(r.rules().get(0).unit()).isEqualTo("POINTS");
        assertThat(r.rules().get(0).earned()).isEqualByComparingTo("20");
        assertThat(r.rules().get(0).pointValueInr()).isEqualByComparingTo("0.5");
        assertThat(r.rules().get(0).earnedValueInr()).isEqualByComparingTo("10.00");
        assertThat(r.rules().get(1).earned()).isEqualByComparingTo("20");
        assertThat(r.rules().get(1).pointValueInr()).isNull();
        assertThat(r.rules().get(1).earnedValueInr()).isNull();
    }

    @Test
    void ruleOutsideItsActiveDatesKeepsIdentityButNoFigures() {
        Account a = card("Card A");
        RewardRule future = percentRule(a, "Future", "2");
        future.setActiveFrom(LocalDate.of(2026, 11, 1));
        RewardRule over = percentRule(a, "Over", "2");
        over.setActiveFrom(LocalDate.of(2026, 1, 1));
        over.setActiveTo(LocalDate.of(2026, 10, 19));   // exclusive: last active day is the 18th
        RewardRule lastDay = percentRule(a, "Last day", "2");
        lastDay.setActiveTo(LocalDate.of(2026, 10, 20));

        RewardTrackersResponse r = service.track(rulesOf(future.getId(), over.getId(), lastDay.getId()));

        RuleTrackerResponse f = r.rules().get(0);
        assertThat(f.status()).isEqualTo(RewardTrackerStatus.NOT_STARTED);
        assertThat(f.name()).isEqualTo("Future");
        assertThat(f.accountName()).isEqualTo("Card A");
        assertThat(f.activeFrom()).isEqualTo(LocalDate.of(2026, 11, 1));
        assertThat(f.spend()).isNull();
        assertThat(f.windowStart()).isNull();
        assertThat(f.cap()).isNull();
        assertThat(f.windowEnd()).isNull();
        assertThat(f.daysLeft()).isNull();
        assertThat(f.earned()).isNull();
        assertThat(f.unit()).isNull();
        RuleTrackerResponse o = r.rules().get(1);
        assertThat(o.status()).isEqualTo(RewardTrackerStatus.ENDED);
        assertThat(o.activeTo()).isEqualTo(LocalDate.of(2026, 10, 18));
        assertThat(o.earned()).isNull();
        assertThat(r.rules().get(2).status()).isEqualTo(RewardTrackerStatus.OK);
    }

    // ------------------------------------------------------------------ 2. milestone tracker

    @Test
    void milestoneInProgress() {
        Account a = card("Card A");
        RewardMilestone m = milestone(a, "Spend goal", MilestoneWindow.CALENDAR_MONTH, "5000");
        spend(a, LocalDate.of(2026, 10, 2), "1000");
        spend(a, LocalDate.of(2026, 10, 9), "1000");
        spend(a, LocalDate.of(2026, 9, 28), "9000");   // other month

        MilestoneTrackerResponse t = service.track(milestonesOf(m.getId())).milestones().get(0);

        assertThat(t.status()).isEqualTo(RewardTrackerStatus.OK);
        assertThat(t.windowStart()).isEqualTo(LocalDate.of(2026, 10, 1));
        assertThat(t.windowEnd()).isEqualTo(LocalDate.of(2026, 10, 31));
        assertThat(t.daysLeft()).isEqualTo(12);
        assertThat(t.fallback()).isNull();
        assertThat(t.progress()).isEqualByComparingTo("2000");
        assertThat(t.threshold()).isEqualByComparingTo("5000");
        assertThat(t.remaining()).isEqualByComparingTo("3000");
        assertThat(t.achieved()).isFalse();
        assertThat(t.payoutDate()).isNull();
        assertThat(t.payoutValue()).isEqualByComparingTo("100");
        assertThat(t.payoutValueInr()).isEqualByComparingTo("100.00");
        assertThat(t.accountName()).isEqualTo("Card A");
    }

    @Test
    void achievedMilestoneHasNothingRemainingAndAPayoutDate() {
        Account a = card("Card A");
        RewardMilestone m = milestone(a, "Spend goal", MilestoneWindow.CALENDAR_MONTH, "1500");
        spend(a, LocalDate.of(2026, 10, 2), "1000");
        spend(a, LocalDate.of(2026, 10, 9), "1000");

        MilestoneTrackerResponse t = service.track(milestonesOf(m.getId())).milestones().get(0);

        assertThat(t.achieved()).isTrue();
        assertThat(t.remaining()).isEqualByComparingTo("0");
        assertThat(t.payoutDate()).isEqualTo(LocalDate.of(2026, 10, 31));
    }

    @Test
    void pointsPayoutIsValuedOnlyWithAPointValue() {
        Account valued = card("Valued");
        valued.setPointValueInr(new BigDecimal("0.25"));
        Account unvalued = card("Unvalued");
        RewardMilestone a = milestone(valued, "Pts", MilestoneWindow.CALENDAR_MONTH, "5000");
        a.setRewardType(RewardType.POINTS);
        a.setPayoutValue(new BigDecimal("1000"));
        RewardMilestone b = milestone(unvalued, "Pts", MilestoneWindow.CALENDAR_MONTH, "5000");
        b.setRewardType(RewardType.POINTS);
        b.setPayoutValue(new BigDecimal("1000"));

        List<MilestoneTrackerResponse> out = service.track(milestonesOf(a.getId(), b.getId())).milestones();

        assertThat(out.get(0).payoutValueInr()).isEqualByComparingTo("250.00");
        assertThat(out.get(1).payoutValue()).isEqualByComparingTo("1000");
        assertThat(out.get(1).payoutValueInr()).isNull();
    }

    @Test
    void oneTimeMilestoneUsesItsActiveRange() {
        Account a = card("Card A");
        RewardMilestone m = milestone(a, "Launch offer", MilestoneWindow.ONE_TIME, "5000");
        m.setActiveFrom(LocalDate.of(2026, 10, 1));
        m.setActiveTo(LocalDate.of(2026, 12, 1));   // exclusive: last day is 30 Nov
        spend(a, LocalDate.of(2026, 10, 5), "1500");

        MilestoneTrackerResponse t = service.track(milestonesOf(m.getId())).milestones().get(0);

        assertThat(t.status()).isEqualTo(RewardTrackerStatus.OK);
        assertThat(t.windowStart()).isEqualTo(LocalDate.of(2026, 10, 1));
        assertThat(t.windowEnd()).isEqualTo(LocalDate.of(2026, 11, 30));
        assertThat(t.daysLeft()).isEqualTo(42);
        assertThat(t.fallback()).isNull();
        assertThat(t.progress()).isEqualByComparingTo("1500");
    }

    @Test
    void anniversaryMilestoneFallsBackToTheCalendarYearWithoutAnAnniversary() {
        Account a = card("Card A");
        RewardMilestone m = milestone(a, "Yearly", MilestoneWindow.ANNIVERSARY_YEAR, "50000");
        spend(a, LocalDate.of(2026, 2, 5), "1000");

        MilestoneTrackerResponse t = service.track(milestonesOf(m.getId())).milestones().get(0);

        assertThat(t.windowStart()).isEqualTo(LocalDate.of(2026, 1, 1));
        assertThat(t.windowEnd()).isEqualTo(LocalDate.of(2026, 12, 31));
        assertThat(t.fallback()).isEqualTo("CALENDAR_YEAR");
        assertThat(t.progress()).isEqualByComparingTo("1000");

        a.setRewardAnniversaryDate(LocalDate.of(2020, 8, 10));
        MilestoneTrackerResponse withDate = service.track(milestonesOf(m.getId())).milestones().get(0);
        assertThat(withDate.windowStart()).isEqualTo(LocalDate.of(2026, 8, 10));
        assertThat(withDate.windowEnd()).isEqualTo(LocalDate.of(2027, 8, 9));
        assertThat(withDate.fallback()).isNull();
    }

    @Test
    void milestoneNotStartedOrEndedKeepsIdentityButNoFigures() {
        Account a = card("Card A");
        RewardMilestone future = milestone(a, "Future", MilestoneWindow.CALENDAR_MONTH, "100");
        future.setActiveFrom(LocalDate.of(2026, 11, 1));
        RewardMilestone over = milestone(a, "Over", MilestoneWindow.CALENDAR_MONTH, "100");
        over.setActiveTo(LocalDate.of(2026, 10, 19));   // exclusive: ended today

        List<MilestoneTrackerResponse> out = service.track(milestonesOf(future.getId(), over.getId())).milestones();

        assertThat(out.get(0).status()).isEqualTo(RewardTrackerStatus.NOT_STARTED);
        assertThat(out.get(0).name()).isEqualTo("Future");
        assertThat(out.get(1).status()).isEqualTo(RewardTrackerStatus.ENDED);
        assertThat(out.get(1).accountId()).isEqualTo(a.getId());
        for (MilestoneTrackerResponse t : out) {
            assertThat(t.accountName()).isEqualTo("Card A");
            assertThat(t.windowType()).isEqualTo(MilestoneWindow.CALENDAR_MONTH);
            assertThat(t.basis()).isEqualTo(MilestoneBasis.SPEND);
            assertThat(t.payoutType()).isEqualTo(MilestonePayoutType.CASH_VALUE);
            assertThat(t.rewardType()).isEqualTo(RewardType.CASH);
            assertThat(t.threshold()).isNull();
            assertThat(t.payoutValue()).isNull();
            assertThat(t.payoutValueInr()).isNull();
            assertThat(t.progress()).isNull();
            assertThat(t.remaining()).isNull();
            assertThat(t.achieved()).isNull();
            assertThat(t.payoutDate()).isNull();
            assertThat(t.windowStart()).isNull();
            assertThat(t.windowEnd()).isNull();
            assertThat(t.fallback()).isNull();
            assertThat(t.daysLeft()).isNull();
        }
    }

    // ------------------------------------------------------------------ 3. cap tracker

    @Test
    void capSharedByTwoRulesListsThemSortedAndSumsTheirUsage() {
        Account a = card("Card A");
        RewardCapBucket b = bucket(a, "Shared cap", "100", CapWindow.CALENDAR_MONTH);
        RewardRule zed = percentRule(a, "Zed", "2");
        zed.setCapBucket(b);
        zed.setPriority(100);
        RewardRule alpha = percentRule(a, "alpha", "5");
        alpha.setCapBucket(b);
        alpha.setPriority(90);
        spend(a, LocalDate.of(2026, 10, 2), "1000");   // 20 via the first rule, bucket used 20

        CapTrackerResponse t = service.track(capsOf(b.getId())).caps().get(0);

        assertThat(t.status()).isEqualTo(RewardTrackerStatus.OK);
        assertThat(t.ruleNames()).containsExactly("alpha", "Zed");
        assertThat(t.unit()).isEqualTo("RUPEES");
        assertThat(t.cap()).isEqualByComparingTo("100");
        assertThat(t.window()).isEqualTo(CapWindow.CALENDAR_MONTH);
        assertThat(t.windowStart()).isEqualTo(LocalDate.of(2026, 10, 1));
        assertThat(t.windowEnd()).isEqualTo(LocalDate.of(2026, 10, 31));
        assertThat(t.daysLeft()).isEqualTo(12);
        assertThat(t.usage()).hasSize(1);
        assertThat(t.usage().get(0).used()).isEqualByComparingTo("20");
        assertThat(t.usage().get(0).remaining()).isEqualByComparingTo("80");
        assertThat(t.usage().get(0).spendToMax()).isNull();
    }

    @Test
    void capWithNoRulesAndNoUsageStillShowsTheFullCap() {
        Account a = card("Card A");
        RewardCapBucket b = bucket(a, "Lonely", "250", CapWindow.QUARTER);

        CapTrackerResponse t = service.track(capsOf(b.getId())).caps().get(0);

        assertThat(t.ruleNames()).isEmpty();
        assertThat(t.windowStart()).isEqualTo(LocalDate.of(2026, 10, 1));
        assertThat(t.windowEnd()).isEqualTo(LocalDate.of(2026, 12, 31));
        assertThat(t.usage()).hasSize(1);
        assertThat(t.usage().get(0).used()).isEqualByComparingTo("0");
        assertThat(t.usage().get(0).remaining()).isEqualByComparingTo("250");
    }

    @Test
    void perCardholderCapListsEveryCardholderEvenWithNoUsage() {
        Account a = card("Card A");
        RewardCapBucket b = bucket(a, "Per person", "100", CapWindow.CALENDAR_MONTH);
        b.setCounterScope(CounterScope.PER_CARDHOLDER);
        cardholder(a, "Asha", CardholderRole.PRIMARY);
        cardholder(a, "Ravi", CardholderRole.ADDON);

        CapTrackerResponse t = service.track(capsOf(b.getId())).caps().get(0);

        assertThat(t.usage()).extracting(TrackerCapUsage::cardholderLabel).containsExactly("Asha", "Ravi");
        assertThat(t.usage()).allSatisfy(u -> assertThat(u.remaining()).isEqualByComparingTo("100"));
    }

    // ------------------------------------------------------------------ 4. totals

    @Test
    void eachPeriodResolvesToTheReportEnginesDates() {
        Account a = card("Card A");
        percentRule(a, "Base", "2");
        RewardTrackersResponse r = service.track(totalsOf(
                new RewardTotalQuery("this_month", null), new RewardTotalQuery("previous_month", null),
                new RewardTotalQuery("current_fy", null), new RewardTotalQuery("prev_fy", null),
                new RewardTotalQuery("last_12_months", null)));

        assertThat(r.asOf()).isEqualTo(TODAY);
        assertThat(r.totals()).extracting(RewardTotalTrackerResponse::from).containsExactly(
                LocalDate.of(2026, 10, 1), LocalDate.of(2026, 9, 1), LocalDate.of(2026, 4, 1),
                LocalDate.of(2025, 4, 1), LocalDate.of(2025, 10, 20));
        assertThat(r.totals()).extracting(RewardTotalTrackerResponse::to).containsExactly(
                LocalDate.of(2026, 10, 31), LocalDate.of(2026, 9, 30), LocalDate.of(2027, 3, 31),
                LocalDate.of(2026, 3, 31), TODAY);
        assertThat(r.totals()).allSatisfy(t -> assertThat(t.status()).isEqualTo(RewardTrackerStatus.OK));
    }

    @Test
    void totalsForOneCardOrAllCards_neverSumPointsAcrossCards() {
        Account cash = card("Cash card");
        Account valued = card("Valued points");
        valued.setPointValueInr(new BigDecimal("0.5"));
        Account unvalued = card("Unvalued points");
        percentRule(cash, "Base", "2");
        RewardRule v = percentRule(valued, "Pts", "2");
        v.setRewardType(RewardType.POINTS);
        RewardRule u = percentRule(unvalued, "Pts", "2");
        u.setRewardType(RewardType.POINTS);
        spend(cash, LocalDate.of(2026, 10, 2), "1000");
        spend(valued, LocalDate.of(2026, 10, 2), "1000");
        spend(unvalued, LocalDate.of(2026, 10, 2), "1000");
        spend(cash, LocalDate.of(2026, 9, 2), "1000");   // other month

        RewardTrackersResponse r = service.track(totalsOf(
                new RewardTotalQuery("this_month", null), new RewardTotalQuery("this_month", valued.getId())));

        RewardTotalTrackerResponse all = r.totals().get(0);
        assertThat(all.accountId()).isNull();
        assertThat(all.accountName()).isNull();
        assertThat(all.cashInr()).isEqualByComparingTo("20.00");
        // 20 cash + 20 points x 0.5; the unvalued card's 20 points add nothing to the rupee figure.
        assertThat(all.valueInr()).isEqualByComparingTo("30.00");
        assertThat(all.cards()).extracting(RewardTotalCard::accountName)
                .containsExactly("Cash card", "Valued points", "Unvalued points");
        RewardTotalCard unvaluedCard = all.cards().get(2);
        assertThat(unvaluedCard.points()).isEqualByComparingTo("20");
        assertThat(unvaluedCard.pointValueInr()).isNull();
        assertThat(unvaluedCard.pointsValueInr()).isNull();
        assertThat(unvaluedCard.valueInr()).isEqualByComparingTo("0");
        RewardTotalCard valuedCard = all.cards().get(1);
        assertThat(valuedCard.points()).isEqualByComparingTo("20");
        assertThat(valuedCard.pointsValueInr()).isEqualByComparingTo("10.00");
        assertThat(valuedCard.valueInr()).isEqualByComparingTo("10.00");

        RewardTotalTrackerResponse one = r.totals().get(1);
        assertThat(one.accountId()).isEqualTo(valued.getId());
        assertThat(one.accountName()).isEqualTo("Valued points");
        assertThat(one.valueInr()).isEqualByComparingTo("10.00");
        assertThat(one.cashInr()).isEqualByComparingTo("0");
        assertThat(one.cards()).hasSize(1);
    }

    @Test
    void cardsThatEarnedNothingAreLeftOut() {
        Account earner = card("Earner");
        Account idle = card("Idle");
        percentRule(earner, "Base", "2");
        percentRule(idle, "Base", "2");
        spend(earner, LocalDate.of(2026, 10, 2), "1000");

        RewardTotalTrackerResponse t = service.track(totalsOf(new RewardTotalQuery("this_month", null))).totals().get(0);

        assertThat(t.cards()).extracting(RewardTotalCard::accountName).containsExactly("Earner");
    }

    // ------------------------------------------------------------------ 5. status

    @Test
    void missingAndForeignIdsGiveGoneWithNoOtherData_andDoNotFailTheOthers() {
        Account mine = card("Card A");
        RewardRule ok = percentRule(mine, "Base", "2");
        Account theirs = card("Their card");
        theirs.setUser(other);
        RewardRule foreign = percentRule(theirs, "Theirs", "2");
        foreign.setUser(other);
        RewardRule foreignOnMyCard = percentRule(mine, "Planted", "2");
        foreignOnMyCard.setUser(other);
        RewardMilestone foreignMilestone = milestone(theirs, "Theirs", MilestoneWindow.CALENDAR_MONTH, "100");
        foreignMilestone.setUser(other);
        RewardCapBucket foreignBucket = bucket(theirs, "Theirs", "100", CapWindow.CALENDAR_MONTH);
        foreignBucket.setUser(other);
        UUID missing = UUID.randomUUID();
        spend(mine, LocalDate.of(2026, 10, 2), "1000");

        RewardTrackersResponse r = service.track(new RewardTrackersRequest(
                List.of(missing, foreign.getId(), foreignOnMyCard.getId(), ok.getId()),
                List.of(missing, foreignMilestone.getId()),
                List.of(missing, foreignBucket.getId()),
                List.of(new RewardTotalQuery("this_month", theirs.getId()),
                        new RewardTotalQuery("this_month", missing),
                        new RewardTotalQuery("this_month", mine.getId()))));

        assertThat(r.rules()).extracting(RuleTrackerResponse::id)
                .containsExactly(missing, foreign.getId(), foreignOnMyCard.getId(), ok.getId());
        for (int i = 0; i < 3; i++) {
            RuleTrackerResponse gone = r.rules().get(i);
            assertThat(gone.status()).isEqualTo(RewardTrackerStatus.GONE);
            assertThat(gone).isEqualTo(new RuleTrackerResponse(gone.id(), RewardTrackerStatus.GONE, null, null, null,
                    null, null, null, null, null, null, null, null, null, null, null, null, null));
        }
        assertThat(r.rules().get(3).status()).isEqualTo(RewardTrackerStatus.OK);
        assertThat(r.rules().get(3).spend()).isEqualByComparingTo("1000");
        assertThat(r.milestones()).allSatisfy(m -> {
            assertThat(m.status()).isEqualTo(RewardTrackerStatus.GONE);
            assertThat(m.name()).isNull();
            assertThat(m.accountId()).isNull();
        });
        assertThat(r.caps()).allSatisfy(c -> {
            assertThat(c.status()).isEqualTo(RewardTrackerStatus.GONE);
            assertThat(c.name()).isNull();
            assertThat(c.usage()).isNull();
        });
        assertThat(r.totals().get(0).status()).isEqualTo(RewardTrackerStatus.GONE);
        assertThat(r.totals().get(0).valueInr()).isNull();
        assertThat(r.totals().get(0).cards()).isEmpty();
        assertThat(r.totals().get(0).accountId()).isEqualTo(theirs.getId());
        assertThat(r.totals().get(1).status()).isEqualTo(RewardTrackerStatus.GONE);
        assertThat(r.totals().get(2).status()).isEqualTo(RewardTrackerStatus.OK);
        assertThat(r.totals().get(2).valueInr()).isEqualByComparingTo("20.00");
    }

    @Test
    void duplicatedIdsAreAnsweredOnce_andAnEmptyRequestAnswersEmptyLists() {
        Account a = card("Card A");
        RewardRule r = percentRule(a, "Base", "2");

        assertThat(service.track(rulesOf(r.getId(), r.getId())).rules()).hasSize(1);
        RewardTrackersResponse empty = service.track(new RewardTrackersRequest(null, null, null, null));
        assertThat(empty.rules()).isEmpty();
        assertThat(empty.milestones()).isEmpty();
        assertThat(empty.caps()).isEmpty();
        assertThat(empty.totals()).isEmpty();
        assertThat(empty.asOf()).isEqualTo(TODAY);
        // Only the first request (with the duplicated id) evaluated the card, and only once.
        verify(transactionRepository, times(1)).findForRewardEvaluation(any(), any(), any());
    }

    // ------------------------------------------------------------------ 6. cost

    @Test
    void everythingOnOneAccountLoadsTransactionsOnce_andEveryLookupIsABatch() {
        Account a = card("Card A");
        RewardRule r1 = percentRule(a, "One", "2");
        RewardRule r2 = percentRule(a, "Two", "1");
        r2.setPriority(50);
        RewardRule r3 = percentRule(a, "Three", "3");
        r3.setPriority(40);
        RewardCapBucket b = bucket(a, "Cap", "100", CapWindow.QUARTER);
        r2.setCapBucket(b);
        RewardMilestone m = milestone(a, "Goal", MilestoneWindow.CALENDAR_YEAR, "9000");
        spend(a, LocalDate.of(2026, 10, 2), "1000");

        RewardTrackersResponse res = service.track(new RewardTrackersRequest(
                List.of(r1.getId(), r2.getId(), r3.getId()), List.of(m.getId()), List.of(b.getId()),
                List.of(new RewardTotalQuery("last_12_months", a.getId()))));

        assertThat(res.rules()).hasSize(3);
        verify(transactionRepository, times(1)).findForRewardEvaluation(eq(a.getId()), any(), any());
        verify(ruleRepository, times(1)).findAllById(any());
        verify(milestoneRepository, times(1)).findAllById(any());
        verify(bucketRepository, times(1)).findAllById(any());
        verify(accountRepository, times(1)).findAllById(any());
        verify(ruleRepository, times(1)).findByAccountIdInOrderByPriorityDesc(any());
        verify(cardholderRepository, times(1)).findByAccountIdIn(any());
        verify(statementRepository, times(1)).findByAccountIdInOrderByPeriodEndDescNullsLast(any());
        verify(ruleRepository, never()).findByAccountIdOrderByPriorityDesc(any());
        verify(milestoneRepository, never()).findByAccountIdOrderByCreatedAtAsc(any());
        verify(cardholderRepository, never()).findByAccountId(any());
        verify(statementRepository, never()).findByAccountIdOrderByPeriodEndDescNullsLast(any());
    }

    @Test
    void itemsOnTwoAccountsLoadTransactionsExactlyTwice() {
        Account a = card("Card A");
        Account b = card("Card B");
        RewardRule ra = percentRule(a, "A rule", "2");
        RewardRule rb = percentRule(b, "B rule", "2");
        RewardMilestone mb = milestone(b, "B goal", MilestoneWindow.CALENDAR_MONTH, "100");
        RewardCapBucket ba = bucket(a, "A cap", "100", CapWindow.CALENDAR_MONTH);
        spend(a, LocalDate.of(2026, 10, 2), "1000");
        spend(b, LocalDate.of(2026, 10, 2), "1000");

        service.track(new RewardTrackersRequest(List.of(ra.getId(), rb.getId()), List.of(mb.getId()),
                List.of(ba.getId()), List.of(new RewardTotalQuery("this_month", null))));

        verify(transactionRepository, times(1)).findForRewardEvaluation(eq(a.getId()), any(), any());
        verify(transactionRepository, times(1)).findForRewardEvaluation(eq(b.getId()), any(), any());
        verify(transactionRepository, times(2)).findForRewardEvaluation(any(), any(), any());
        verify(ruleRepository, times(1)).findAllById(any());
        verify(milestoneRepository, times(1)).findAllById(any());
        verify(bucketRepository, times(1)).findAllById(any());
        verify(ruleRepository, times(1)).findByAccountIdInOrderByPriorityDesc(any());
    }

    @Test
    void anAccountWhoseOnlyItemsAreOutsideTheirDatesIsNotEvaluated() {
        Account a = card("Card A");
        RewardRule future = percentRule(a, "Future", "2");
        future.setActiveFrom(LocalDate.of(2026, 11, 1));

        service.track(rulesOf(future.getId()));

        verify(transactionRepository, never()).findForRewardEvaluation(any(), any(), any());
    }

    // ------------------------------------------------------------------ 7. parity with the report

    private RewardEarningsDatasource datasource() {
        RewardReportSupport support = new RewardReportSupport(accountRepository, transactionRepository,
                ruleRepository, milestoneRepository);
        lenient().when(transactionRepository.findEffectiveDateRangesByAccountIds(any())).thenAnswer(i -> {
            Collection<UUID> ids = i.getArgument(0);
            List<Object[]> out = new ArrayList<>();
            for (UUID id : ids) {
                List<Transaction> list = txns.getOrDefault(id, List.of());
                if (!list.isEmpty()) {
                    out.add(new Object[] {id, list.stream().map(Transaction::getDate).min(Comparator.naturalOrder()).get(),
                            list.stream().map(Transaction::getDate).max(Comparator.naturalOrder()).get()});
                }
            }
            return out;
        });
        return new RewardEarningsDatasource(calc, support);
    }

    private static BigDecimal sum(List<Map<String, Object>> rows, String measure) {
        return rows.stream().map(r -> (BigDecimal) r.get(measure)).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    @Test
    void ruleSpendEqualsTheReportsAmountMeasure_andTotalValueEqualsItsValueInrMeasure() {
        Account a = card("Card A");
        a.setPointValueInr(new BigDecimal("0.5"));
        Account b = card("Card B");
        RewardRule base = percentRule(a, "Base", "2");
        base.setPeriodCap(new BigDecimal("1000"));
        base.setCapWindow(CapWindow.CALENDAR_MONTH);
        RewardRule bonus = percentRule(a, "Bonus", "1");     // additive: rides on the base line's transaction
        bonus.setStacking(RuleStacking.ADDITIVE);
        bonus.setPriority(10);
        bonus.setRewardType(RewardType.POINTS);
        RewardRule other = percentRule(b, "Other", "3");
        spend(a, LocalDate.of(2026, 10, 2), "1000");
        spend(a, LocalDate.of(2026, 10, 9), "2500");
        spend(a, LocalDate.of(2026, 9, 9), "4000");
        spend(b, LocalDate.of(2026, 10, 4), "700");

        List<Map<String, Object>> rows = datasource().rows();
        RewardTrackersResponse res = service.track(new RewardTrackersRequest(
                List.of(base.getId(), bonus.getId(), other.getId()), null, null,
                List.of(new RewardTotalQuery("this_month", null), new RewardTotalQuery("previous_month", a.getId()),
                        new RewardTotalQuery("current_fy", null))));

        // Every rule, the additive one included, equals the report's Rule basis measure over its own rows.
        for (RewardRule rule : List.of(base, bonus, other)) {
            RuleTrackerResponse t = res.rules().stream().filter(x -> x.id().equals(rule.getId())).findFirst().orElseThrow();
            List<Map<String, Object>> mine = rows.stream()
                    .filter(row -> rule.getId().toString().equals(row.get("ruleId")))
                    .filter(row -> {
                        LocalDate d = (LocalDate) row.get("effectiveDate");
                        return !d.isBefore(t.windowStart()) && !d.isAfter(t.windowEnd());
                    }).toList();
            assertThat(t.spend()).as(rule.getName()).isEqualByComparingTo(sum(mine, "basis"));
        }
        assertThat(rows).isNotEmpty();
        assertThat(res.rules().get(0).spend()).isEqualByComparingTo("3500");
        // The additive rule's line is not a transaction's first, but it still shows its real spend;
        // earned is unchanged: 1% of 3500 as points.
        assertThat(res.rules().get(1).spend()).isEqualByComparingTo("3500");
        assertThat(res.rules().get(1).earned()).isEqualByComparingTo("35");
        for (RewardTotalTrackerResponse t : res.totals()) {
            List<Map<String, Object>> inPeriod = rows.stream()
                    .filter(row -> t.accountId() == null || t.accountId().toString().equals(row.get("cardId")))
                    .filter(row -> {
                        LocalDate d = (LocalDate) row.get("effectiveDate");
                        return !d.isBefore(t.from()) && !d.isAfter(t.to());
                    }).toList();
            assertThat(t.valueInr()).as(t.period()).isEqualByComparingTo(sum(inPeriod, "valueInr"));
            assertThat(t.cashInr()).as(t.period()).isEqualByComparingTo(sum(inPeriod, "cashInr"));
        }
        assertThat(res.totals().get(0).valueInr().signum()).isPositive();
    }

    // ------------------------------------------------------------------ 9. validation

    @Test
    void theFiftyItemLimitCountsDistinctItems() {
        List<UUID> forty = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            forty.add(UUID.randomUUID());
        }
        List<UUID> sixty = new ArrayList<>(forty);
        sixty.addAll(forty.subList(0, 20));
        // 60 raw ids that dedupe to 40 are accepted.
        assertThat(service.track(new RewardTrackersRequest(sixty, null, null, null)).rules()).hasSize(40);

        List<UUID> fiftyOne = new ArrayList<>(forty);
        for (int i = 0; i < 11; i++) {
            fiftyOne.add(UUID.randomUUID());
        }
        assertThatThrownBy(() -> service.track(new RewardTrackersRequest(fiftyOne, null, null, null)))
                .isInstanceOf(ValidationException.class);
        // Across kinds: 20 + 20 + 10 ids and 2 distinct totals is 52.
        List<UUID> many = new ArrayList<>(fiftyOne);
        assertThatThrownBy(() -> service.track(new RewardTrackersRequest(many.subList(0, 20), many.subList(20, 40),
                many.subList(40, 50), List.of(new RewardTotalQuery("this_month", null),
                new RewardTotalQuery("this_month", UUID.randomUUID())))))
                .isInstanceOf(ValidationException.class);
        // Exactly fifty distinct is fine.
        service.track(new RewardTrackersRequest(many.subList(0, 50), null, null, null));
    }

    @Test
    void anUnknownPeriodIsRejected() {
        assertThatThrownBy(() -> service.track(totalsOf(new RewardTotalQuery("last_week", null))))
                .isInstanceOf(ValidationException.class);
        assertThatThrownBy(() -> service.track(totalsOf(new RewardTotalQuery(null, null))))
                .isInstanceOf(ValidationException.class);
    }

    // ------------------------------------------------------------------ review round

    @Test
    void perCardholderCapOnACardWithNoCardholdersGivesOneCardWideEntry() {
        Account a = card("Card A");
        RewardRule r = percentRule(a, "Capped", "2");
        r.setPeriodCap(new BigDecimal("100"));
        r.setCapWindow(CapWindow.CALENDAR_MONTH);
        r.setCounterScope(CounterScope.PER_CARDHOLDER);

        List<TrackerCapUsage> none = rule(r).cap().usage();
        assertThat(none).hasSize(1);
        assertThat(none.get(0).cardholderId()).isNull();
        assertThat(none.get(0).used()).isEqualByComparingTo("0");
        assertThat(none.get(0).remaining()).isEqualByComparingTo("100");

        spend(a, LocalDate.of(2026, 10, 2), "1000");
        List<TrackerCapUsage> used = rule(r).cap().usage();
        assertThat(used).hasSize(1);
        assertThat(used.get(0).used()).isEqualByComparingTo("20");
        assertThat(used.get(0).remaining()).isEqualByComparingTo("80");
    }

    @Test
    void unattributedUsageOnACardWithCardholdersGetsTheEnginesLabel() {
        Account a = card("Card A");
        cardholder(a, "Asha", CardholderRole.ADDON);   // no primary, not a sole cardholder: nothing to attribute to
        cardholder(a, "Ravi", CardholderRole.ADDON);
        RewardRule r = percentRule(a, "Capped", "2");
        r.setPeriodCap(new BigDecimal("100"));
        r.setCapWindow(CapWindow.CALENDAR_MONTH);
        r.setCounterScope(CounterScope.PER_CARDHOLDER);
        spend(a, LocalDate.of(2026, 10, 2), "1000");   // no card on the transaction

        List<TrackerCapUsage> usage = rule(r).cap().usage();

        assertThat(usage).hasSize(3);
        assertThat(usage.get(2).cardholderId()).isNull();
        assertThat(usage.get(2).cardholderLabel()).isEqualTo("Unattributed");
        assertThat(usage.get(2).used()).isEqualByComparingTo("20");
        assertThat(usage.get(2).remaining()).isEqualByComparingTo("80");
    }

    @Test
    void sharedEvaluationDoesNotChangeAnAnswer() {
        Account a = card("Card A");
        RewardCapBucket b = bucket(a, "Shared cap", "100", CapWindow.CALENDAR_MONTH);
        RewardRule r = percentRule(a, "Capped", "2");
        r.setCapBucket(b);
        RewardMilestone m = milestone(a, "Goal", MilestoneWindow.CALENDAR_MONTH, "9000");
        spend(a, LocalDate.of(2026, 10, 2), "1000");
        spend(a, LocalDate.of(2026, 10, 9), "2500");
        spend(a, LocalDate.of(2025, 11, 9), "4000");

        RuleTrackerResponse alone = rule(r);
        MilestoneTrackerResponse milestoneAlone = service.track(milestonesOf(m.getId())).milestones().get(0);
        CapTrackerResponse capAlone = service.track(capsOf(b.getId())).caps().get(0);
        RewardTrackersResponse together = service.track(new RewardTrackersRequest(List.of(r.getId()),
                List.of(m.getId()), List.of(b.getId()), List.of(new RewardTotalQuery("last_12_months", a.getId()))));

        RuleTrackerResponse shared = together.rules().get(0);
        assertThat(shared.spend()).isEqualByComparingTo(alone.spend());
        assertThat(shared.earned()).isEqualByComparingTo(alone.earned());
        assertThat(shared.cap().usage().get(0).used()).isEqualByComparingTo(alone.cap().usage().get(0).used());
        assertThat(shared.cap().usage().get(0).remaining()).isEqualByComparingTo(alone.cap().usage().get(0).remaining());
        assertThat(together.milestones().get(0).progress()).isEqualByComparingTo(milestoneAlone.progress());
        assertThat(milestoneAlone.progress()).isEqualByComparingTo("3500");
        assertThat(together.caps().get(0).usage().get(0).used()).isEqualByComparingTo(capAlone.usage().get(0).used());
        assertThat(alone.spend()).isEqualByComparingTo("3500");
    }

    @Test
    void windowsWithNoStatementsOrAnniversaryReportTheirFallback() {
        Account a = card("Card A");
        RewardRule cycleRule = percentRule(a, "Cycle", "2");
        cycleRule.setPeriodCap(new BigDecimal("100"));
        cycleRule.setCapWindow(CapWindow.STATEMENT_CYCLE);
        RewardCapBucket cycleBucket = bucket(a, "Cycle cap", "100", CapWindow.STATEMENT_CYCLE);
        RewardCapBucket yearBucket = bucket(a, "Year cap", "100", CapWindow.ANNIVERSARY_YEAR);
        RewardRule yearRule = percentRule(a, "Year", "1");
        yearRule.setPriority(10);
        yearRule.setCapBucket(yearBucket);

        RuleTrackerResponse r = rule(cycleRule);
        assertThat(r.fallback()).isEqualTo("CALENDAR_MONTH");
        assertThat(r.cap().fallback()).isEqualTo("CALENDAR_MONTH");
        assertThat(service.track(capsOf(cycleBucket.getId())).caps().get(0).fallback()).isEqualTo("CALENDAR_MONTH");
        CapTrackerResponse year = service.track(capsOf(yearBucket.getId())).caps().get(0);
        assertThat(year.fallback()).isEqualTo("CALENDAR_YEAR");
        assertThat(year.windowStart()).isEqualTo(LocalDate.of(2026, 1, 1));
        assertThat(rule(yearRule).cap().fallback()).isEqualTo("CALENDAR_YEAR");
        assertThat(rule(yearRule).fallback()).isEqualTo("CALENDAR_YEAR");   // a capped rule's window is its cap window

        a.setRewardAnniversaryDate(LocalDate.of(2020, 8, 10));
        assertThat(service.track(capsOf(yearBucket.getId())).caps().get(0).fallback()).isNull();
    }

    @Test
    void spendAndEarnedSkipLinesOutsideTheWindow() {
        Account a = card("Card A");
        RewardRule r = percentRule(a, "Capped", "2");
        r.setPeriodCap(new BigDecimal("1000"));
        r.setCapWindow(CapWindow.CALENDAR_MONTH);   // window 1 to 31 October
        RewardCapBucket quarter = bucket(a, "Quarter", "1000", CapWindow.QUARTER);   // evaluated range reaches 31 December
        spend(a, LocalDate.of(2026, 9, 30), "1000");   // day before windowStart
        spend(a, LocalDate.of(2026, 10, 5), "2000");
        spend(a, LocalDate.of(2026, 11, 1), "4000");   // day after windowEnd

        RewardTrackersResponse res = service.track(new RewardTrackersRequest(List.of(r.getId()), null,
                List.of(quarter.getId()), List.of(new RewardTotalQuery("last_12_months", a.getId()))));

        assertThat(res.rules().get(0).spend()).isEqualByComparingTo("2000");
        assertThat(res.rules().get(0).earned()).isEqualByComparingTo("40");
        assertThat(res.totals().get(0).valueInr()).isEqualByComparingTo("60.00");   // Sep 30 and Oct 5 only
    }

    @Test
    void ruleThatExcludesTheConvenienceFeeCountsSpendNetOfIt() {
        Account a = card("Card A");
        RewardRule r = percentRule(a, "No fee", "2");
        r.setFeeTreatment(FeeTreatment.EXCLUDE_FEE);
        RewardRule plain = percentRule(card("Card B"), "Plain", "2");
        Transaction t = spend(a, LocalDate.of(2026, 10, 5), "1000");
        t.setConvenienceFee(new BigDecimal("20"));
        Transaction u = spend(plain.getAccount(), LocalDate.of(2026, 10, 5), "1000");
        u.setConvenienceFee(new BigDecimal("20"));

        RewardTrackersResponse res = service.track(rulesOf(r.getId(), plain.getId()));

        assertThat(res.rules().get(0).spend()).isEqualByComparingTo("980");
        assertThat(res.rules().get(0).earned()).isEqualByComparingTo("19.60");
        assertThat(res.rules().get(1).spend()).isEqualByComparingTo("1000");
    }

    @Test
    void aTransactionWithTwoLinesForOneRuleCountsOnceInSpend() {
        UUID ruleId = UUID.randomUUID();
        UUID txnA = UUID.randomUUID();
        UUID txnB = UUID.randomUUID();
        LocalDate d = LocalDate.of(2026, 10, 5);
        List<RewardCalculationService.ReportLine> lines = List.of(
                reportLine(txnA, ruleId, d, "1000"), reportLine(txnA, ruleId, d, "1000"),
                reportLine(txnB, ruleId, d, "500"), reportLine(txnB, UUID.randomUUID(), d, "500"),
                reportLine(UUID.randomUUID(), ruleId, d.minusDays(10), "900"));

        assertThat(RewardTrackerService.ruleSpend(lines, ruleId, LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 31)))
                .isEqualByComparingTo("1500");
    }

    private static RewardCalculationService.ReportLine reportLine(UUID txnId, UUID ruleId, LocalDate date, String amount) {
        com.financeos.api.reward.dto.RewardLineResponse line = new com.financeos.api.reward.dto.RewardLineResponse(
                txnId, date, date, null, null, null, null, new BigDecimal(amount), new BigDecimal(amount),
                ruleId, "Rule", RuleStacking.EXCLUSIVE, AccrualType.PERCENT, BigDecimal.ONE, "RUPEES",
                RewardLineReason.MATCHED, null, null);
        return new RewardCalculationService.ReportLine(line, false, true, new BigDecimal(amount), null, null, List.of(),
                date, date, date, date);
    }
}

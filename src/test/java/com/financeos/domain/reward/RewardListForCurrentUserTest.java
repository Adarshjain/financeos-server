package com.financeos.domain.reward;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.financeos.api.reward.dto.RewardCapBucketResponse;
import com.financeos.api.reward.dto.RewardMilestoneResponse;
import com.financeos.api.reward.dto.RewardRuleResponse;
import com.financeos.core.security.UserContext;
import com.financeos.domain.account.Account;
import com.financeos.domain.account.AccountRepository;
import com.financeos.domain.account.AccountType;
import com.financeos.domain.account.card.CardholderRepository;
import com.financeos.domain.category.TagRepository;
import com.financeos.domain.user.User;
import com.financeos.domain.user.UserRepository;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The "all of mine" reads of rules, milestones and cap buckets: one query, the current user only. */
class RewardListForCurrentUserTest {

    private RewardRuleRepository ruleRepository;
    private RewardMilestoneRepository milestoneRepository;
    private RewardCapBucketRepository bucketRepository;
    private RewardRuleService ruleService;
    private RewardMilestoneService milestoneService;
    private RewardCapBucketService bucketService;

    private User me;
    private User other;
    private Account cardA;
    private Account cardB;
    private Account theirs;

    @BeforeEach
    void setUp() {
        me = user();
        other = user();
        UserContext.setCurrentUserId(me.getId());
        cardA = card("Card A", me);
        cardB = card("Card B", me);
        theirs = card("Their card", other);

        ruleRepository = mock(RewardRuleRepository.class);
        milestoneRepository = mock(RewardMilestoneRepository.class);
        bucketRepository = mock(RewardCapBucketRepository.class);
        AccountRepository accounts = mock(AccountRepository.class);
        UserRepository users = mock(UserRepository.class);
        CardholderRepository cardholders = mock(CardholderRepository.class);
        ruleService = new RewardRuleService(ruleRepository, bucketRepository, accounts, mock(TagRepository.class),
                users, new ObjectMapper(), cardholders);
        milestoneService = new RewardMilestoneService(milestoneRepository, accounts, users, new ObjectMapper(),
                cardholders);
        bucketService = new RewardCapBucketService(bucketRepository, ruleRepository, accounts, users, cardholders);
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    private static User user() {
        User u = new User();
        u.setId(UUID.randomUUID());
        return u;
    }

    private static Account card(String name, User owner) {
        Account a = new Account(name, AccountType.credit_card);
        a.setId(UUID.randomUUID());
        a.setUser(owner);
        return a;
    }

    private RewardRule rule(Account account, User owner, String name) {
        RewardRule r = new RewardRule();
        r.setId(UUID.randomUUID());
        r.setUser(owner);
        r.setAccount(account);
        r.setName(name);
        r.setStacking(RuleStacking.EXCLUSIVE);
        r.setRewardType(RewardType.CASH);
        r.setAccrualType(AccrualType.PERCENT);
        r.setPercentRate(new BigDecimal("2"));
        r.setCounterScope(CounterScope.ACCOUNT);
        return r;
    }

    private RewardMilestone milestone(Account account, User owner, String name) {
        RewardMilestone m = new RewardMilestone();
        m.setId(UUID.randomUUID());
        m.setUser(owner);
        m.setAccount(account);
        m.setName(name);
        m.setWindowType(MilestoneWindow.CALENDAR_MONTH);
        m.setBasis(MilestoneBasis.SPEND);
        m.setThreshold(new BigDecimal("1000"));
        m.setPayoutType(MilestonePayoutType.CASH_VALUE);
        m.setRewardType(RewardType.CASH);
        m.setPayoutValue(new BigDecimal("100"));
        m.setPayoutTiming(MilestonePayoutTiming.WINDOW_END);
        return m;
    }

    private RewardCapBucket bucket(Account account, User owner, String name) {
        RewardCapBucket b = new RewardCapBucket();
        b.setId(UUID.randomUUID());
        b.setUser(owner);
        b.setAccount(account);
        b.setName(name);
        b.setCap(new BigDecimal("500"));
        b.setRewardType(RewardType.CASH);
        b.setWindowType(CapWindow.CALENDAR_MONTH);
        b.setCounterScope(CounterScope.ACCOUNT);
        return b;
    }

    @Test
    void rulesOfTwoAccountsInOneQuery_neverAnotherUsersRules() {
        RewardRule a1 = rule(cardA, me, "A one");
        RewardRule b1 = rule(cardB, me, "B one");
        RewardRule foreign = rule(theirs, other, "Theirs");
        when(ruleRepository.findByUserIdOrderByAccountIdAndPriorityDesc(me.getId())).thenReturn(List.of(a1, b1));
        when(ruleRepository.findByUserIdOrderByAccountIdAndPriorityDesc(other.getId())).thenReturn(List.of(foreign));

        List<RewardRuleResponse> out = ruleService.listForCurrentUser();

        assertThat(out).extracting(RewardRuleResponse::name).containsExactly("A one", "B one");
        assertThat(out).extracting(RewardRuleResponse::accountId).containsExactly(cardA.getId(), cardB.getId());
        verify(ruleRepository, times(1)).findByUserIdOrderByAccountIdAndPriorityDesc(me.getId());
        verify(ruleRepository, never()).findByUserIdOrderByAccountIdAndPriorityDesc(other.getId());
        verify(ruleRepository, never()).findByAccountIdOrderByPriorityDesc(any());
    }

    @Test
    void rulePerAccountPathIsUnchanged() {
        RewardRule a1 = rule(cardA, me, "A one");
        when(ruleRepository.findByAccountIdOrderByPriorityDesc(cardA.getId())).thenReturn(List.of(a1));

        assertThat(ruleService.listForAccount(cardA.getId())).extracting(RewardRuleResponse::name).containsExactly("A one");
        verify(ruleRepository, never()).findByUserIdOrderByAccountIdAndPriorityDesc(any());
    }

    @Test
    void milestonesOfTwoAccountsInOneQuery_neverAnotherUsersMilestones() {
        RewardMilestone a1 = milestone(cardA, me, "A goal");
        RewardMilestone b1 = milestone(cardB, me, "B goal");
        RewardMilestone foreign = milestone(theirs, other, "Theirs");
        when(milestoneRepository.findByUserIdOrderByAccountIdAndCreatedAtAsc(me.getId())).thenReturn(List.of(a1, b1));
        when(milestoneRepository.findByUserIdOrderByAccountIdAndCreatedAtAsc(other.getId())).thenReturn(List.of(foreign));

        List<RewardMilestoneResponse> out = milestoneService.listForCurrentUser();

        assertThat(out).extracting(RewardMilestoneResponse::name).containsExactly("A goal", "B goal");
        verify(milestoneRepository, times(1)).findByUserIdOrderByAccountIdAndCreatedAtAsc(me.getId());
        verify(milestoneRepository, never()).findByUserIdOrderByAccountIdAndCreatedAtAsc(other.getId());
        verify(milestoneRepository, never()).findByAccountIdOrderByCreatedAtAsc(any());
    }

    @Test
    void milestonePerAccountPathIsUnchanged() {
        RewardMilestone a1 = milestone(cardA, me, "A goal");
        when(milestoneRepository.findByAccountIdOrderByCreatedAtAsc(cardA.getId())).thenReturn(List.of(a1));

        assertThat(milestoneService.listForAccount(cardA.getId())).hasSize(1);
        verify(milestoneRepository, never()).findByUserIdOrderByAccountIdAndCreatedAtAsc(any());
    }

    @Test
    void bucketsOfTwoAccountsInOneQuery_withRuleCountsInOneMoreQuery() {
        RewardCapBucket a1 = bucket(cardA, me, "A cap");
        RewardCapBucket b1 = bucket(cardB, me, "B cap");
        RewardCapBucket foreign = bucket(theirs, other, "Theirs");
        when(bucketRepository.findByUserIdOrderByAccountIdAndCreatedAtAsc(me.getId())).thenReturn(List.of(a1, b1));
        when(bucketRepository.findByUserIdOrderByAccountIdAndCreatedAtAsc(other.getId())).thenReturn(List.of(foreign));
        when(ruleRepository.countGroupedByCapBucketId(any()))
                .thenReturn(java.util.Collections.singletonList(new Object[] {a1.getId(), 2L}));

        List<RewardCapBucketResponse> out = bucketService.listForCurrentUser();

        assertThat(out).extracting(RewardCapBucketResponse::name).containsExactly("A cap", "B cap");
        assertThat(out).extracting(RewardCapBucketResponse::ruleCount).containsExactly(2, 0);
        verify(bucketRepository, times(1)).findByUserIdOrderByAccountIdAndCreatedAtAsc(me.getId());
        verify(bucketRepository, never()).findByUserIdOrderByAccountIdAndCreatedAtAsc(other.getId());
        verify(ruleRepository, times(1)).countGroupedByCapBucketId(any());
        verify(ruleRepository, never()).countByCapBucketId(any());
    }

    @Test
    void bucketPerAccountPathIsUnchanged() {
        RewardCapBucket a1 = bucket(cardA, me, "A cap");
        when(bucketRepository.findByAccountIdOrderByCreatedAtAsc(cardA.getId())).thenReturn(List.of(a1));
        when(ruleRepository.countByCapBucketId(a1.getId())).thenReturn(3L);

        List<RewardCapBucketResponse> out = bucketService.listForAccount(cardA.getId());

        assertThat(out).extracting(RewardCapBucketResponse::ruleCount).containsExactly(3);
        verify(bucketRepository, never()).findByUserIdOrderByAccountIdAndCreatedAtAsc(any());
    }

    @Test
    void emptyBucketListSkipsTheCountQuery() {
        when(bucketRepository.findByUserIdOrderByAccountIdAndCreatedAtAsc(me.getId())).thenReturn(List.of());

        assertThat(bucketService.listForCurrentUser()).isEmpty();
        verify(ruleRepository, never()).countGroupedByCapBucketId(any());
    }
}

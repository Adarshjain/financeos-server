package com.financeos.domain.dashboard;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.financeos.core.exception.ValidationException;
import com.financeos.domain.account.AccountRepository;
import com.financeos.domain.account.AccountType;
import com.financeos.domain.dashboard.BuiltinWidgetRegistry.Entry;
import com.financeos.domain.dashboard.BuiltinWidgetRegistry.ParamSpec;
import com.financeos.domain.holding.HoldingRepository;
import com.financeos.domain.loan.LoanRepository;
import com.financeos.domain.reward.RewardCapBucketRepository;
import com.financeos.domain.reward.RewardMilestoneRepository;
import com.financeos.domain.reward.RewardRuleRepository;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** The four rewards tiles: catalog shape, param validation and the lazy availability facts behind them. */
class BuiltinWidgetRegistryRewardTrackersTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final BuiltinWidgetRegistry registry = new BuiltinWidgetRegistry(mapper);

    private ObjectNode params() {
        return mapper.createObjectNode();
    }

    private void assertTile(String key, String label, String subtitle, String href) {
        Entry e = registry.require(key);
        assertEquals(label, e.label(), key);
        assertEquals(BuiltinWidgetRegistry.KIND_COMPONENT, e.kind(), key);
        assertEquals(BuiltinWidgetRegistry.CATEGORY_CARDS_REWARDS, e.category(), key);
        assertEquals(25, e.minW(), key);
        assertEquals("/rewards", e.href(), key);
        assertEquals(subtitle, e.subtitle(), key);
        assertNull(e.view(), key);
        assertNull(e.templateType(), key);
        assertNull(e.datasource(), key);
        assertFalse(e.isTemplate(), key);
    }

    @Test
    void theFourEntriesExistWithTheirShape() {
        assertTile("rule_tracker", "Rule tracker", "One earning rule", "/rewards");
        assertTile("milestone_tracker", "Milestone tracker", "One milestone", "/rewards");
        assertTile("cap_tracker", "Cap tracker", "One cap", "/rewards");
        assertTile("rewards_total", "Rewards total", null, "/rewards");
        assertEquals("Spend under one earning rule in its current window, the reward earned and, when the rule is "
                + "capped, how much more spend reaches the cap.", registry.require("rule_tracker").description());
        assertEquals("Progress towards one milestone in its current window: how much is left, the days remaining "
                + "and the payout.", registry.require("milestone_tracker").description());
        assertEquals("How much of one shared cap is used in its current window and what is left.",
                registry.require("cap_tracker").description());
        assertEquals("One number: the rupee value of rewards earned in a period, across all cards or on one card.",
                registry.require("rewards_total").description());
    }

    @Test
    void referencesAreNewKindsOfPicker() {
        assertEquals(List.of(ParamSpec.uuidRef("ruleId", "reward_rule", true)), registry.require("rule_tracker").params());
        assertEquals(List.of(ParamSpec.uuidRef("milestoneId", "reward_milestone", true)),
                registry.require("milestone_tracker").params());
        assertEquals(List.of(ParamSpec.uuidRef("capBucketId", "reward_cap_bucket", true)),
                registry.require("cap_tracker").params());
        assertEquals("reward_rule", BuiltinWidgetRegistry.REF_REWARD_RULE);
        assertEquals("reward_milestone", BuiltinWidgetRegistry.REF_REWARD_MILESTONE);
        assertEquals("reward_cap_bucket", BuiltinWidgetRegistry.REF_REWARD_CAP_BUCKET);
    }

    @Test
    void rewardsTotalTakesAnOptionalPeriodAndCard() {
        List<ParamSpec> p = registry.require("rewards_total").params();
        assertEquals(2, p.size());
        assertEquals("period", p.get(0).name());
        assertEquals(BuiltinWidgetRegistry.PARAM_ENUM, p.get(0).type());
        assertFalse(p.get(0).required());
        assertEquals("current_fy", p.get(0).defaultValue().asText());
        assertEquals(List.of("this_month", "previous_month", "current_fy", "prev_fy", "last_12_months"),
                p.get(0).options());
        assertEquals(ParamSpec.uuidRef("accountId", BuiltinWidgetRegistry.REF_CREDIT_CARD, false), p.get(1));
    }

    @Test
    void validateParamsAcceptsAndRejects() {
        UUID id = UUID.randomUUID();
        for (String[] t : new String[][] {{"rule_tracker", "ruleId"}, {"milestone_tracker", "milestoneId"},
                {"cap_tracker", "capBucketId"}}) {
            Entry e = registry.require(t[0]);
            assertDoesNotThrow(() -> registry.validateParams(e, params().put(t[1], id.toString())), t[0]);
            assertThrows(ValidationException.class, () -> registry.validateParams(e, params()), t[0]);
            assertThrows(ValidationException.class, () -> registry.validateParams(e, null), t[0]);
            assertThrows(ValidationException.class, () -> registry.validateParams(e, params().put(t[1], "nope")), t[0]);
            assertThrows(ValidationException.class,
                    () -> registry.validateParams(e, params().put(t[1], id.toString()).put("x", 1)), t[0]);
        }
        Entry total = registry.require("rewards_total");
        assertDoesNotThrow(() -> registry.validateParams(total, null));
        assertDoesNotThrow(() -> registry.validateParams(total, params().put("period", "last_12_months")));
        assertDoesNotThrow(() -> registry.validateParams(total, params().put("period", "prev_fy")
                .put("accountId", id.toString())));
        assertThrows(ValidationException.class, () -> registry.validateParams(total, params().put("period", "last_week")));
        assertThrows(ValidationException.class, () -> registry.validateParams(total, params().put("accountId", "nope")));
    }

    // ------------------------------------------------------------------ availability

    private final UUID userId = UUID.randomUUID();
    private final RewardRuleRepository rules = mock(RewardRuleRepository.class);
    private final RewardMilestoneRepository milestones = mock(RewardMilestoneRepository.class);
    private final RewardCapBucketRepository buckets = mock(RewardCapBucketRepository.class);
    private final AccountRepository accounts = mock(AccountRepository.class);
    private final BuiltinAvailabilityService service = new BuiltinAvailabilityService(accounts,
            mock(LoanRepository.class), mock(HoldingRepository.class), null, rules, milestones, buckets);

    private String reason(String key) {
        return service.unavailableReason(registry.require(key), service.factsFor(userId));
    }

    @Test
    void eachTileSaysWhatToAddFirst() {
        assertEquals("Add an earning rule first", reason("rule_tracker"));
        assertEquals("Add a milestone first", reason("milestone_tracker"));
        assertEquals("Add a cap first", reason("cap_tracker"));
        assertEquals("Add a credit card first", reason("rewards_total"));
        assertEquals("Needs an earning rule", registry.require("rule_tracker").requires());
        assertEquals("Needs a milestone", registry.require("milestone_tracker").requires());
        assertEquals("Needs a cap", registry.require("cap_tracker").requires());
        assertEquals("Needs a credit card", registry.require("rewards_total").requires());

        when(rules.existsByUser_Id(userId)).thenReturn(true);
        when(milestones.existsByUser_Id(userId)).thenReturn(true);
        when(buckets.existsByUser_Id(userId)).thenReturn(true);
        when(accounts.existsByUser_IdAndType(userId, AccountType.credit_card)).thenReturn(true);
        assertNull(reason("rule_tracker"));
        assertNull(reason("milestone_tracker"));
        assertNull(reason("cap_tracker"));
        assertNull(reason("rewards_total"));
    }

    @Test
    void factsAreLazyAndMemoised() {
        BuiltinAvailability.Facts facts = service.factsFor(userId);
        verifyNoInteractions(rules, milestones, buckets);

        when(rules.existsByUser_Id(userId)).thenReturn(true);
        assertTrue(facts.hasRewardRule());
        assertTrue(facts.hasRewardRule());
        verify(rules, times(1)).existsByUser_Id(userId);
        verifyNoInteractions(milestones, buckets);

        when(buckets.existsByUser_Id(userId)).thenReturn(false);
        assertFalse(facts.hasRewardCapBucket());
        assertFalse(facts.hasRewardCapBucket());
        verify(buckets, times(1)).existsByUser_Id(userId);
        verifyNoInteractions(milestones);
    }

    @Test
    void withoutTheRewardRepositoriesThereIsNothingToTrack() {
        BuiltinAvailabilityService bare = new BuiltinAvailabilityService(accounts, mock(LoanRepository.class),
                mock(HoldingRepository.class));
        BuiltinAvailability.Facts facts = bare.factsFor(userId);
        assertFalse(facts.hasRewardRule());
        assertFalse(facts.hasRewardMilestone());
        assertFalse(facts.hasRewardCapBucket());
    }
}

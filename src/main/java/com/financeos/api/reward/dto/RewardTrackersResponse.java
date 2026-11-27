package com.financeos.api.reward.dto;

import java.time.LocalDate;
import java.util.List;

/** Answers in the order requested, one list per kind; never null. asOf is today. */
public record RewardTrackersResponse(
        LocalDate asOf,
        List<RuleTrackerResponse> rules,
        List<MilestoneTrackerResponse> milestones,
        List<CapTrackerResponse> caps,
        List<RewardTotalTrackerResponse> totals) {
}

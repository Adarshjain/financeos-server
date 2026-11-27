package com.financeos.api.reward.dto;

/**
 * State of one tracker item. OK: figures are filled. GONE: the id does not exist (or is not the
 * caller's); only the id and status are set. NOT_STARTED / ENDED: the rule or milestone is outside its
 * active dates today; identity and dates are set, figures are null.
 */
public enum RewardTrackerStatus {
    OK, GONE, NOT_STARTED, ENDED
}

package com.financeos.api.reward;

import com.financeos.api.reward.dto.RewardTrackersRequest;
import com.financeos.api.reward.dto.RewardTrackersResponse;
import com.financeos.domain.reward.RewardTrackerService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/rewards")
public class RewardTrackerController {

    private final RewardTrackerService rewardTrackerService;

    public RewardTrackerController(RewardTrackerService rewardTrackerService) {
        this.rewardTrackerService = rewardTrackerService;
    }

    /**
     * The dashboard's rule, milestone, cap and rewards-total tiles in one call: each card is evaluated
     * once however many tiles point at it. A missing or foreign id answers GONE, never an error.
     */
    @PostMapping("/trackers")
    public ResponseEntity<RewardTrackersResponse> getTrackers(@RequestBody RewardTrackersRequest request) {
        return ResponseEntity.ok(rewardTrackerService.track(request));
    }
}

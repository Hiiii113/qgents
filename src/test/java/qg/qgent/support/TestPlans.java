package qg.qgent.support;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import qg.qgent.harness.dto.AgentPlanResponse;
import qg.qgent.harness.service.AgentPlanService;

/** 不涉及计划持久化的运行场景从空计划开始。 */
public final class TestPlans {
    private TestPlans() {}

    public static AgentPlanService empty() {
        AgentPlanService plans = mock(AgentPlanService.class);
        when(plans.currentPlan(any(), any(), any())).thenAnswer(inv -> new AgentPlanResponse(
            inv.getArgument(0).toString(), inv.getArgument(1).toString(), inv.getArgument(2).toString(),
            "Agent", null, List.of(), 0, 0, 0L, null));
        return plans;
    }
}

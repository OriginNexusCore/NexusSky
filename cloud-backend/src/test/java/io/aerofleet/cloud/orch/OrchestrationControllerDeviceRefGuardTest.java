package io.aerofleet.cloud.orch;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.aerofleet.cloud.api.exception.ApiExceptionHandler.NotFoundException;
import io.aerofleet.cloud.orch.enums.ModuleType;
import io.aerofleet.cloud.orch.enums.StepAction;
import io.aerofleet.cloud.security.TenantContext;
import io.aerofleet.cloud.security.TenantVisibilityGuard;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** 复核 #476 Medium 回归：编排步骤 params JSON 里的设备引用不能在落库前绕过可见性校验。 */
class OrchestrationControllerDeviceRefGuardTest {

    @AfterEach
    void clear() {
        TenantContext.clear();
    }

    @Test
    void mappingStepParamsSysidIsCheckedBeforePlanCreation() {
        TenantContext.setTenantId(7);
        OrchestrationPlanService planService = mock(OrchestrationPlanService.class);
        TenantVisibilityGuard guard = mock(TenantVisibilityGuard.class);
        doThrow(new NotFoundException("sysid 5 unknown or not visible")).when(guard).requireVisible(5);
        OrchestrationController controller =
                new OrchestrationController(planService, guard, new ObjectMapper());

        OrchestrationController.TaskStepRequest step = new OrchestrationController.TaskStepRequest();
        step.setStepId("mapping-step");
        step.setModule(ModuleType.MAPPING);
        step.setAction(StepAction.CREATE_TASK);
        step.setParams("{\"sysid\":5,\"name\":\"cross-tenant\"}");

        OrchestrationController.CreatePlanRequest req = new OrchestrationController.CreatePlanRequest();
        req.setName("cross-tenant-plan");
        req.setResourcePool(List.of(7));
        req.setSteps(List.of(step));

        assertThatThrownBy(() -> controller.createPlan(req)).isInstanceOf(NotFoundException.class);
        verify(guard).requireVisible(5);
        verify(planService, never()).createPlan(any(), any(), any(), any());
    }
}

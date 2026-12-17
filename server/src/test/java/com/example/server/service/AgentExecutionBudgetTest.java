package com.example.server.service;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.example.server.dto.VideoContext;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class AgentExecutionBudgetTest {

  @Test
  void backgroundAnalysisGetsItsOwnDeadlineWithoutExtendingInteractiveOrParentBudgets() {
    var retrieval = mock(LongVideoContextService.class);
    var loop =
        new AgentLoopService(
            null,
            retrieval,
            mock(AgentCheckpointService.class),
            mock(AgentTelemetry.class),
            null,
            null,
            2,
            120_000,
            600_000,
            50_000,
            0);
    var context =
        new VideoContext(
            "fixture",
            "goal",
            List.of(new VideoContext.VideoSegment(0, 1000, "speech", null, null)));
    var observed = new ArrayList<Long>();
    when(retrieval.selectRelevant(any(), any()))
        .thenAnswer(
            call -> {
              observed.add(AgentExecutionBudget.remainingMillis());
              throw new AgentExecutionBudget.DeadlineExceededException("simulated deadline");
            });

    assertThrows(AgentLoopService.BudgetExceededException.class, () -> loop.run(1L, context));
    assertThrows(AgentLoopService.BudgetExceededException.class, () -> loop.run(context));
    try (var parent = AgentExecutionBudget.open(30_000)) {
      assertThrows(AgentLoopService.BudgetExceededException.class, () -> loop.run(1L, context));
      assertTrue(AgentExecutionBudget.remainingMillis() <= 30_000);
    }
    assertTrue(observed.get(0) > 590_000 && observed.get(0) <= 600_000);
    assertTrue(observed.get(1) > 110_000 && observed.get(1) <= 120_000);
    assertTrue(observed.get(2) <= 30_000);
    assertEquals(Long.MAX_VALUE, AgentExecutionBudget.remainingMillis());
  }

  @Test
  void rejectsWorkAfterDeadline() throws Exception {
    try (AgentExecutionBudget.Scope ignored = AgentExecutionBudget.open(1)) {
      Thread.sleep(5);
      assertThrows(
          AgentExecutionBudget.DeadlineExceededException.class,
          AgentExecutionBudget::remainingMillis);
    }
    assertDoesNotThrow(AgentExecutionBudget::remainingMillis);
  }
}

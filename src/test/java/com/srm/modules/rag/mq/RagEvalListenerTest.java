package com.srm.modules.rag.mq;

import com.srm.modules.rag.eval.RagEvalRunner;
import com.srm.modules.rag.eval.RetrieveMode;
import com.srm.modules.rag.eval.model.EvalReport;
import com.srm.modules.rag.service.RagEvalService;
import com.srm.modules.rag.service.RagEvalStoreService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RagEvalListenerTest {

    @Mock
    private RagEvalService ragEvalService;

    @Mock
    private RagEvalRunner ragEvalRunner;

    @Mock
    private RagEvalStoreService ragEvalStoreService;

    @InjectMocks
    private RagEvalListener listener;

    @Test
    void marksFailedWhenEvaluationThrows() {
        EvalTaskMessage message = new EvalTaskMessage(123L, 5, "FULL");
        when(ragEvalService.loadGoldenDataset()).thenReturn(List.of());
        when(ragEvalRunner.run(eq(123L), anyList(), eq(5), eq(RetrieveMode.FULL)))
                .thenThrow(new IllegalStateException("evaluation failed"));

        listener.onEvalTask(message);

        verify(ragEvalStoreService).markRunning(123L);
        verify(ragEvalStoreService).markFailed(123L);
        verify(ragEvalStoreService, never()).markCompleted(anyLong(), any(EvalReport.class));
    }

    @Test
    void marksFailedWhenMarkRunningThrows() {
        EvalTaskMessage message = new EvalTaskMessage(456L, 5, "NO_RERANK");
        doThrow(new IllegalStateException("database unavailable"))
                .when(ragEvalStoreService).markRunning(456L);

        listener.onEvalTask(message);

        verify(ragEvalStoreService).markFailed(456L);
        verifyNoInteractions(ragEvalService, ragEvalRunner);
    }
}

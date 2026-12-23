package com.srm.modules.rag.service;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.srm.modules.rag.vo.VectorDocument;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class RerankServiceTest {

    private final Logger logger = (Logger) LoggerFactory.getLogger(RerankService.class);
    private final ListAppender<ILoggingEvent> logAppender = new ListAppender<>();

    @BeforeEach
    void attachLogAppender() {
        logAppender.start();
        logger.addAppender(logAppender);
    }

    @AfterEach
    void detachLogAppender() {
        logger.detachAppender(logAppender);
        logAppender.stop();
    }

    @Test
    void parsesRankedResults() {
        StubRerankService service = new StubRerankService("""
                {
                  "output": {
                    "results": [
                      {"index": 1, "relevance_score": 0.93},
                      {"index": 0, "relevance_score": 0.27}
                    ]
                  }
                }
                """);
        List<VectorDocument> candidates = List.of(doc("a"), doc("b"));

        List<VectorDocument> result = service.rerank("query", candidates, 2);

        assertThat(result).hasSize(2);
        assertThat(result.get(0).id()).isEqualTo("b");
        assertThat(result.get(0).similarity()).isEqualTo(0.93);
        assertThat(result.get(1).id()).isEqualTo("a");
        assertThat(result.get(1).similarity()).isEqualTo(0.27);
    }

    @Test
    void missingOutputLogsProviderErrorAndFallsBackWithoutStacktrace() {
        StubRerankService service = new StubRerankService(
                "{\"code\":\"InvalidParameter\",\"message\":\"model not found\",\"request_id\":\"req-1\"}");
        List<VectorDocument> candidates = List.of(doc("a"), doc("b"), doc("c"));

        List<VectorDocument> result = service.rerank("query", candidates, 2);

        assertThat(result).isEqualTo(List.of(candidates.get(0), candidates.get(1)));
        assertThat(logAppender.list).isNotEmpty();
        assertThat(logAppender.list).anyMatch(event ->
                event.getFormattedMessage().contains("InvalidParameter")
                        && event.getFormattedMessage().contains("model not found"));
        assertThat(logAppender.list).allMatch(event -> event.getThrowableProxy() == null);
    }

    private static VectorDocument doc(String id) {
        return new VectorDocument(id, id + " content", "{}", 0.5);
    }

    private static class StubRerankService extends RerankService {

        private final String response;

        private StubRerankService(String response) {
            this.response = response;
            ReflectionTestUtils.setField(this, "model", "test-model");
            ReflectionTestUtils.setField(this, "baseUrl", "http://localhost/rerank");
            ReflectionTestUtils.setField(this, "apiKey", "test-key");
        }

        @Override
        protected String callRerankApi(String requestBody) {
            return response;
        }
    }
}

package vn.rikkei.libra;

import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
class AiApiTest {

    static HttpServer fake;
    static volatile String reply = "{}";
    static volatile int statusCode = 200;
    static final AtomicInteger callCount = new AtomicInteger(0);

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) throws Exception {
        fake = HttpServer.create(new InetSocketAddress(0), 0);
        fake.createContext("/chat/completions", ex -> {
            callCount.incrementAndGet();
            if (statusCode != 200) {
                byte[] err = "{\"error\":\"rate_limit\"}".getBytes(StandardCharsets.UTF_8);
                if (statusCode == 429) {
                    ex.getResponseHeaders().add("Retry-After", "0");
                    statusCode = 200;
                    ex.sendResponseHeaders(429, err.length);
                } else {
                    ex.sendResponseHeaders(statusCode, err.length);
                }
                ex.getResponseBody().write(err);
                ex.close();
                return;
            }
            String json = new ObjectMapper().writeValueAsString(
                    Map.of("choices", List.of(Map.of("message",
                            Map.of("role", "assistant", "content", reply)))));
            byte[] b = json.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        fake.start();
        r.add("llm.base-url", () -> "http://localhost:" + fake.getAddress().getPort());
        r.add("llm.api-key", () -> "test-key");
        r.add("llm.model", () -> "gemini-2.5-flash");
        r.add("llm.timeout-seconds", () -> "5");
    }

    @AfterAll
    static void stop() {
        fake.stop(0);
    }

    @BeforeEach
    void reset() {
        statusCode = 200;
        callCount.set(0);
    }

    @Autowired
    private MockMvc mvc;

    @Test
    void recommendFiltersHallucinationsDuplicatesAndStripsMarkdown() throws Exception {
        reply = """
                ```json
                {
                  "recommendations": [
                    {"bookId": 99999, "reason": "Bịa"},
                    {"bookId": 2, "reason": "Truyện trinh thám kinh điển"},
                    {"bookId": 2, "reason": "Trùng lặp"},
                    {"bookId": 1, "reason": "Tiểu thuyết nổi tiếng"}
                  ]
                }
                ```
                """;

        mvc.perform(post("/api/ai/recommendations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\": \"  Tôi thích truyện trinh thám  \", \"limit\": 1}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.query").value("Tôi thích truyện trinh thám"))
                .andExpect(jsonPath("$.model").value("gemini-2.5-flash"))
                .andExpect(jsonPath("$.items", hasSize(1)))
                .andExpect(jsonPath("$.items[0].bookId").value(2))
                .andExpect(jsonPath("$.items[0].title").value("Sherlock Holmes Toàn Tập"))
                .andExpect(jsonPath("$.items[0].reason").value("Truyện trinh thám kinh điển"));

        // Second call with same normalized query and limit hits cache
        int callsBefore = callCount.get();
        mvc.perform(post("/api/ai/recommendations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\": \"tôi thích truyện trinh thám\", \"limit\": 1}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(1)));
        assertEquals(callsBefore, callCount.get());
    }

    @Test
    void invalidInputReturns400WithoutCallingLlm() throws Exception {
        mvc.perform(post("/api/ai/recommendations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\": \"   \", \"limit\": 2}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_FAILED"));

        assertEquals(0, callCount.get());
    }

    @Test
    void badJsonRetriesOnceThenReturns502() throws Exception {
        reply = "Không phải JSON hợp lệ";
        mvc.perform(post("/api/ai/recommendations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\": \"Sách khoa học\", \"limit\": 2}"))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.error").value("AI_BAD_OUTPUT"));

        assertEquals(2, callCount.get());
    }

    @Test
    void rateLimit429RetriesAndSucceeds() throws Exception {
        statusCode = 429;
        reply = "{\"recommendations\": [{\"bookId\": 2, \"reason\": \"Phù hợp\"}]}";

        mvc.perform(post("/api/ai/recommendations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\": \"Sách trinh thám mới\", \"limit\": 2}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(1)));

        assertEquals(2, callCount.get());
    }
}

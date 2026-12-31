package com.arthur.labops;

import static com.arthur.labops.TestAuth.bearer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 验证默认配置（labops.ai-copilot.enabled=false）下 AI Copilot 返回清晰 503 提示且不影响主业务。
 */
@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class AiCopilotDisabledDefaultIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void returns503WhenAiCopilotDisabledByDefault() throws Exception {
        String adminAuth = bearer(mockMvc, objectMapper, "admin", "admin123");

        mockMvc.perform(get("/api/ai-copilot/equipment/predictive-maintenance")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("AI_COPILOT_DISABLED"));

        // 未启用 AI Sidecar 时原有主业务完全正常运行
        mockMvc.perform(get("/api/equipment")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk());
    }
}

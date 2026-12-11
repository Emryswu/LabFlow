package com.arthur.labops;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import com.arthur.labops.user.PlatformUser;
import com.arthur.labops.user.PlatformUserRepository;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 登录被禁用的账号，必须和密码错误无法区分。
 *
 * <p>AuthService 故意不自己检查 enabled：Spring Security 的认证前检查会在比对密码前
 * 拒绝被禁用的账号，所以两条路径都返回 AUTHENTICATION_FAILED。攻击者即使拿着某个
 * 停用账号的正确密码，也无法从响应里得到任何信息。
 */
@SpringBootTest
@AutoConfigureMockMvc
class DisabledAccountLoginIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private PlatformUserRepository userRepository;

    @AfterEach
    void reenableStudent() {
        userRepository.findByUsername("student").ifPresent(user -> {
            user.setEnabled(true);
            userRepository.saveAndFlush(user);
        });
        TestAuth.clearCache();
    }

    @Test
    void disabledAccountIsIndistinguishableFromWrongPassword() throws Exception {
        PlatformUser student = userRepository.findByUsername("student").orElseThrow();
        student.setEnabled(false);
        userRepository.saveAndFlush(student);

        // 密码正确，但账号已停用。
        mockMvc.perform(login("student", "student123"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTHENTICATION_FAILED"));

        // 同一个停用账号，密码错误：响应码完全相同。
        mockMvc.perform(login("student", "definitely-not-the-password"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTHENTICATION_FAILED"));
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder login(
            String username, String password) throws Exception {
        return post("/api/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(
                        Map.of("username", username, "password", password)));
    }
}

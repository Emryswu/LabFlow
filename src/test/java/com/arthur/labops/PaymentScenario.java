package com.arthur.labops;

import static com.arthur.labops.TestAuth.bearer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 把一个收费预约推进到等着收钱的那一步，这样支付测试可以直接从“订单已开出”开始，
 * 不用每次重复六个调用。
 */
final class PaymentScenario {

    private final MockMvc mockMvc;
    private final ObjectMapper objectMapper;

    PaymentScenario(MockMvc mockMvc, ObjectMapper objectMapper) {
        this.mockMvc = mockMvc;
        this.objectMapper = objectMapper;
    }

    Long createPricedEquipment(String codePrefix, long hourlyPriceCents) throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("code", codePrefix + "-" + UUID.randomUUID().toString().substring(0, 8));
        body.put("name", "计价设备");
        body.put("category", "分析仪器");
        body.put("location", "A301");
        body.put("hourlyPriceCents", hourlyPriceCents);
        MvcResult result = mockMvc.perform(post("/api/equipment")
                        .header(HttpHeaders.AUTHORIZATION, bearer(mockMvc, objectMapper, "admin", "admin123"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isCreated())
                .andReturn();
        return Long.valueOf(String.valueOf(read(result).get("id")));
    }

    /** 创建一个一小时后开始、时长 {@code hours} 小时的预约。 */
    Long createReservation(Long equipmentId, long hours) throws Exception {
        Instant start = Instant.now().plus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS);
        MvcResult result = mockMvc.perform(post("/api/reservations")
                        .header(HttpHeaders.AUTHORIZATION, bearer(mockMvc, objectMapper, "student", "student123"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "equipmentId", equipmentId,
                                "purpose", "支付链路测试",
                                "startTime", start.toString(),
                                "endTime", start.plus(hours, ChronoUnit.HOURS).toString()))))
                .andExpect(status().isCreated())
                .andReturn();
        return Long.valueOf(String.valueOf(read(result).get("id")));
    }

    /** 以老师身份批准。收费预约会进入 AWAITING_PAYMENT，而不是 APPROVED。 */
    Map<String, Object> approve(Long reservationId) throws Exception {
        MvcResult result = mockMvc.perform(patch("/api/reservations/" + reservationId + "/decision")
                        .header(HttpHeaders.AUTHORIZATION, bearer(mockMvc, objectMapper, "teacher", "teacher123"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("decision", "APPROVED"))))
                .andExpect(status().isOk())
                .andReturn();
        return read(result);
    }

    Map<String, Object> cancelAsStudent(Long reservationId) throws Exception {
        MvcResult result = mockMvc.perform(patch("/api/reservations/" + reservationId + "/cancel")
                        .header(HttpHeaders.AUTHORIZATION, bearer(mockMvc, objectMapper, "student", "student123")))
                .andExpect(status().isOk())
                .andReturn();
        return read(result);
    }

    /** 以指定用户调用付款接口，返回 HTTP 状态码。 */
    int payViaApi(String orderNo, String username, String password) throws Exception {
        return mockMvc.perform(post("/api/payments/orders/" + orderNo + "/pay")
                        .header(HttpHeaders.AUTHORIZATION, bearer(mockMvc, objectMapper, username, password)))
                .andReturn()
                .getResponse()
                .getStatus();
    }

    private Map<String, Object> read(MvcResult result) throws Exception {
        return objectMapper.readValue(result.getResponse().getContentAsByteArray(), new TypeReference<>() {});
    }
}

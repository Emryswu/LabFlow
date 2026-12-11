package com.arthur.labops.payment;

import jakarta.validation.Valid;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.arthur.labops.common.BusinessException;

@RestController
@RequestMapping("/api/payments")
public class PaymentController {

    public static final String CALLBACK_TOKEN_HEADER = "X-Channel-Token";

    private final PaymentCallbackIngest callbackIngest;
    private final PaymentQueryService queryService;
    private final PaymentProperties properties;

    public PaymentController(PaymentCallbackIngest callbackIngest,
                             PaymentQueryService queryService,
                             PaymentProperties properties) {
        this.callbackIngest = callbackIngest;
        this.queryService = queryService;
        this.properties = properties;
    }

    /**
     * 渠道回调接口。从 Spring Security 的角度看不需要认证（网关没有平台账号），
     * 所以用共享令牌代替真实对接时会做的签名验证。
     */
    @PostMapping("/callback")
    PaymentCallbackResult callback(@RequestHeader(name = CALLBACK_TOKEN_HEADER, required = false) String token,
                                   @Valid @RequestBody PaymentCallbackRequest request) {
        if (!PaymentCallbackTokenValidator.matchesPresentedToken(properties.getCallbackToken(), token)) {
            throw BusinessException.unauthorized("PAYMENT_CALLBACK_UNAUTHORIZED", "渠道回调校验失败");
        }
        return callbackIngest.ingest(request);
    }

    @GetMapping("/orders/{orderNo}")
    PaymentOrderResponse findOrder(@PathVariable String orderNo) {
        return queryService.findOrder(orderNo);
    }

    @PostMapping("/orders/{orderNo}/pay")
    PaymentOrderResponse pay(@PathVariable String orderNo) {
        return queryService.payThroughChannel(orderNo);
    }
}

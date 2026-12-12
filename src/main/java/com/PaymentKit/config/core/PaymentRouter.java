package com.PaymentKit.config.core;

import jakarta.validation.Valid;
import org.springframework.stereotype.Service;
import org.springframework.validation.annotation.Validated;
import com.PaymentKit.config.persistence.PaymentProvider;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
@Validated
public class PaymentRouter {
    private final Map<PaymentProvider, PaymentGateway> gateways;

    // Spring automatically injects all active PaymentGateway beans (Mpesa, PayPal, or both)
    public PaymentRouter(List<PaymentGateway> gatewayList) {
        this.gateways = gatewayList.stream()
                .collect(Collectors.toMap(PaymentGateway::getProvider, Function.identity()));
    }

    public PaymentResponse charge(@Valid ChargeRequest request) {
        return getGateway(request.provider()).charge(request);
    }

    public PaymentResponse payout(@Valid PayoutRequest request) {
        return getGateway(request.provider()).payout(request);
    }

    public PaymentResponse refund(@Valid RefundRequest request) {
        return getGateway(request.provider()).refund(request);
    }

    public PaymentResponse checkStatus(PaymentProvider provider, String referenceId) {
        return getGateway(provider).checkStatus(referenceId);
    }

    private PaymentGateway getGateway(PaymentProvider provider) {
        PaymentGateway gateway = gateways.get(provider);
        if (gateway == null) {
            throw new IllegalStateException("Payment provider " + provider + " is not enabled or configured.");
        }
        return gateway;
    }
}

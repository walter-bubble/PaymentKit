package com.PaymentKit.config.core;

import com.PaymentKit.config.persistence.PaymentProvider;

public interface PaymentGateway {
    PaymentProvider getProvider();
    PaymentResponse charge(ChargeRequest request);
    PaymentResponse payout(PayoutRequest request);
    PaymentResponse refund(RefundRequest request);
    PaymentResponse checkStatus(String referenceId);
}

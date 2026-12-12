package com.PaymentKit.config.core;

import lombok.Builder;
import com.PaymentKit.config.persistence.PaymentProvider;
import com.PaymentKit.config.persistence.TransactionStatus;

import java.math.BigDecimal;
@Builder
public record PaymentResponse(
        String referenceId,
        PaymentProvider provider,
        TransactionStatus status,
        BigDecimal amount,
        String currency,
        String providerCheckoutId,
        String providerReceiptNumber,
        String nextActionType,
        String nextActionPayload,
        String message
) {
}

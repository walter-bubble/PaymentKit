package com.PaymentKit.config.core;

import com.PaymentKit.config.persistence.PaymentProvider;
import com.PaymentKit.config.persistence.TransactionStatus;
import com.PaymentKit.config.persistence.TransactionType;

import java.math.BigDecimal;

public record PaymentEvent(
        String referenceId,
        PaymentProvider provider,
        TransactionType type,
        TransactionStatus status,
        BigDecimal amount,
        String currency,
        String accountReference,
        String providerReceiptNumber,
        String failureReason
) {
}

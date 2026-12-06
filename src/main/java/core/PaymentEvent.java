package core;

import persistence.PaymentProvider;
import persistence.TransactionStatus;
import persistence.TransactionType;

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

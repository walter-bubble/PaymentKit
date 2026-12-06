package core;

import lombok.Builder;
import persistence.PaymentProvider;
import persistence.TransactionStatus;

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

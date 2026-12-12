package com.PaymentKit.config.core;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import com.PaymentKit.config.persistence.PaymentProvider;

import java.math.BigDecimal;

public record RefundRequest(
        @NotNull
        PaymentProvider provider,

        @NotBlank
        String originalReferenceId,

        @NotNull
        @DecimalMin("1.00")
        BigDecimal amount,

        String reason
) {
}

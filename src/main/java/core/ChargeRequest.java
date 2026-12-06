package core;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import persistence.PaymentProvider;

import java.math.BigDecimal;

public record ChargeRequest(
        @NotNull
        PaymentProvider provider,

        @NotBlank
        String referenceId,

        @NotNull @DecimalMin("1.00")
        BigDecimal amount,

        @NotBlank
        String currency,

        @NotBlank
        String customerIdentifier,

        String description
) {
}

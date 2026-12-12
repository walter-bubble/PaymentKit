package com.PaymentKit.config.persistence;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

public interface PaymentTransactionRepository extends JpaRepository<PaymentTransaction, UUID> {
    Optional<PaymentTransaction>findByReferenceId(String referenceId);
    Optional<PaymentTransaction> findByProviderCheckoutId(String providerCheckoutId);
    Optional<PaymentTransaction>findByProviderReceiptNumber(String receiptNumber);
}

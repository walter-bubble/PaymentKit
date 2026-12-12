package com.PaymentKit.config.persistence;

import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

@Data
@Entity
@Table(name = "payment_transactions", indexes = {
        @Index(name = "idx_payment_ref_id", columnList = "referenceId", unique = true),
        @Index(name = "idx_provider_checkout_id", columnList = "providerCheckoutId"),
        @Index(name = "idx_provider_receipt", columnList = "providerReceiptNumber")
})
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class PaymentTransaction {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(nullable = false,unique = true,length = 100)
    private String referenceId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false,length = 20)
    private PaymentProvider provider;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false,length = 20)
    private TransactionType type;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false,length = 20)
    private TransactionStatus status;

    @Column(nullable = false,precision = 19,scale = 4)
    private BigDecimal amount;

    @Column(nullable = false,length = 10)
    private String currency;

    @Column(length = 150)
    private String accountReference;

    @Column(length=150)
    private String providerCheckoutId;

    @Column(length=150)
    private String providerReceiptNumber;

    @Column(length=500)
    private String failureReason;

    @Column(columnDefinition = "TEXT")
    private String rawPayload;

    @CreationTimestamp
    @Column(nullable = false,updatable = false)
    private Instant createdAt;

    @UpdateTimestamp
    @Column(nullable = false)
    private Instant updatedAt;
}

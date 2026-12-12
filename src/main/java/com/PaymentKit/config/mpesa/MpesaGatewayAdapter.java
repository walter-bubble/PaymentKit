package com.PaymentKit.config.mpesa;
import com.PaymentKit.config.PaymentKitProperties;
import com.PaymentKit.config.core.*;
import com.PaymentKit.config.persistence.*;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.math.RoundingMode;
import java.util.Map;

@Slf4j
@Service
@ConditionalOnProperty(prefix = "payment-kit.mpesa", name = "enabled", havingValue = "true")
public class MpesaGatewayAdapter  implements PaymentGateway {

    private final PaymentKitProperties properties;
    private final MpesaTokenService tokenService;
    private final MpesaSecurityUtil securityUtil;
    private final PaymentTransactionRepository repository;
    private final RestClient restClient;
    private final ApplicationEventPublisher eventPublisher;

    public MpesaGatewayAdapter(PaymentKitProperties properties, MpesaTokenService tokenService, MpesaSecurityUtil securityUtil, PaymentTransactionRepository repository, RestClient.Builder restClientBuilder, ApplicationEventPublisher eventPublisher) {
        this.properties = properties;
        this.tokenService = tokenService;
        this.securityUtil = securityUtil;
        this.repository = repository;
        this.restClient = restClientBuilder.build();
        this.eventPublisher = eventPublisher;
    }

    @Override
    public PaymentProvider getProvider() {
        return PaymentProvider.MPESA;
    }

    //1. STK PUSH (Lipa Na M-Pesa Online)
    @Override
    @Transactional
    public PaymentResponse charge(ChargeRequest request) {
        // Idempotency check: return existing record if referenceId was already processed
        var existing = repository.findByReferenceId(request.referenceId());
        if (existing.isPresent()) {
            return mapToResponse(existing.get(), "WAIT_FOR_PIN", "Duplicate request: returning existing transaction");
        }

        var mpesa = properties.getMpesa();
        String phone = normalizePhoneNumber(request.customerIdentifier());
        String timestamp = securityUtil.generateTimestamp();
        String password = securityUtil.generateStkPassword(mpesa.getStkShortCode(), mpesa.getStkPasskey(), timestamp);
        int wholeAmount = request.amount().setScale(0, RoundingMode.HALF_UP).intValue();

        String shortAccountRef = request.referenceId().length() > 12
                ? request.referenceId().substring(0, 12)
                : request.referenceId();
        String shortDesc = (request.description() != null && !request.description().isBlank())
                ? (request.description().length() > 13 ? request.description().substring(0, 13) : request.description())
                : "RentPayment";

        PaymentTransaction tx = PaymentTransaction.builder()
                .referenceId(request.referenceId())
                .provider(PaymentProvider.MPESA)
                .type(TransactionType.STK_PUSH)
                .status(TransactionStatus.PENDING)
                .amount(request.amount())
                .currency("KES")
                .accountReference(shortAccountRef)
                .build();
        repository.save(tx);

        Map<String, Object> payload = Map.ofEntries(
                Map.entry("BusinessShortCode", mpesa.getStkShortCode()),
                Map.entry("Password", password),
                Map.entry("Timestamp", timestamp),
                Map.entry("TransactionType", "CustomerPayBillOnline"),
                Map.entry("Amount", wholeAmount),
                Map.entry("PartyA", phone),
                Map.entry("PartyB", mpesa.getStkShortCode()),
                Map.entry("PhoneNumber", phone),
                Map.entry("CallBackURL", mpesa.getStkCallbackUrl()),
                Map.entry("AccountReference", shortAccountRef),
                Map.entry("TransactionDesc", shortDesc)
        );

        Map<?, ?> response = postToDaraja("/mpesa/stkpush/v1/processrequest", payload);
        String checkoutRequestId = String.valueOf(response.get("CheckoutRequestID"));

        tx.setProviderCheckoutId(checkoutRequestId);
        repository.save(tx);

        return mapToResponse(tx, "WAIT_FOR_PIN", "STK Push sent to " + phone + ". Prompting for M-Pesa PIN.");
    }


    //2. B2C DISBURSEMENT (Send Money to Customer)
    @Override
    @Transactional
    public PaymentResponse payout(PayoutRequest request) {
        var existing = repository.findByReferenceId(request.referenceId());
        if (existing.isPresent()) {
            return mapToResponse(existing.get(), "NONE", "Duplicate payout: returning existing transaction");
        }

        var mpesa = properties.getMpesa();
        String phone = normalizePhoneNumber(request.recipientIdentifier());
        String securityCredential = securityUtil.generateSecurityCredential(
                mpesa.getInitiatorPassword(), mpesa.getCertificatePath());
        int wholeAmount = request.amount().setScale(0, RoundingMode.HALF_UP).intValue();

        PaymentTransaction tx = PaymentTransaction.builder()
                .referenceId(request.referenceId())
                .provider(PaymentProvider.MPESA)
                .type(TransactionType.B2C)
                .status(TransactionStatus.PENDING)
                .amount(request.amount())
                .currency("KES")
                .accountReference(phone)
                .build();
        repository.save(tx);

        Map<String, Object> payload = Map.ofEntries(
                Map.entry("OriginatorConversationID", request.referenceId()),
                Map.entry("InitiatorName", mpesa.getInitiatorName()),
                Map.entry("SecurityCredential", securityCredential),
                Map.entry("CommandID", "BusinessPayment"), // Options: SalaryPayment, BusinessPayment, PromotionPayment
                Map.entry("Amount", wholeAmount),
                Map.entry("PartyA", mpesa.getB2cShortCode()),
                Map.entry("PartyB", phone),
                Map.entry("Remarks", request.reason() != null ? request.reason() : "Disbursement"),
                Map.entry("QueueTimeOutURL", mpesa.getQueueTimeoutUrl()),
                Map.entry("ResultURL", mpesa.getResultUrl()),
                Map.entry("Occasion", "")
        );

        Map<?, ?> response = postToDaraja("/mpesa/b2c/v3/paymentrequest", payload);
        String conversationId = String.valueOf(response.get("ConversationID"));

        tx.setProviderCheckoutId(conversationId);
        repository.save(tx);

        return mapToResponse(tx, "NONE", "B2C payout initiated to " + phone);
    }


    //3. REVERSAL (Reverse a Completed M-Pesa Transaction)
    @Override
    @Transactional
    public PaymentResponse refund(RefundRequest request) {
        PaymentTransaction originalTx = repository.findByReferenceId(request.originalReferenceId())
                .orElseThrow(() -> new IllegalArgumentException("Original transaction not found: " + request.originalReferenceId()));

        if (originalTx.getStatus() != TransactionStatus.COMPLETED || originalTx.getProviderReceiptNumber() == null) {
            throw new IllegalStateException("Only COMPLETED transactions with an M-Pesa receipt number can be reversed.");
        }

        var mpesa = properties.getMpesa();
        String securityCredential = securityUtil.generateSecurityCredential(
                mpesa.getInitiatorPassword(), mpesa.getCertificatePath());
        int wholeAmount = request.amount().setScale(0, RoundingMode.HALF_UP).intValue();
        String reversalRef = "REV-" + originalTx.getReferenceId();

        PaymentTransaction reversalTx = PaymentTransaction.builder()
                .referenceId(reversalRef)
                .provider(PaymentProvider.MPESA)
                .type(TransactionType.REFUND)
                .status(TransactionStatus.PENDING)
                .amount(request.amount())
                .currency("KES")
                .accountReference(originalTx.getAccountReference())
                .build();
        repository.save(reversalTx);

        Map<String, Object> payload = Map.ofEntries(
                Map.entry("Initiator", mpesa.getInitiatorName()),
                Map.entry("SecurityCredential", securityCredential),
                Map.entry("CommandID", "TransactionReversal"),
                Map.entry("TransactionID", originalTx.getProviderReceiptNumber()), // e.g., SJ74K9L2M1
                Map.entry("Amount", wholeAmount),
                Map.entry("ReceiverParty", mpesa.getStkShortCode()),
                Map.entry("RecieverIdentifierType", "11"), // 11 = Organization Shortcode (note Daraja's spelling 'Reciever')
                Map.entry("ResultURL", mpesa.getResultUrl()),
                Map.entry("QueueTimeOutURL", mpesa.getQueueTimeoutUrl()),
                Map.entry("Remarks", request.reason() != null ? request.reason() : "Customer Refund"),
                Map.entry("Occasion", "")
        );

        Map<?, ?> response = postToDaraja("/mpesa/reversal/v1/request", payload);
        reversalTx.setProviderCheckoutId(String.valueOf(response.get("ConversationID")));
        repository.save(reversalTx);
        return mapToResponse(reversalTx, "NONE", "M-Pesa reversal request submitted for receipt " + originalTx.getProviderReceiptNumber());
    }

    //4. TRANSACTION STATUS QUERY (Active Verification)
    @Override
    @Transactional
    public PaymentResponse checkStatus(String referenceId) {
        PaymentTransaction tx = repository.findByReferenceId(referenceId)
                .orElseThrow(() -> new IllegalArgumentException("Transaction not found: " + referenceId));
        if (tx.getStatus() == TransactionStatus.COMPLETED || tx.getStatus() == TransactionStatus.FAILED) {
            return mapToResponse(tx, "NONE", tx.getFailureReason() != null ? tx.getFailureReason() : "Retrieved finalized status from ledger");
        }
        var mpesa = properties.getMpesa();
// <--- ADDED: Active STK Push Query (/mpesa/stkpushquery/v1/query) to recover lost/delayed callbacks
        if (tx.getType() == TransactionType.STK_PUSH && tx.getProviderCheckoutId() != null) {
            String timestamp = securityUtil.generateTimestamp();
            String password = securityUtil.generateStkPassword(mpesa.getStkShortCode(), mpesa.getStkPasskey(), timestamp);
            Map<String, Object> queryPayload = Map.of(
                    "BusinessShortCode", mpesa.getStkShortCode(),
                    "Password", password,
                    "Timestamp", timestamp,
                    "CheckoutRequestID", tx.getProviderCheckoutId()
            );
            try {
                Map queryResponse = postToDaraja("/mpesa/stkpushquery/v1/query", queryPayload);
                String resultCode = String.valueOf(queryResponse.get("ResultCode"));
                String resultDesc = String.valueOf(queryResponse.get("ResultDesc"));
                if ("0".equals(resultCode)) {
                    tx.setStatus(TransactionStatus.COMPLETED);
                    repository.save(tx);
                    eventPublisher.publishEvent(new PaymentEvent(
                            tx.getReferenceId(),
                            tx.getProvider(),
                            tx.getType(),
                            tx.getStatus(),
                            tx.getAmount(),
                            tx.getCurrency(),
                            tx.getAccountReference(),
                            tx.getProviderReceiptNumber(),
                            null
                    ));
                } else if (!"null".equals(resultCode)) {
                    tx.setStatus(TransactionStatus.FAILED);
                    tx.setFailureReason(resultDesc);
                    repository.save(tx);
                    // <--- ADDED: Publish FAILED event
                    eventPublisher.publishEvent(new PaymentEvent(
                            tx.getReferenceId(),
                            tx.getProvider(),
                            tx.getType(),
                            tx.getStatus(),
                            tx.getAmount(),
                            tx.getCurrency(),
                            tx.getAccountReference(),
                            null,
                            resultDesc
                    ));
                }
            } catch (Exception ex) {
                log.warn("STK Query still pending or unavailable for {}: {}", referenceId, ex.getMessage());
            }
            return mapToResponse(tx, "NONE", tx.getFailureReason() != null ? tx.getFailureReason() : "Transaction is currently " + tx.getStatus());
        }
        if (tx.getProviderReceiptNumber() != null) {
            String securityCredential = securityUtil.generateSecurityCredential(
                    mpesa.getInitiatorPassword(), mpesa.getCertificatePath());
            Map<String, Object> payload = Map.ofEntries(
                    Map.entry("Initiator", mpesa.getInitiatorName()),
                    Map.entry("SecurityCredential", securityCredential),
                    Map.entry("CommandID", "TransactionStatusQuery"),
                    Map.entry("TransactionID", tx.getProviderReceiptNumber()),
                    Map.entry("OriginatorConversationID", tx.getReferenceId()),
                    Map.entry("PartyA", mpesa.getStkShortCode()),
                    Map.entry("IdentifierType", "4"),
                    Map.entry("ResultURL", mpesa.getResultUrl()),
                    Map.entry("QueueTimeOutURL", mpesa.getQueueTimeoutUrl()),
                    Map.entry("Remarks", "StatusCheck"),
                    Map.entry("Occasion", "")
            );
// <--- CHANGED: Removed /com/PaymentKit/config prefix
            postToDaraja("/mpesa/transactionstatus/v1/query", payload);
        }
        return mapToResponse(tx, "NONE", "Transaction is currently " + tx.getStatus());
    }
    // Helper Methods
    private Map postToDaraja(String endpoint, Map<String, Object> payload) {
        String token = tokenService.getAccessToken();
        String url = properties.getMpesa().getBaseUrl() + endpoint;
        log.debug("Calling Daraja endpoint: {}", url);
        try { // <--- ADDED: Catch Daraja HTTP & network errors cleanly
            return restClient.post()
                    .uri(url)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload)
                    .retrieve()
                    .body(Map.class);
        } catch (RestClientResponseException ex) {
            log.error("Daraja HTTP {} error at {}: {}", ex.getStatusCode(), endpoint, ex.getResponseBodyAsString());
            throw new IllegalStateException("M-Pesa gateway rejected request (" + ex.getStatusCode().value() + "): " + ex.getResponseBodyAsString(), ex);
        } catch (RestClientException ex) {
            log.error("Daraja network error at {}: {}", endpoint, ex.getMessage());
            throw new IllegalStateException("Unable to reach M-Pesa gateway: " + ex.getMessage(), ex);
        }
    }
    private String normalizePhoneNumber(String rawPhone) {
        String digits = rawPhone.replaceAll("[^0-9]", "");
        if (digits.startsWith("0") && digits.length() == 10) {
            return "254" + digits.substring(1);
        }
        if (digits.startsWith("254") && digits.length() == 12) {
            return digits;
        }
        throw new IllegalArgumentException("Invalid Kenyan phone number format: " + rawPhone);
    }
    private PaymentResponse mapToResponse(PaymentTransaction tx, String nextActionType, String message) {
        return PaymentResponse.builder()
                .referenceId(tx.getReferenceId())
                .provider(tx.getProvider())
                .status(tx.getStatus())
                .amount(tx.getAmount())
                .currency(tx.getCurrency())
                .providerCheckoutId(tx.getProviderCheckoutId())
                .providerReceiptNumber(tx.getProviderReceiptNumber())
                .nextActionType(nextActionType)
                .message(message)
                .build();
    }
}
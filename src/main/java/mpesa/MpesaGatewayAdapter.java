package mpesa;
import config.PaymentKitProperties;
import core.*;
import persistence.*;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestClient;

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

    public MpesaGatewayAdapter(PaymentKitProperties properties, MpesaTokenService tokenService, MpesaSecurityUtil securityUtil, PaymentTransactionRepository repository, RestClient.Builder restClientBuilder) {
        this.properties = properties;
        this.tokenService = tokenService;
        this.securityUtil = securityUtil;
        this.repository = repository;
        this.restClient = restClientBuilder.build();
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

        PaymentTransaction tx = PaymentTransaction.builder()
                .referenceId(request.referenceId())
                .provider(PaymentProvider.MPESA)
                .type(TransactionType.STK_PUSH)
                .status(TransactionStatus.PENDING)
                .amount(request.amount())
                .currency("KES")
                .accountReference(phone)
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
                Map.entry("AccountReference", request.referenceId()),
                Map.entry("TransactionDesc", request.description() != null ? request.description() : "Payment")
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
    public PaymentResponse checkStatus(String referenceId) {
        PaymentTransaction tx = repository.findByReferenceId(referenceId)
                .orElseThrow(() -> new IllegalArgumentException("Transaction not found: " + referenceId));

        // If already finalized via webhook, return local ledger status immediately
        if (tx.getStatus() == TransactionStatus.COMPLETED || tx.getStatus() == TransactionStatus.FAILED) {
            return mapToResponse(tx, "NONE", "Retrieved finalized status from ledger");
        }

        // Otherwise, trigger an active Daraja Transaction Status Query if we have a receipt or checkout ID
        if (tx.getProviderReceiptNumber() != null) {
            var mpesa = properties.getMpesa();
            String securityCredential = securityUtil.generateSecurityCredential(
                    mpesa.getInitiatorPassword(), mpesa.getCertificatePath());

            Map<String, Object> payload = Map.ofEntries(
                    Map.entry("Initiator", mpesa.getInitiatorName()),
                    Map.entry("SecurityCredential", securityCredential),
                    Map.entry("CommandID", "TransactionStatusQuery"),
                    Map.entry("TransactionID", tx.getProviderReceiptNumber()),
                    Map.entry("OriginatorConversationID", tx.getReferenceId()),
                    Map.entry("PartyA", mpesa.getStkShortCode()),
                    Map.entry("IdentifierType", "4"), // 4 = Organization Shortcode
                    Map.entry("ResultURL", mpesa.getResultUrl()),
                    Map.entry("QueueTimeOutURL", mpesa.getQueueTimeoutUrl()),
                    Map.entry("Remarks", "StatusCheck"),
                    Map.entry("Occasion", "")
            );
            postToDaraja("/mpesa/transactionstatus/v1/query", payload);
        }
        return mapToResponse(tx, "NONE", "Transaction is currently " + tx.getStatus());
    }
    //Helper Methods
    private Map postToDaraja(String endpoint, Map<String, Object> payload) {
        String token = tokenService.getAccessToken();
        String url = properties.getMpesa().getBaseUrl() + endpoint;
        log.debug("Calling Daraja endpoint: {}", url);
        return restClient.post()
                .uri(url)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .body(payload)
                .retrieve()
                .body(Map.class);
    }

    //Converts 07XXXXXXXX, +2547XXXXXXXX, or 01XXXXXXXX into 2547XXXXXXXX / 2541XXXXXXXX.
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


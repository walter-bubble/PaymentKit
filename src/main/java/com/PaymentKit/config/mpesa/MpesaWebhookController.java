package com.PaymentKit.config.mpesa;

import com.PaymentKit.config.PaymentKitProperties;
import com.PaymentKit.config.core.C2bAccountValidator;
import com.PaymentKit.config.core.PaymentEvent;
import com.PaymentKit.config.persistence.*;
import lombok.extern.slf4j.Slf4j;
import org.springframework.util.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.util.Map;

@Slf4j
@RestController
@RequestMapping("/webhooks/mpesa")
@ConditionalOnProperty(prefix = "payment-kit.mpesa", name = "enabled", havingValue = "true")
public class MpesaWebhookController {

    private final PaymentTransactionRepository repository;
    private final ApplicationEventPublisher eventPublisher;
    private final ObjectMapper objectMapper;
    private final C2bAccountValidator c2bValidator;
    private final PaymentKitProperties properties;

    public MpesaWebhookController(
            PaymentTransactionRepository repository,
            ApplicationEventPublisher eventPublisher,
            ObjectMapper objectMapper,
            @Autowired(required = false) C2bAccountValidator c2bValidator, PaymentKitProperties properties) {
        this.repository = repository;
        this.eventPublisher = eventPublisher;
        this.objectMapper = objectMapper;
        // Default to accepting all C2B payments if the host app didn't define a custom validator
        this.c2bValidator = (c2bValidator != null) ? c2bValidator : (ref, amt, phone) -> true;
        this.properties = properties;
    }

    /**
     1. STK PUSH CALLBACK
     Safaricom posts here after the user enters their M-Pesa PIN or cancels the prompt.
     */
    @PostMapping("/stk-callback")
    @Transactional
    public ResponseEntity<Map<String, Object>> handleStkCallback(@RequestParam(required = false) String token, @RequestBody String rawBody) {
        if (!isAuthorizedWebhook(token)) { // <--- ADDED: Reject unauthorized webhook calls
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("ResultCode", 1, "ResultDesc", "Unauthorized webhook"));
        }
        try {
            JsonNode root = objectMapper.readTree(rawBody);
            JsonNode stkCallback = root.path("Body").path("stkCallback");

            String checkoutRequestId = stkCallback.path("CheckoutRequestID").asText();
            int resultCode = stkCallback.path("ResultCode").asInt();
            String resultDesc = stkCallback.path("ResultDesc").asText();

            repository.findByProviderCheckoutId(checkoutRequestId).ifPresent(tx -> {
                if (tx.getStatus() == TransactionStatus.COMPLETED && StringUtils.hasText(tx.getProviderReceiptNumber())) {
                    log.warn("Ignoring duplicate STK callback for already COMPLETED transaction {}", tx.getReferenceId());
                }

                tx.setRawPayload(rawBody);

                if (resultCode == 0) {
                    JsonNode items = stkCallback.path("CallbackMetadata").path("Item");
                    String receipt = extractCallbackItem(items, "MpesaReceiptNumber");
                    String paidAmountStr = extractCallbackItem(items, "Amount");
                    if (StringUtils.hasText(paidAmountStr)) {
                        tx.setAmount(new BigDecimal(paidAmountStr)); // <--- ADDED: Record actual callback paid amount
                    }
                    tx.setStatus(TransactionStatus.COMPLETED);
                    tx.setProviderReceiptNumber(receipt);
                } else if (tx.getStatus() != TransactionStatus.COMPLETED) { // <--- CHANGED: Never overwrite COMPLETED with FAILED
                    tx.setStatus(TransactionStatus.FAILED);
                    tx.setFailureReason(resultDesc);
                }

                repository.save(tx);
                publishEvent(tx);
            });
        } catch (Exception e) {
            log.error("Error processing M-Pesa STK callback", e);
        }

        // Always return ResultCode 0 to acknowledge receipt to Safaricom
        return ResponseEntity.ok(Map.of("ResultCode", 0, "ResultDesc", "Accepted"));
    }

    /**
     2. C2B VALIDATION ENDPOINT
      Safaricom calls this BEFORE completing a Paybill/Till payment.
     */
    @PostMapping("/c2b-validation")
    public ResponseEntity<Map<String, Object>> handleC2bValidation(@RequestParam(required = false) String token,@RequestBody JsonNode payload) {
        if (!isAuthorizedWebhook(token)) { // ADDED
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("ResultCode", "C2B00011", "ResultDesc", "Unauthorized"));
        }

        String billRef = payload.path("BillRefNumber").asText("");
        BigDecimal amount = new BigDecimal(payload.path("TransAmount").asText("0"));
        String msisdn = payload.path("MSISDN").asText("");

        boolean accepted = c2bValidator.isValidAccount(billRef, amount, msisdn);

        if (accepted) {
            return ResponseEntity.ok(Map.of("ResultCode", "0", "ResultDesc", "Accepted"));
        } else {
            log.warn("Rejected C2B payment for invalid account reference: {}", billRef);
            // C2B00012 is Safaricom's standard code for "Invalid Account Number"
            return ResponseEntity.ok(Map.of("ResultCode", "C2B00012", "ResultDesc", "Invalid Account Number"));
        }
    }

    /**
     3. C2B CONFIRMATION ENDPOINT
     Safaricom calls this AFTER money is received via Paybill/Till.
     */
    @PostMapping("/c2b-confirmation")
    @Transactional
    public ResponseEntity<Map<String, Object>> handleC2bConfirmation( @RequestParam(required = false) String token,@RequestBody String rawBody) {
        if (!isAuthorizedWebhook(token)) { // <--- ADDED
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("ResultCode", "1", "ResultDesc", "Unauthorized"));
        }
        try {
            JsonNode payload = objectMapper.readTree(rawBody);
            String transId = payload.path("TransID").asText(); // M-Pesa Receipt Number
            BigDecimal amount = new BigDecimal(payload.path("TransAmount").asText("0"));
            String billRef = payload.path("BillRefNumber").asText("");
            String msisdn = payload.path("MSISDN").asText("");

            // Idempotency: ignore if Safaricom retries the same TransID
            if (repository.findByProviderReceiptNumber(transId).isEmpty()) {
                PaymentTransaction tx = PaymentTransaction.builder()
                        .referenceId("C2B-" + transId)
                        .provider(PaymentProvider.MPESA)
                        .type(TransactionType.C2B)
                        .status(TransactionStatus.COMPLETED)
                        .amount(amount)
                        .currency("KES")
                        .accountReference(billRef.isBlank() ? msisdn : billRef)
                        .providerReceiptNumber(transId)
                        .rawPayload(rawBody)
                        .build();

                repository.save(tx);
                publishEvent(tx);
            }
        } catch (Exception e) {
            log.error("Error processing M-Pesa C2B confirmation", e);
        }

        return ResponseEntity.ok(Map.of("ResultCode", "0", "ResultDesc", "Success"));
    }

    /**
     4. B2C, REVERSAL & TRANSACTION STATUS RESULT CALLBACK
     Safaricom posts asynchronous results for payouts, reversals, and status queries here.
     */
    @PostMapping("/result")
    @Transactional
    public ResponseEntity<Map<String, Object>> handleAsyncResult(@RequestParam(required = false) String token,@RequestBody String rawBody) {
        if (!isAuthorizedWebhook(token)) { // <--- ADDED
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("ResultCode", 1, "ResultDesc", "Unauthorized"));
        }
        try {
            JsonNode result = objectMapper.readTree(rawBody).path("Result");
            String conversationId = result.path("ConversationID").asText();
            String originatorConversationId = result.path("OriginatorConversationID").asText();
            int resultCode = result.path("ResultCode").asInt();
            String resultDesc = result.path("ResultDesc").asText();
            String transactionId = result.path("TransactionID").asText();

            // Look up either by ConversationID or OriginatorConversationID (referenceId)
            var txOpt = repository.findByProviderCheckoutId(conversationId)
                    .or(() -> repository.findByReferenceId(originatorConversationId));

            txOpt.ifPresent(tx -> {
                if (tx.getStatus() == TransactionStatus.COMPLETED) {
                    log.warn("Ignoring late async result for already COMPLETED transaction {}", tx.getReferenceId());
                    return;
                }
                tx.setRawPayload(rawBody);
                if (resultCode == 0) {
                    tx.setStatus(TransactionStatus.COMPLETED);
                    if (!transactionId.isBlank()) {
                        tx.setProviderReceiptNumber(transactionId);
                    }
                } else {
                    tx.setStatus(TransactionStatus.FAILED);
                    tx.setFailureReason(resultDesc);
                }
                repository.save(tx);
                publishEvent(tx);
            });
        } catch (Exception e) {
            log.error("Error processing M-Pesa async result callback", e);
        }

        return ResponseEntity.ok(Map.of("ResultCode", 0, "ResultDesc", "Accepted"));
    }

    /**
     5. QUEUE TIMEOUT CALLBACK
     */
    @PostMapping("/timeout")
    public ResponseEntity<Map<String, Object>> handleQueueTimeout(@RequestBody String rawBody) {
        log.warn("M-Pesa Daraja Queue Timeout received: {}", rawBody);
        return ResponseEntity.ok(Map.of("ResultCode", 0, "ResultDesc", "Accepted"));
    }

    private boolean isAuthorizedWebhook(String providedToken) {
        String configuredSecret = properties.getMpesa().getWebhookSecret();
        if (!StringUtils.hasText(configuredSecret)) {
            return true;
        }
        if (!StringUtils.hasText(providedToken)) {
            return false;
        }
        return java.security.MessageDigest.isEqual(
                configuredSecret.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                providedToken.getBytes(java.nio.charset.StandardCharsets.UTF_8)
        );
    }

    //Helpers
    private String extractCallbackItem(JsonNode itemsArray, String targetName) {
        if (itemsArray.isArray()) {
            for (JsonNode item : itemsArray) {
                if (targetName.equals(item.path("Name").asText())) {
                    return item.path("Value").asText();
                }
            }
        }
        return null;
    }



    private void publishEvent(PaymentTransaction tx) {
        eventPublisher.publishEvent(new PaymentEvent(
                tx.getReferenceId(),
                tx.getProvider(),
                tx.getType(),
                tx.getStatus(),
                tx.getAmount(),
                tx.getCurrency(),
                tx.getAccountReference(),
                tx.getProviderReceiptNumber(),
                tx.getFailureReason()
        ));
    }
}
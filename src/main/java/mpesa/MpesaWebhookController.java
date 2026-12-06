package mpesa;

import core.C2bAccountValidator;
import core.PaymentEvent;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import persistence.*;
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

    public MpesaWebhookController(
            PaymentTransactionRepository repository,
            ApplicationEventPublisher eventPublisher,
            ObjectMapper objectMapper,
            @Autowired(required = false) C2bAccountValidator c2bValidator) {
        this.repository = repository;
        this.eventPublisher = eventPublisher;
        this.objectMapper = objectMapper;
        // Default to accepting all C2B payments if the host app didn't define a custom validator
        this.c2bValidator = (c2bValidator != null) ? c2bValidator : (ref, amt, phone) -> true;
    }

    /**
     1. STK PUSH CALLBACK
     Safaricom posts here after the user enters their M-Pesa PIN or cancels the prompt.
     */
    @PostMapping("/stk-callback")
    @Transactional
    public ResponseEntity<Map<String, Object>> handleStkCallback(@RequestBody String rawBody) {
        try {
            JsonNode root = objectMapper.readTree(rawBody);
            JsonNode stkCallback = root.path("Body").path("stkCallback");

            String checkoutRequestId = stkCallback.path("CheckoutRequestID").asText();
            int resultCode = stkCallback.path("ResultCode").asInt();
            String resultDesc = stkCallback.path("ResultDesc").asText();

            repository.findByProviderCheckoutId(checkoutRequestId).ifPresent(tx -> {
                tx.setRawPayload(rawBody);

                if (resultCode == 0) {
                    // Extract MpesaReceiptNumber from CallbackMetadata.Item array
                    String receipt = extractCallbackItem(stkCallback.path("CallbackMetadata").path("Item"), "MpesaReceiptNumber");
                    tx.setStatus(TransactionStatus.COMPLETED);
                    tx.setProviderReceiptNumber(receipt);
                } else {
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
    public ResponseEntity<Map<String, Object>> handleC2bValidation(@RequestBody JsonNode payload) {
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
    public ResponseEntity<Map<String, Object>> handleC2bConfirmation(@RequestBody String rawBody) {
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
    public ResponseEntity<Map<String, Object>> handleAsyncResult(@RequestBody String rawBody) {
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
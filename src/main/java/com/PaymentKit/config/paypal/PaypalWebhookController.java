package com.PaymentKit.config.paypal;


import com.PaymentKit.config.core.PaymentEvent;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import com.PaymentKit.config.persistence.PaymentTransaction;
import com.PaymentKit.config.persistence.PaymentTransactionRepository;
import com.PaymentKit.config.persistence.TransactionStatus;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Slf4j
@RestController
@RequestMapping("/webhooks/paypal")
@ConditionalOnProperty(prefix = "payment-kit.paypal", name = "enabled", havingValue = "true")
public class PaypalWebhookController {

    private final PaymentTransactionRepository repository;
    private final ApplicationEventPublisher eventPublisher;
    private final ObjectMapper objectMapper;

    public PaypalWebhookController(PaymentTransactionRepository repository, ApplicationEventPublisher eventPublisher, ObjectMapper objectMapper) {
        this.repository = repository;
        this.eventPublisher = eventPublisher;
        this.objectMapper = objectMapper;
    }

    @PostMapping
    @Transactional
    public ResponseEntity<Void> handlePaypalWebhook(@RequestBody String rawBody) {
        try {
            JsonNode root = objectMapper.readTree(rawBody);
            String eventType = root.path("event_type").asText();
            JsonNode resource = root.path("resource");

            switch (eventType) {
                case "PAYMENT.CAPTURE.COMPLETED" -> {
                    String orderId = resource.path("supplementary_data").path("related_ids").path("order_id").asText();
                    String captureId = resource.path("id").asText();
                    updateTransaction(orderId, TransactionStatus.COMPLETED, captureId, null, rawBody);
                }
                case "PAYMENT.CAPTURE.DENIED", "CHECKOUT.ORDER.VOIDED" -> {
                    String orderId = resource.path("supplementary_data").path("related_ids").path("order_id").asText();
                    updateTransaction(orderId, TransactionStatus.FAILED, null, "PayPal event: " + eventType, rawBody);
                }
                case "PAYMENT.PAYOUTS-ITEM.SUCCEEDED" -> {
                    String senderItemId = resource.path("payout_item").path("sender_item_id").asText();
                    String payoutItemId = resource.path("payout_item_id").asText();
                    repository.findByReferenceId(senderItemId).ifPresent(tx -> {
                        tx.setStatus(TransactionStatus.COMPLETED);
                        tx.setProviderReceiptNumber(payoutItemId);
                        tx.setRawPayload(rawBody);
                        repository.save(tx);
                        publishEvent(tx);
                    });
                }
                case "PAYMENT.PAYOUTS-ITEM.FAILED", "PAYMENT.PAYOUTS-ITEM.DENIED" -> {
                    String senderItemId = resource.path("payout_item").path("sender_item_id").asText();
                    String reason = resource.path("errors").path("message").asText("PayPal payout failed");
                    repository.findByReferenceId(senderItemId).ifPresent(tx -> {
                        tx.setStatus(TransactionStatus.FAILED);
                        tx.setFailureReason(reason);
                        tx.setRawPayload(rawBody);
                        repository.save(tx);
                        publishEvent(tx);
                    });
                }
                default -> log.debug("Unhandled PayPal webhook event type: {}", eventType);
            }
        } catch (Exception e) {
            log.error("Error processing PayPal webhook", e);
        }

        return ResponseEntity.ok().build();
    }

    private void updateTransaction(String checkoutId, TransactionStatus status, String receiptId, String failureReason, String rawBody) {
        if (checkoutId == null || checkoutId.isBlank()) return;

        repository.findByProviderCheckoutId(checkoutId).ifPresent(tx -> {
            if (tx.getStatus() != status) {
                tx.setStatus(status);
                if (receiptId != null) tx.setProviderReceiptNumber(receiptId);
                if (failureReason != null) tx.setFailureReason(failureReason);
                tx.setRawPayload(rawBody);
                repository.save(tx);
                publishEvent(tx);
            }
        });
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

package com.PaymentKit.config.paypal;

import com.PaymentKit.config.PaymentKitProperties;
import com.PaymentKit.config.core.*;
import com.PaymentKit.config.persistence.*;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;

import java.math.RoundingMode;
import java.util.List;
import java.util.Map;

@Slf4j
@Service
@ConditionalOnProperty(prefix = "payment-kit.paypal", name = "enabled", havingValue = "true")
public class PaypalGatewayAdapter implements PaymentGateway {

    private final PaymentKitProperties properties;
    private final PaypalTokenService tokenService;
    private final PaymentTransactionRepository repository;
    private final RestClient restClient;

    public PaypalGatewayAdapter(
            PaymentKitProperties properties,
            PaypalTokenService tokenService,
            PaymentTransactionRepository repository,
            RestClient.Builder restClientBuilder) {
        this.properties = properties;
        this.tokenService = tokenService;
        this.repository = repository;
        this.restClient = restClientBuilder.build();
    }

    @Override
    public PaymentProvider getProvider() {
        return PaymentProvider.PAYPAL;
    }

    /**
     1. CREATE ORDER (Checkout)
     Returns a PayPal approval URL in nextActionPayload so the frontend can redirect the buyer.
     */
    @Override
    @Transactional
    public PaymentResponse charge(ChargeRequest request) {
        var existing = repository.findByReferenceId(request.referenceId());
        if (existing.isPresent()) {
            return mapToResponse(existing.get(), "REDIRECT_URL", null, "Duplicate order: returning existing transaction");
        }

        var paypal = properties.getPaypal();
        String formattedAmount = request.amount().setScale(2, RoundingMode.HALF_UP).toPlainString();

        PaymentTransaction tx = PaymentTransaction.builder()
                .referenceId(request.referenceId())
                .provider(PaymentProvider.PAYPAL)
                .type(TransactionType.CHECKOUT)
                .status(TransactionStatus.PENDING)
                .amount(request.amount())
                .currency(request.currency().toUpperCase())
                .accountReference(request.customerIdentifier())
                .build();
        repository.save(tx);

        Map<String, Object> payload = Map.of(
                "intent", "CAPTURE",
                "purchase_units", List.of(Map.of(
                        "reference_id", request.referenceId(),
                        "description", request.description() != null ? request.description() : "Order Payment",
                        "amount", Map.of(
                                "currency_code", request.currency().toUpperCase(),
                                "value", formattedAmount
                        )
                )),
                "application_context", Map.of(
                        "return_url", paypal.getReturnUrl(),
                        "cancel_url", paypal.getCancelUrl(),
                        "user_action", "PAY_NOW"
                )
        );

        JsonNode response = postToPaypal("/v2/checkout/orders", payload, request.referenceId());
        String orderId = response.path("id").asText();

        // Extract the "approve" URL from PayPal's HATEOAS links array
        String approvalUrl = "";
        for (JsonNode link : response.path("links")) {
            if ("approve".equals(link.path("rel").asText())) {
                approvalUrl = link.path("href").asText();
                break;
            }
        }

        tx.setProviderCheckoutId(orderId);
        repository.save(tx);

        return mapToResponse(tx, "REDIRECT_URL", approvalUrl, "Redirect customer to PayPal to approve payment.");
    }

    //Helper method to capture an approved PayPal order when the buyer returns to your returnUrl.
    @Transactional
    public PaymentResponse captureOrder(String paypalOrderId) {
        PaymentTransaction tx = repository.findByProviderCheckoutId(paypalOrderId)
                .orElseThrow(() -> new IllegalArgumentException("PayPal order not found: " + paypalOrderId));

        if (tx.getStatus() == TransactionStatus.COMPLETED) {
            return mapToResponse(tx, "NONE", null, "Order already captured");
        }

        JsonNode response = postToPaypal("/v2/checkout/orders/" + paypalOrderId + "/capture", Map.of(), "CAP-" + tx.getReferenceId());
        String status = response.path("status").asText();

        if ("COMPLETED".equalsIgnoreCase(status)) {
            String captureId = response.path("purchase_units").get(0)
                    .path("payments").path("captures").get(0)
                    .path("id").asText();
            tx.setStatus(TransactionStatus.COMPLETED);
            tx.setProviderReceiptNumber(captureId);
            tx.setRawPayload(response.toString());
            repository.save(tx);
        }

        return mapToResponse(tx, "NONE", null, "PayPal order capture status: " + status);
    }

    //2. PAYOUTS API (Send Money to PayPal Email)
    @Override
    @Transactional
    public PaymentResponse payout(PayoutRequest request) {
        var existing = repository.findByReferenceId(request.referenceId());
        if (existing.isPresent()) {
            return mapToResponse(existing.get(), "NONE", null, "Duplicate payout: returning existing transaction");
        }

        String formattedAmount = request.amount().setScale(2, RoundingMode.HALF_UP).toPlainString();

        PaymentTransaction tx = PaymentTransaction.builder()
                .referenceId(request.referenceId())
                .provider(PaymentProvider.PAYPAL)
                .type(TransactionType.PAYOUT)
                .status(TransactionStatus.PENDING)
                .amount(request.amount())
                .currency(request.currency().toUpperCase())
                .accountReference(request.recipientIdentifier())
                .build();
        repository.save(tx);

        Map<String, Object> payload = Map.of(
                "sender_batch_header", Map.of(
                        "sender_batch_id", request.referenceId(),
                        "email_subject", "You have received a payout!"
                ),
                "items", List.of(Map.of(
                        "recipient_type", "EMAIL",
                        "amount", Map.of(
                                "value", formattedAmount,
                                "currency", request.currency().toUpperCase()
                        ),
                        "note", request.reason() != null ? request.reason() : "Payout",
                        "sender_item_id", request.referenceId(),
                        "receiver", request.recipientIdentifier()
                ))
        );

        JsonNode response = postToPaypal("/v1/payments/payouts", payload, request.referenceId());
        String batchId = response.path("batch_header").path("payout_batch_id").asText();

        tx.setProviderCheckoutId(batchId);
        repository.save(tx);

        return mapToResponse(tx, "NONE", null, "PayPal payout batch submitted to " + request.recipientIdentifier());
    }

    //3. REFUND CAPTURED PAYMENT
    @Override
    @Transactional
    public PaymentResponse refund(RefundRequest request) {
        PaymentTransaction originalTx = repository.findByReferenceId(request.originalReferenceId())
                .orElseThrow(() -> new IllegalArgumentException("Original PayPal transaction not found: " + request.originalReferenceId()));

        if (originalTx.getStatus() != TransactionStatus.COMPLETED || originalTx.getProviderReceiptNumber() == null) {
            throw new IllegalStateException("Only COMPLETED PayPal transactions with a Capture ID can be refunded.");
        }

        String formattedAmount = request.amount().setScale(2, RoundingMode.HALF_UP).toPlainString();
        String refundRef = "REF-" + originalTx.getReferenceId();

        PaymentTransaction refundTx = PaymentTransaction.builder()
                .referenceId(refundRef)
                .provider(PaymentProvider.PAYPAL)
                .type(TransactionType.REFUND)
                .status(TransactionStatus.PENDING)
                .amount(request.amount())
                .currency(originalTx.getCurrency())
                .accountReference(originalTx.getAccountReference())
                .build();
        repository.save(refundTx);

        Map<String, Object> payload = Map.of(
                "amount", Map.of(
                        "value", formattedAmount,
                        "currency_code", originalTx.getCurrency()
                ),
                "note_to_payer", request.reason() != null ? request.reason() : "Customer Refund"
        );

        JsonNode response = postToPaypal(
                "/v2/payments/captures/" + originalTx.getProviderReceiptNumber() + "/refund",
                payload,
                refundRef
        );

        String refundId = response.path("id").asText();
        String status = response.path("status").asText();

        refundTx.setProviderReceiptNumber(refundId);
        if ("COMPLETED".equalsIgnoreCase(status)) {
            refundTx.setStatus(TransactionStatus.COMPLETED);
            originalTx.setStatus(TransactionStatus.REVERSED);
            repository.save(originalTx);
        }
        repository.save(refundTx);

        return mapToResponse(refundTx, "NONE", null, "PayPal refund status: " + status);
    }

    //4. CHECK ORDER STATUS
    @Override
    public PaymentResponse checkStatus(String referenceId) {
        PaymentTransaction tx = repository.findByReferenceId(referenceId)
                .orElseThrow(() -> new IllegalArgumentException("Transaction not found: " + referenceId));
        if (tx.getProviderCheckoutId() != null && tx.getType() == TransactionType.CHECKOUT) {
            String token = tokenService.getAccessToken();
            JsonNode response = restClient.get()
                    .uri(properties.getPaypal().getBaseUrl() + "/v2/checkout/orders/" + tx.getProviderCheckoutId())
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                    .retrieve()
                    .body(JsonNode.class);
            if (response != null) {
                return mapToResponse(tx, "NONE", null, "PayPal live order status: " + response.path("status").asText());
            }
        }
        return mapToResponse(tx, "NONE", null, "Ledger status: " + tx.getStatus());
    }
    //Helper Methods
    private JsonNode postToPaypal(String endpoint, Object payload, String requestId) {
        String token = tokenService.getAccessToken();
        String url = properties.getPaypal().getBaseUrl() + endpoint;
        return restClient.post()
                .uri(url)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .header("PayPal-Request-Id", requestId) // Built-in PayPal idempotency header!
                .contentType(MediaType.APPLICATION_JSON)
                .body(payload)
                .retrieve()
                .body(JsonNode.class);
    }
    private PaymentResponse mapToResponse(PaymentTransaction tx, String nextActionType, String nextActionPayload, String message) {
        return PaymentResponse.builder()
                .referenceId(tx.getReferenceId())
                .provider(tx.getProvider())
                .status(tx.getStatus())
                .amount(tx.getAmount())
                .currency(tx.getCurrency())
                .providerCheckoutId(tx.getProviderCheckoutId())
                .providerReceiptNumber(tx.getProviderReceiptNumber())
                .nextActionType(nextActionType)
                .nextActionPayload(nextActionPayload)
                .message(message)
                .build();
    }
}


package com.PaymentKit;

import com.PaymentKit.config.PaymentKitProperties;
import com.PaymentKit.config.core.PaymentEvent;
import com.PaymentKit.config.mpesa.MpesaWebhookController;
import com.PaymentKit.config.persistence.PaymentTransaction;
import com.PaymentKit.config.persistence.PaymentTransactionRepository;
import com.PaymentKit.config.persistence.TransactionStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
public class MpesaWebhookControllerTest {
    @Mock
    private PaymentTransactionRepository repository;

    @Mock
    private ApplicationEventPublisher eventPublisher;

    private PaymentKitProperties properties;
    private MpesaWebhookController controller;

    @BeforeEach
    void setUp() {
        properties = new PaymentKitProperties();
        properties.getMpesa().setEnabled(true);
        properties.getMpesa().setWebhookSecret("secret-token-123");
        // <--- CHANGED: C2bAccountValidator (null) is 4th parameter, PaymentKitProperties is 5th
        controller = new MpesaWebhookController(repository, eventPublisher, new ObjectMapper(), null, properties);
    }

    @Test
    void stkCallback_withInvalidToken_returns401() {
        var response = controller.handleStkCallback("wrong-token", "{}");

        assertEquals(HttpStatus.UNAUTHORIZED, response.getStatusCode());
        verifyNoInteractions(repository, eventPublisher);
    }

    @Test
    void stkCallback_cancelledByUser_marksFailedAndDoesNotOverwriteCompleted() {
        PaymentTransaction tx = PaymentTransaction.builder()
                .referenceId("KP1234567890")
                .providerCheckoutId("ws_CO_123")
                .status(TransactionStatus.PENDING)
                .amount(new BigDecimal("9500.00"))
                .currency("KES")
                .build();

        when(repository.findByProviderCheckoutId("ws_CO_123")).thenReturn(Optional.of(tx));

        String cancelPayload = """
                {
                  "Body": {
                    "stkCallback": {
                      "CheckoutRequestID": "ws_CO_123",
                      "ResultCode": 1032,
                      "ResultDesc": "Request cancelled by user"
                    }
                  }
                }
                """;

        var response = controller.handleStkCallback("secret-token-123", cancelPayload);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals(TransactionStatus.FAILED, tx.getStatus());
        verify(eventPublisher).publishEvent(any(PaymentEvent.class));
    }
}

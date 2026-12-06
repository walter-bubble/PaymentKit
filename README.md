# PaymentKit — Unified M-Pesa (Daraja) & PayPal Spring Boot Starter

A plug-and-play **Spring Boot Starter** that unifies **Safaricom M-Pesa (Daraja API)** and **PayPal REST API** behind a single Java interface (`PaymentRouter`). Drop it into any Spring Boot monolith to accept customer payments, disburse payouts, process refunds/reversals, and track every transaction in a shared ledger table.

---

## Features

* **Unified Gateway API (`PaymentRouter`):** Call `charge()`, `payout()`, `refund()`, and `checkStatus()` using one normalized request/response contract across both providers.
* **Full M-Pesa Daraja Suite:**
  * **STK Push (Lipa Na M-Pesa Online):** Automatic phone normalization (`07...` / `+2547...` -> `2547...`) and Base64 password generation.
  * **C2B (Paybill / Till):** Built-in validation & confirmation webhook endpoints with an optional `C2bAccountValidator` hook to reject invalid account numbers (`C2B00012`).
  * **B2C Disbursements:** Bulk/business payouts with automatic RSA `.cer` `SecurityCredential` encryption via Bouncy Castle.
  * **Reversals & Transaction Status Queries:** Reverses completed M-Pesa receipts and queries transaction states asynchronously.
* **PayPal REST v2 Integration:**
  * **Orders & Capture:** Creates checkout orders and returns the buyer `approve` redirect URL.
  * **Payouts & Refunds:** Disburses payouts to PayPal emails and refunds captured payments.
  * **Webhook Listener:** Processes capture, void, and payout item events.
* **Built-in Infrastructure:**
  * **OAuth 2.0 Token Caching:** Automatically caches M-Pesa and PayPal Bearer tokens in memory for 50 minutes using Caffeine.
  * **Shared Transaction Ledger & Idempotency:** Includes a Flyway migration (`V1__create_payment_transactions_table.sql`) and JPA repository (`PaymentTransactionRepository`) to prevent duplicate charges/payouts.
  * **Spring Application Events:** Publishes `PaymentEvent` internally whenever a webhook updates a transaction so your monolith can fulfill orders cleanly with `@EventListener`.

---

## Installation

### Option 1: Local Maven Install
Clone this repository and install it into your local `~/.m2` repository:

```bash
git clone https://github.com
cd PaymentKit
mvn clean install
```

Then add the dependency to your Spring Boot monolith's `pom.xml`:

```xml
<dependency>
    <groupId>com.PaymentKit</groupId>
    <artifactId>PaymentKit</artifactId>
    <version>0.0.1-SNAPSHOT</version>
</dependency>
```

### Option 2: Via JitPack (From GitHub)
Add the JitPack repository and dependency to your monolith's `pom.xml`:

```xml
<repositories>
    <repository>
        <id>jitpack.io</id>
        <url>https://jitpack.io</url>
    </repository>
</repositories>

<dependency>
    <groupId>com.github.walter-bubble</groupId>
    <artifactId>PaymentKit</artifactId>
    <version>main-SNAPSHOT</version>
</dependency>
```

---

## Configuration (`application.yml`)

Enable one or both providers in your monolith's `application.yml`. If a provider is disabled (`enabled: false`), its beans will not be loaded.

```yaml
payment-kit:
  mpesa:
    enabled: true
    environment: sandbox # sandbox or production
    consumer-key: ${MPESA_CONSUMER_KEY}
    consumer-secret: ${MPESA_CONSUMER_SECRET}

    # STK Push (Lipa Na M-Pesa Online)
    stk-short-code: 174379
    stk-passkey: ${MPESA_STK_PASSKEY}
    stk-callback-url: https://your-domain.com

    # C2B (Paybill / Till)
    c2b-short-code: 600984
    c2b-validation-url: https://your-domain.com
    c2b-confirmation-url: https://your-domain.com

    # B2C, Reversals & Transaction Status
    b2c-short-code: 600984
    initiator-name: testapi
    initiator-password: ${MPESA_INITIATOR_PASSWORD}
    certificate-path: classpath:certs/SandboxCertificate.cer
    result-url: https://your-domain.com
    queue-timeout-url: https://your-domain.com

  paypal:
    enabled: true
    environment: sandbox # sandbox or live
    client-id: ${PAYPAL_CLIENT_ID}
    client-secret: ${PAYPAL_CLIENT_SECRET}
    webhook-id: ${PAYPAL_WEBHOOK_ID}
    return-url: https://your-domain.com
    cancel-url: https://your-domain.com
```

---

## Usage Examples

### 1. Initiating Payments, Payouts & Refunds
Inject `PaymentRouter` anywhere in your Spring Boot application:

```java
import core.*;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import persistence.PaymentProvider;

import java.math.BigDecimal;

@Service
@RequiredArgsConstructor
public class BillingService {

    private final PaymentRouter paymentRouter;

    // Trigger an M-Pesa STK Push
    public PaymentResponse payWithMpesa(String orderId, BigDecimal amount, String phone) {
        return paymentRouter.charge(new ChargeRequest(
                PaymentProvider.MPESA,
                orderId,
                amount,
                "KES",
                phone,
                "Payment for Order " + orderId
        ));
    }

    // Create a PayPal Checkout Order (returns approval redirect URL in nextActionPayload)
    public PaymentResponse payWithPaypal(String orderId, BigDecimal amountUsd, String email) {
        return paymentRouter.charge(new ChargeRequest(
                PaymentProvider.PAYPAL,
                orderId,
                amountUsd,
                "USD",
                email,
                "Payment for Order " + orderId
        ));
    }

    // Send a B2C Disbursement via M-Pesa
    public PaymentResponse sendMpesaPayout(String payoutId, BigDecimal amount, String recipientPhone) {
        return paymentRouter.payout(new PayoutRequest(
                PaymentProvider.MPESA,
                payoutId,
                amount,
                "KES",
                recipientPhone,
                "Vendor Settlement"
        ));
    }

    // Reverse/Refund a completed transaction
    public PaymentResponse refundPayment(PaymentProvider provider, String originalOrderId, BigDecimal amount) {
        return paymentRouter.refund(new RefundRequest(
                provider,
                originalOrderId,
                amount,
                "Customer requested refund"
        ));
    }
}
```

### 2. Listening for Asynchronous Payment Confirmations
Because M-Pesa callbacks and PayPal webhooks arrive asynchronously, listen for `PaymentEvent` in your monolith to update order states:

```java
import core.PaymentEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import persistence.TransactionStatus;

@Component
public class OrderPaymentListener {

    @EventListener
    public void handlePaymentEvent(PaymentEvent event) {
        if (event.status() == TransactionStatus.COMPLETED) {
            // Unlock service, mark invoice paid, or notify user
            System.out.printf("Payment %s via %s succeeded! Receipt: %s%n",
                    event.referenceId(),
                    event.provider(),
                    event.providerReceiptNumber());
        } else if (event.status() == TransactionStatus.FAILED) {
            System.out.printf("Payment %s failed: %s%n",
                    event.referenceId(),
                    event.failureReason());
        }
    }
}
```

### 3. Validating Incoming M-Pesa C2B Paybill/Till Account Numbers (Optional)
Implement `C2bAccountValidator` in your monolith to validate `BillRefNumber` before Safaricom completes a C2B payment. If omitted, all incoming C2B payments are accepted by default.

```java
import core.C2bAccountValidator;
import org.springframework.stereotype.Component;
import java.math.BigDecimal;

@Component
public class InvoiceC2bValidator implements C2bAccountValidator {

    @Override
    public boolean isValidAccount(String billRefNumber, BigDecimal amount, String msisdn) {
        // Check if invoice/account exists in your database
        return billRefNumber != null && billRefNumber.startsWith("INV-");
    }
}
```

---

## Exposed Webhook Endpoints

Ensure your reverse proxy / firewall / Spring Security config permits unauthenticated `POST` requests to these callback routes:

| Provider | Endpoint | Purpose |
| :--- | :--- | :--- |
| **M-Pesa** | `POST /webhooks/mpesa/stk-callback` | Receives STK Push PIN prompt outcomes |
| **M-Pesa** | `POST /webhooks/mpesa/c2b-validation` | Validates Paybill/Till `BillRefNumber` prior to settlement |
| **M-Pesa** | `POST /webhooks/mpesa/c2b-confirmation` | Confirms completed Paybill/Till payments |
| **M-Pesa** | `POST /webhooks/mpesa/result` | Receives async B2C, Reversal, and Transaction Status results |
| **M-Pesa** | `POST /webhooks/mpesa/timeout` | Receives Daraja queue timeout alerts |
| **PayPal** | `POST /webhooks/paypal` | Receives PayPal capture, void, and payout webhook events |

---

## Requirements

* **Java 21+**
* **Spring Boot 4.x** (with Spring Web, Spring Data JPA, Spring Cache, Validation, and Flyway)
* **PostgreSQL / MySQL / H2** (for `payment_transactions` ledger persistence)

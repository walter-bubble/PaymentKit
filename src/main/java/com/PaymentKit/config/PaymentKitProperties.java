package com.PaymentKit.config;

import jakarta.annotation.PostConstruct;
import lombok.Data;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.StringUtils;

@Data
@ConfigurationProperties(prefix="payment-kit")
public class PaymentKitProperties {

    private MpesaProperties mpesa = new MpesaProperties();
    private PaypalProperties paypal = new PaypalProperties();

    @PostConstruct
    public void validate() {
        if (mpesa.isEnabled()) {
            requireText(mpesa.getConsumerKey(), "payment-kit.mpesa.consumer-key");
            requireText(mpesa.getConsumerSecret(), "payment-kit.mpesa.consumer-secret");
            requireText(mpesa.getStkShortCode(), "payment-kit.mpesa.stk-short-code");
            requireText(mpesa.getStkPasskey(), "payment-kit.mpesa.stk-passkey");
            requireText(mpesa.getStkCallbackUrl(), "payment-kit.mpesa.stk-callback-url");
            requireText(mpesa.getWebhookSecret(), "payment-kit.mpesa.webhook-secret");
        }
        if (paypal.isEnabled()) {
            requireText(paypal.getClientId(), "payment-kit.paypal.client-id");
            requireText(paypal.getClientSecret(), "payment-kit.paypal.client-secret");
        }
    }

    private void requireText(String value, String propertyName) {
        if (!StringUtils.hasText(value)) {
            throw new IllegalStateException("Missing required property when gateway is enabled: " + propertyName);
        }
    }

    @Data
    public static class MpesaProperties{
        private boolean enabled=false;
        private String environment = "sandbox";
        private String consumerKey;
        private String consumerSecret;
        private String webhookSecret;

        //stk push
        private String stkShortCode;
        private String stkPasskey;
        private String stkCallbackUrl;

        //c2b till or pay bill
        private String c2bShortCode;
        private String c2bValidationUrl;
        private String c2bConfirmationUrl;

        //b2c reversal & transaction
        private String b2cShortCode;
        private String initiatorName;
        private String initiatorPassword;
        private String certificatePath;
        private String resultUrl;
        private String queueTimeoutUrl;

        public String getBaseUrl() {
            return "production".equalsIgnoreCase(environment)
                    ? "https://api." + "safaricom.co.ke"
                    : "https://sandbox." + "safaricom.co.ke";
        }
    }
    @Data
    public static class PaypalProperties{
        private boolean enabled=false;
        private String environment="sandbox";
        private String clientId;
        private String clientSecret;
        private String webhookId;
        private String returnUrl;
        private String cancelUrl;

        public String getBaseUrl() {
            return "live".equalsIgnoreCase(environment)
                    ? "https://api-m." + "paypal.com"
                    : "https://api-m.sandbox." + "paypal.com";
        }
    }
}
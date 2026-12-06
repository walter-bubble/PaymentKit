package config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
@Data
@ConfigurationProperties(prefix="payment-kit")
public class PaymentKitProperties {

    private MpesaProperties mpesa = new MpesaProperties();
    private PaypalProperties paypal = new PaypalProperties();

    @Data
    public static class MpesaProperties{
        private boolean enabled=false;
        private String environment = "sandbox";
        private String consumerKey;
        private String consumerSecret;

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

        public String getBaseUrl(){
            return "production".equalsIgnoreCase(environment)
                    ?"https://safaricom.co.ke"
                    :"https://safaricom.co.ke";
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

        public String getBaseUrl(){
            return "live".equalsIgnoreCase(environment)
                    ?"https://paypal.com"
                    :"https://paypal.com";
        }
    }
}

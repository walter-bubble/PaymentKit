package com.PaymentKit.config.mpesa;

import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.security.Security;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Base64;

@Component
public class MpesaSecurityUtil {
    private static final DateTimeFormatter TIMESTAMP_FORMATTER = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");
    private final ResourceLoader resourceLoader;

    static {
        // Register Bouncy Castle provider once when the class loads
        if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null) {
            Security.addProvider(new BouncyCastleProvider());
        }
    }

    public MpesaSecurityUtil(ResourceLoader resourceLoader) {
        this.resourceLoader = resourceLoader;
    }

    //Generates the current Daraja timestamp in yyyyMMddHHmmss format
    public String generateTimestamp() {
        return LocalDateTime.now().format(TIMESTAMP_FORMATTER);
    }

    //Generates the Base64 password required for Lipa Na M-Pesa Online (STK Push).
    //Formula: Base64(ShortCode + Passkey + Timestamp)
    public String generateStkPassword(String shortCode, String passkey, String timestamp) {
        String raw = shortCode + passkey + timestamp;
        return Base64.getEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    //Encrypts the initiator password using Safaricom's public .cer X.509 certificate
    //to produce the SecurityCredential required for B2C, Reversals, and Status queries.
    public String generateSecurityCredential(String initiatorPassword, String certificatePath) {
        try {
            Resource resource = resourceLoader.getResource(certificatePath);
            try (InputStream is = resource.getInputStream()) {
                CertificateFactory cf = CertificateFactory.getInstance("X.509", BouncyCastleProvider.PROVIDER_NAME);
                X509Certificate certificate = (X509Certificate) cf.generateCertificate(is);
                PublicKey publicKey = certificate.getPublicKey();

                // Safaricom Daraja strictly requires RSA/ECB/PKCS1Padding
                Cipher cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding", BouncyCastleProvider.PROVIDER_NAME);
                cipher.init(Cipher.ENCRYPT_MODE, publicKey);

                byte[] encryptedBytes = cipher.doFinal(initiatorPassword.getBytes(StandardCharsets.UTF_8));
                return Base64.getEncoder().encodeToString(encryptedBytes);
            }
        } catch (Exception e) {
            throw new IllegalStateException("Failed to encrypt M-Pesa SecurityCredential using certificate: " + certificatePath, e);
        }
    }
}

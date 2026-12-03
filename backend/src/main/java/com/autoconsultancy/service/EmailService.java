package com.autoconsultancy.service;

import com.autoconsultancy.exception.BadRequestException;
import tools.jackson.databind.ObjectMapper;
import jakarta.mail.internet.MimeMessage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.MailException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Sends transactional OTP emails.
 * <p>
 * Transport priority (all credentials read from environment variables):
 * <ol>
 *   <li>{@code MAIL_WEBHOOK_URL} — HTTPS webhook (e.g., Google Apps Script) for hosts blocking SMTP</li>
 *   <li>{@code BREVO_API_KEY} — Brevo HTTP API v3 over HTTPS (port 443)</li>
 *   <li>{@code RESEND_API_KEY} — Resend HTTP API over HTTPS (port 443)</li>
 *   <li>Gmail SMTP via {@link JavaMailSender} (default for local development)</li>
 * </ol>
 * The OTP is embedded in the email body but is NEVER logged.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class EmailService {

    private static final String OTP_SUBJECT = "Your Admin Login Verification Code";
    private static final String BREVO_API_URL = "https://api.brevo.com/v3/smtp/email";
    private static final String RESEND_API_URL = "https://api.resend.com/emails";

    private final JavaMailSender mailSender;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(6))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    @Value("${spring.mail.username}")
    private String senderEmail;

    @Value("${spring.mail.password:}")
    private String mailPassword;

    @Value("${mail.webhook.url:}")
    private String mailWebhookUrl;

    @Value("${mail.webhook.secret:}")
    private String mailWebhookSecret;

    @Value("${brevo.api.key:}")
    private String brevoApiKey;

    @Value("${resend.api.key:}")
    private String resendApiKey;

    @Value("${resend.from:Auto Consultancy <onboarding@resend.dev>}")
    private String resendFrom;

    @Value("${brevo.api.url:" + BREVO_API_URL + "}")
    private String brevoApiUrl = BREVO_API_URL;

    @Value("${resend.api.url:" + RESEND_API_URL + "}")
    private String resendApiUrl = RESEND_API_URL;

    /**
     * Sends an OTP verification email to the admin.
     *
     * @param toEmail recipient address
     * @param otp     the raw 6-digit OTP (sent in email body — never logged)
     * @throws BadRequestException if delivery configuration is missing or sending fails
     */
    public void sendOtpEmail(String toEmail, String otp) {
        String html = buildOtpEmailHtml(otp);

        if (isConfigured(mailWebhookUrl)) {
            sendViaWebhook(toEmail, html);
            return;
        }
        if (isConfigured(brevoApiKey)) {
            sendViaBrevo(toEmail, html);
            return;
        }
        if (isConfigured(resendApiKey)) {
            sendViaResend(toEmail, html);
            return;
        }
        sendViaSmtp(toEmail, html);
    }

    private void sendViaWebhook(String toEmail, String html) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("to", toEmail);
        payload.put("subject", OTP_SUBJECT);
        payload.put("html", html);
        if (isConfigured(mailWebhookSecret)) {
            payload.put("secret", mailWebhookSecret.trim());
        }
        postJson(mailWebhookUrl.trim(), Map.of(), payload, "Mail Webhook", toEmail, true);
    }

    private void sendViaBrevo(String toEmail, String html) {
        Map<String, Object> payload = Map.of(
                "sender", Map.of("name", "Auto Consultancy", "email", senderEmail),
                "to", List.of(Map.of("email", toEmail)),
                "subject", OTP_SUBJECT,
                "htmlContent", html
        );
        postJson(brevoApiUrl, Map.of("api-key", brevoApiKey.trim()), payload, "Brevo", toEmail, false);
    }

    private void sendViaResend(String toEmail, String html) {
        Map<String, Object> payload = Map.of(
                "from", resendFrom,
                "to", List.of(toEmail),
                "subject", OTP_SUBJECT,
                "html", html
        );
        postJson(resendApiUrl, Map.of("Authorization", "Bearer " + resendApiKey.trim()), payload, "Resend", toEmail, false);
    }

    private void postJson(
            String url,
            Map<String, String> headers,
            Map<String, Object> payload,
            String providerName,
            String toEmail,
            boolean rejectHtmlBody) {
        try {
            String json = objectMapper.writeValueAsString(payload);
            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(12))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json));
            headers.forEach(builder::header);

            HttpResponse<String> response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            String body = response.body() == null ? "" : response.body();
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                log.error("{} rejected OTP email to {} with HTTP {}: {}", providerName, maskEmail(toEmail), response.statusCode(), truncate(body, 200));
                throw new BadRequestException("Failed to send OTP email via " + providerName + " (HTTP " + response.statusCode() + ").");
            }
            if (rejectHtmlBody && body.stripLeading().startsWith("<")) {
                log.error("{} returned HTML instead of JSON for {} (check script deployment permissions)", providerName, maskEmail(toEmail));
                throw new BadRequestException("Mail Webhook returned HTML instead of JSON. Ensure Google Apps Script access is set to Anyone.");
            }
            log.info("OTP email accepted by {} for {}", providerName, maskEmail(toEmail));
        } catch (BadRequestException e) {
            throw e;
        } catch (Exception e) {
            log.error("{} error sending OTP to {}: {}", providerName, maskEmail(toEmail), e.getMessage());
            throw new BadRequestException("Failed to send OTP email via " + providerName + ". Please check configuration.");
        }
    }

    private void sendViaSmtp(String toEmail, String html) {
        if (!isConfigured(mailPassword) || "CONFIGURE_ME".equals(mailPassword)) {
            log.error("SMTP configuration missing: MAIL_PASSWORD is not configured for OTP delivery to {}", maskEmail(toEmail));
            throw new BadRequestException("OTP email could not be sent: MAIL_PASSWORD (Gmail App Password) is not configured.");
        }
        try {
            MimeMessage message = mailSender.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(message, true, "UTF-8");
            helper.setFrom(senderEmail);
            helper.setTo(toEmail);
            helper.setSubject(OTP_SUBJECT);
            helper.setText(html, true);
            mailSender.send(message);
            log.info("OTP email accepted by SMTP for {}", maskEmail(toEmail));
        } catch (MailException e) {
            log.error("SMTP error sending OTP to {}: {}", maskEmail(toEmail), e.getMessage());
            throw new BadRequestException("Failed to send OTP email. Please check your Gmail App Password configuration.");
        } catch (Exception e) {
            log.error("Unexpected error sending OTP to {}: {}", maskEmail(toEmail), e.getMessage());
            throw new BadRequestException("Failed to send OTP email. Please try again.");
        }
    }

    private static boolean isConfigured(String val) {
        return val != null && !val.isBlank();
    }

    private static String truncate(String s, int maxLen) {
        return s.length() <= maxLen ? s : s.substring(0, maxLen) + "...";
    }

    // ── Private helpers ───────────────────────────────────────────────────────

    private String buildOtpEmailHtml(String otp) {
        return """
                <!DOCTYPE html>
                <html lang="en">
                <head>
                  <meta charset="UTF-8"/>
                  <meta name="viewport" content="width=device-width, initial-scale=1.0"/>
                  <title>Admin Login Verification</title>
                </head>
                <body style="margin:0;padding:0;background:#f4f7fb;font-family:'Segoe UI',Arial,sans-serif;">
                  <table width="100%%" cellpadding="0" cellspacing="0" style="background:#f4f7fb;padding:40px 0;">
                    <tr><td align="center">
                      <table width="560" cellpadding="0" cellspacing="0" style="background:#ffffff;border-radius:12px;overflow:hidden;box-shadow:0 4px 20px rgba(0,0,0,0.08);">

                        <!-- Header -->
                        <tr>
                          <td style="background:#0F1B35;padding:32px 40px;text-align:center;">
                            <span style="color:#ffffff;font-size:20px;font-weight:700;">&#127949; Auto Consultancy</span>
                          </td>
                        </tr>

                        <!-- Body -->
                        <tr>
                          <td style="padding:40px 48px;">
                            <h2 style="color:#0F1B35;font-size:22px;margin:0 0 12px;">Admin Login Verification</h2>
                            <p style="color:#555;font-size:15px;line-height:1.6;margin:0 0 28px;">
                              We received a login request for your Admin account. Use the verification code below to complete sign-in.
                            </p>

                            <!-- OTP box -->
                            <div style="background:#EFF6FF;border:2px dashed #1E88E5;border-radius:12px;padding:28px;text-align:center;margin-bottom:28px;">
                              <p style="margin:0 0 8px;color:#666;font-size:13px;text-transform:uppercase;letter-spacing:1px;">Your Verification Code</p>
                              <div style="font-size:48px;font-weight:900;letter-spacing:12px;color:#0F1B35;font-family:monospace;">%s</div>
                              <p style="margin:12px 0 0;color:#888;font-size:13px;">&#9201; Expires in <strong>5 minutes</strong></p>
                            </div>

                            <!-- Warning -->
                            <div style="background:#FFF3CD;border-left:4px solid #FFC107;border-radius:6px;padding:14px 18px;margin-bottom:28px;">
                              <p style="margin:0;color:#856404;font-size:13px;line-height:1.5;">
                                <strong>&#9888; Security Notice:</strong> Never share this code with anyone. Auto Consultancy staff will never ask for your OTP.
                                If you did not attempt to log in, your account may be under attack &mdash; change your password immediately.
                              </p>
                            </div>

                            <p style="color:#888;font-size:12px;line-height:1.5;margin:0;">
                              This code is single-use and expires exactly 5 minutes from the time of this email.
                              If it has expired, go back and request a new code.
                            </p>
                          </td>
                        </tr>

                        <!-- Footer -->
                        <tr>
                          <td style="background:#f8fafc;padding:20px 48px;border-top:1px solid #e8ecf0;">
                            <p style="margin:0;color:#aaa;font-size:12px;text-align:center;">
                              Auto Consultancy Management System &bull; This is an automated message &bull; Do not reply
                            </p>
                          </td>
                        </tr>

                      </table>
                    </td></tr>
                  </table>
                </body>
                </html>
                """.formatted(otp);
    }

    /** Masks email for safe logging: "venkatamanojreddymallidi@gmail.com" → "v***i@gmail.com" */
    public static String maskEmail(String email) {
        if (email == null || !email.contains("@")) return "***";
        String[] parts = email.split("@");
        String local = parts[0];
        if (local.length() <= 2) return "***@" + parts[1];
        return local.charAt(0) + "***" + local.charAt(local.length() - 1) + "@" + parts[1];
    }
}

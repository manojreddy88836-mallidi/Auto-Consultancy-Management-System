package com.autoconsultancy;

import com.autoconsultancy.exception.BadRequestException;
import com.autoconsultancy.service.EmailService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Verifies all OTP email transports in EmailService (Webhook, Brevo, Resend, and SMTP fallback)
 * without requiring outbound internet access or real credentials.
 */
class EmailServiceTransportTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private HttpServer server;
    private JavaMailSender mailSender;
    private EmailService emailService;

    private final AtomicInteger statusToReturn = new AtomicInteger(200);
    private final AtomicReference<String> bodyToReturn = new AtomicReference<>("{\"ok\":true}");
    private final AtomicReference<String> capturedBody = new AtomicReference<>();
    private final AtomicReference<String> capturedHeader = new AtomicReference<>();

    @BeforeEach
    void setUp() throws Exception {
        mailSender = mock(JavaMailSender.class);
        when(mailSender.createMimeMessage()).thenAnswer(inv -> new MimeMessage((Session) null));
        emailService = new EmailService(mailSender);
        ReflectionTestUtils.setField(emailService, "senderEmail", "sender@example.com");
        ReflectionTestUtils.setField(emailService, "mailPassword", "test-smtp-pass");
        ReflectionTestUtils.setField(emailService, "resendFrom", "Auto Consultancy <onboarding@resend.dev>");

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/send", exchange -> {
            byte[] reqBytes = exchange.getRequestBody().readAllBytes();
            capturedBody.set(new String(reqBytes, StandardCharsets.UTF_8));
            String apiKey = exchange.getRequestHeaders().getFirst("api-key");
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            capturedHeader.set(apiKey != null ? apiKey : auth);

            byte[] respBytes = bodyToReturn.get().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(statusToReturn.get(), respBytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(respBytes);
            }
        });
        server.start();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    private String endpointUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/send";
    }

    @Test
    void usesWebhookWhenConfiguredAndSkipsSmtp() throws Exception {
        ReflectionTestUtils.setField(emailService, "mailWebhookUrl", endpointUrl());
        ReflectionTestUtils.setField(emailService, "mailWebhookSecret", "top-secret");

        emailService.sendOtpEmail("admin@example.com", "123456");

        verifyNoInteractions(mailSender);
        JsonNode json = mapper.readTree(capturedBody.get());
        assertEquals("admin@example.com", json.path("to").asText());
        assertEquals("top-secret", json.path("secret").asText());
        assertTrue(json.path("html").asText().contains("123456"));
    }

    @Test
    void rejectsHtmlLoginResponseFromMisconfiguredWebhook() {
        ReflectionTestUtils.setField(emailService, "mailWebhookUrl", endpointUrl());
        bodyToReturn.set("<!doctype html><html><title>Sign in</title></html>");

        BadRequestException ex = assertThrows(BadRequestException.class,
                () -> emailService.sendOtpEmail("admin@example.com", "654321"));
        assertTrue(ex.getMessage().contains("HTML"));
    }

    @Test
    void usesBrevoApiWhenConfigured() throws Exception {
        ReflectionTestUtils.setField(emailService, "brevoApiKey", "xkeysib-test-123");
        ReflectionTestUtils.setField(emailService, "brevoApiUrl", endpointUrl());
        statusToReturn.set(201);

        emailService.sendOtpEmail("admin@example.com", "246810");

        verifyNoInteractions(mailSender);
        assertEquals("xkeysib-test-123", capturedHeader.get());
        JsonNode json = mapper.readTree(capturedBody.get());
        assertEquals("sender@example.com", json.path("sender").path("email").asText());
        assertEquals("admin@example.com", json.path("to").get(0).path("email").asText());
        assertTrue(json.path("htmlContent").asText().contains("246810"));
    }

    @Test
    void usesResendApiWhenConfigured() throws Exception {
        ReflectionTestUtils.setField(emailService, "resendApiKey", "re_test_123");
        ReflectionTestUtils.setField(emailService, "resendApiUrl", endpointUrl());

        emailService.sendOtpEmail("admin@example.com", "135790");

        verifyNoInteractions(mailSender);
        assertEquals("Bearer re_test_123", capturedHeader.get());
        JsonNode json = mapper.readTree(capturedBody.get());
        assertEquals("admin@example.com", json.path("to").get(0).asText());
        assertTrue(json.path("html").asText().contains("135790"));
    }

    @Test
    void throwsOnHttpFailureStatus() {
        ReflectionTestUtils.setField(emailService, "brevoApiKey", "xkeysib-bad");
        ReflectionTestUtils.setField(emailService, "brevoApiUrl", endpointUrl());
        statusToReturn.set(401);
        bodyToReturn.set("{\"message\":\"unauthorized\"}");

        BadRequestException ex = assertThrows(BadRequestException.class,
                () -> emailService.sendOtpEmail("admin@example.com", "999999"));
        assertTrue(ex.getMessage().contains("HTTP 401"));
    }

    @Test
    void fallsBackToSmtpWhenNoHttpsProviderConfigured() {
        emailService.sendOtpEmail("admin@example.com", "112233");

        verify(mailSender, times(1)).send(any(MimeMessage.class));
    }
}

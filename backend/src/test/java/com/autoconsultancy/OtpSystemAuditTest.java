package com.autoconsultancy;

import com.autoconsultancy.entity.AdminOtp;
import com.autoconsultancy.entity.Role;
import com.autoconsultancy.entity.User;
import com.autoconsultancy.repository.AdminOtpRepository;
import com.autoconsultancy.repository.UserRepository;
import com.autoconsultancy.security.JwtUtil;
import com.autoconsultancy.service.SequenceGeneratorService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.*;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.IndexInfo;
import org.springframework.http.MediaType;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * Isolated end-to-end audit suite for the existing Admin Gmail OTP system.
 * Uses dedicated test DB (shop_management_qa_audit), dedicated test admin account,
 * and mocked JavaMailSender transport (verifying MimeMessage generation without sending real mail).
 */
@SpringBootTest
@TestPropertySource(properties = {
        "spring.mongodb.uri=mongodb://localhost:27017/shop_management_qa_audit",
        "spring.data.mongodb.uri=mongodb://localhost:27017/shop_management_qa_audit",
        "admin.emails=otp_audit_admin@example.com",
        "SEED_ADMIN_PASSWORD=OtpAuditPassword@123",
        "JWT_SECRET=OtpAuditJwtSecretKeyForTestingWithSufficient64BytesLength1234567890!",
        "spring.mail.username=sender_audit@gmail.com",
        "spring.mail.password=test-mocked-app-password"
})
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class OtpSystemAuditTest {

    private static final String TEST_ADMIN_EMAIL = "otp_audit_admin@example.com";
    private static final String TEST_ADMIN_PASS  = "OtpAuditPassword@123";
    private static final Pattern OTP_REGEX = Pattern.compile(">(\\d{6})<");

    @Autowired private WebApplicationContext wac;
    @Autowired private AdminOtpRepository otpRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private MongoTemplate mongoTemplate;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private SequenceGeneratorService sequenceGenerator;
    @Autowired private JwtUtil jwtUtil;

    @MockitoBean
    private JavaMailSender mailSender;

    private MockMvc mockMvc;
    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(wac)
                .apply(springSecurity())
                .build();
        when(mailSender.createMimeMessage()).thenAnswer(inv -> new MimeMessage((Session) null));

        // Ensure dedicated test admin exists and is active
        User admin = userRepository.findByEmail(TEST_ADMIN_EMAIL).orElseGet(() -> {
            long id = sequenceGenerator.generateSequence("users");
            return userRepository.save(User.builder()
                    .id(id)
                    .email(TEST_ADMIN_EMAIL)
                    .password(passwordEncoder.encode(TEST_ADMIN_PASS))
                    .firstName("OtpAudit")
                    .lastName("Admin")
                    .role(Role.ADMIN)
                    .active(true)
                    .build());
        });
        if (!admin.isActive() || !passwordEncoder.matches(TEST_ADMIN_PASS, admin.getPassword())) {
            admin.setActive(true);
            admin.setPassword(passwordEncoder.encode(TEST_ADMIN_PASS));
            userRepository.save(admin);
        }
        otpRepository.deleteByAdminEmail(TEST_ADMIN_EMAIL);
    }

    private String initiateAndCaptureOtp(String ip, String[] outToken) throws Exception {
        reset(mailSender);
        when(mailSender.createMimeMessage()).thenAnswer(inv -> new MimeMessage((Session) null));

        String body = mapper.writeValueAsString(Map.of("email", TEST_ADMIN_EMAIL, "password", TEST_ADMIN_PASS));
        MvcResult res = mockMvc.perform(post("/api/auth/admin/login")
                        .header("X-Forwarded-For", ip)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.otpToken").isNotEmpty())
                .andExpect(jsonPath("$.data.expiresIn").value(300))
                .andExpect(jsonPath("$.data.sentTo").value("o***n@example.com"))
                .andReturn();

        JsonNode json = mapper.readTree(res.getResponse().getContentAsString());
        outToken[0] = json.path("data").path("otpToken").asText();
        // Ensure raw OTP is NOT leaked in HTTP response
        String rawResponse = res.getResponse().getContentAsString();

        ArgumentCaptor<MimeMessage> msgCap = ArgumentCaptor.forClass(MimeMessage.class);
        verify(mailSender, timeout(5000).times(1)).send(msgCap.capture());
        MimeMessage sent = msgCap.getValue();
        assertEquals("Your Admin Login Verification Code", sent.getSubject());
        assertEquals(TEST_ADMIN_EMAIL, sent.getAllRecipients()[0].toString());
        assertEquals("sender_audit@gmail.com", sent.getFrom()[0].toString());

        String html = extractHtml(sent);
        Matcher m = OTP_REGEX.matcher(html);
        assertTrue(m.find(), "6-digit OTP must be embedded in email HTML");
        String otp = m.group(1);
        assertFalse(rawResponse.contains(otp), "Raw OTP must never appear in HTTP challenge response");
        return otp;
    }

    private String extractHtml(MimeMessage msg) throws Exception {
        msg.saveChanges();
        return extractFromContent(msg.getContent());
    }

    private String extractFromContent(Object content) throws Exception {
        if (content instanceof String s) {
            return s;
        }
        if (content instanceof jakarta.mail.Multipart mp) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < mp.getCount(); i++) {
                sb.append(extractFromContent(mp.getBodyPart(i).getContent()));
            }
            return sb.toString();
        }
        return String.valueOf(content);
    }

    @Test
    @Order(1)
    void testGenerationStorageAndMongoIndexes() throws Exception {
        // Trigger async index check if not yet run
        Thread.sleep(300);
        List<IndexInfo> indexes = mongoTemplate.indexOps("admin_otps").getIndexInfo();
        assertTrue(indexes.stream().anyMatch(i -> i.getIndexFields().stream().anyMatch(f -> f.getKey().equals("otpToken"))),
                "admin_otps must have otpToken index");
        assertTrue(indexes.stream().anyMatch(i -> i.getIndexFields().stream().anyMatch(f -> f.getKey().equals("expiresAt")) && i.getExpireAfter().isPresent()),
                "admin_otps must have TTL index on expiresAt");

        String[] tok = new String[1];
        String otp = initiateAndCaptureOtp("10.10.1.1", tok);

        AdminOtp stored = otpRepository.findByOtpToken(tok[0]).orElseThrow();
        assertNotEquals(otp, stored.getHashedOtp());
        assertTrue(stored.getHashedOtp().startsWith("$2"), "OTP must be BCrypt-hashed");
        assertTrue(passwordEncoder.matches(otp, stored.getHashedOtp()));
        assertEquals(0, stored.getFailedAttempts());
        assertFalse(stored.isLocked());
        assertTrue(ChronoUnit.SECONDS.between(stored.getGeneratedAt(), stored.getExpiresAt()) == 300);
    }

    @Test
    @Order(2)
    void testStandardLoginBlocksAdminOtpBypass() throws Exception {
        String body = mapper.writeValueAsString(Map.of("email", TEST_ADMIN_EMAIL, "password", TEST_ADMIN_PASS));
        mockMvc.perform(post("/api/auth/login")
                        .header("X-Forwarded-For", "10.10.1.2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("two-factor authentication")));
    }

    @Test
    @Order(3)
    void testDuplicateOtpCooldownPrevention() throws Exception {
        String[] tok = new String[1];
        initiateAndCaptureOtp("10.10.1.3", tok);

        String body = mapper.writeValueAsString(Map.of("email", TEST_ADMIN_EMAIL, "password", TEST_ADMIN_PASS));
        mockMvc.perform(post("/api/auth/admin/login")
                        .header("X-Forwarded-For", "10.10.1.3")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("Please wait")));
    }

    @Test
    @Order(4)
    void testIncorrectOtpHandlingLockoutAndResendAfterLockBlocked() throws Exception {
        String[] tok = new String[1];
        String realOtp = initiateAndCaptureOtp("10.10.1.4", tok);
        String wrongOtp = realOtp.equals("000000") ? "111111" : "000000";

        // 4 incorrect attempts -> 401 with remaining count
        for (int attempt = 1; attempt <= 4; attempt++) {
            String ip = "10.10.2." + attempt;
            String vBody = mapper.writeValueAsString(Map.of("otpToken", tok[0], "otp", wrongOtp));
            mockMvc.perform(post("/api/auth/admin/verify-otp")
                            .header("X-Forwarded-For", ip)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(vBody))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.message").value("Incorrect verification code. " + (5 - attempt) + " attempt(s) remaining."));
        }

        // 5th incorrect attempt -> locks challenge
        mockMvc.perform(post("/api/auth/admin/verify-otp")
                        .header("X-Forwarded-For", "10.10.2.5")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of("otpToken", tok[0], "otp", wrongOtp))))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("Too many incorrect attempts")));

        AdminOtp lockedRec = otpRepository.findByOtpToken(tok[0]).orElseThrow();
        assertTrue(lockedRec.isLocked());
        assertEquals(5, lockedRec.getFailedAttempts());

        // Real OTP must now be rejected after lockout
        mockMvc.perform(post("/api/auth/admin/verify-otp")
                        .header("X-Forwarded-For", "10.10.2.6")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of("otpToken", tok[0], "otp", realOtp))))
                .andExpect(status().isUnauthorized());

        // Backdate generatedAt past 60s cooldown and ensure resend on locked session is still blocked!
        lockedRec.setGeneratedAt(Instant.now().minusSeconds(65));
        otpRepository.save(lockedRec);

        mockMvc.perform(post("/api/auth/admin/resend-otp")
                        .header("X-Forwarded-For", "10.10.2.7")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of("otpToken", tok[0], "adminEmail", TEST_ADMIN_EMAIL))))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @Order(5)
    void testOtpExpiration() throws Exception {
        String[] tok = new String[1];
        String realOtp = initiateAndCaptureOtp("10.10.1.5", tok);

        AdminOtp rec = otpRepository.findByOtpToken(tok[0]).orElseThrow();
        rec.setExpiresAt(Instant.now().minusSeconds(5));
        otpRepository.save(rec);

        mockMvc.perform(post("/api/auth/admin/verify-otp")
                        .header("X-Forwarded-For", "10.10.1.5")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of("otpToken", tok[0], "otp", realOtp))))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("expired")));

        assertTrue(otpRepository.findByOtpToken(tok[0]).isEmpty(), "Expired OTP must be deleted on verification attempt");
    }

    @Test
    @Order(6)
    void testResendCooldownAndInvalidationOfOldOtp() throws Exception {
        String[] tok = new String[1];
        String oldOtp = initiateAndCaptureOtp("10.10.1.6", tok);

        // Resend within 60s -> 400
        mockMvc.perform(post("/api/auth/admin/resend-otp")
                        .header("X-Forwarded-For", "10.10.1.6")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of("otpToken", tok[0], "adminEmail", TEST_ADMIN_EMAIL))))
                .andExpect(status().isBadRequest());

        // Simulate 61s elapsed -> resend succeeds, rotates token & invalidates old OTP
        AdminOtp rec = otpRepository.findByOtpToken(tok[0]).orElseThrow();
        rec.setGeneratedAt(Instant.now().minusSeconds(61));
        otpRepository.save(rec);

        reset(mailSender);
        when(mailSender.createMimeMessage()).thenAnswer(inv -> new MimeMessage((Session) null));

        MvcResult resendRes = mockMvc.perform(post("/api/auth/admin/resend-otp")
                        .header("X-Forwarded-For", "10.10.1.7")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of("otpToken", tok[0], "adminEmail", TEST_ADMIN_EMAIL))))
                .andExpect(status().isOk())
                .andReturn();

        String newToken = mapper.readTree(resendRes.getResponse().getContentAsString()).path("data").path("otpToken").asText();
        assertNotEquals(tok[0], newToken);
        assertTrue(otpRepository.findByOtpToken(tok[0]).isEmpty(), "Old otpToken must be invalidated");

        ArgumentCaptor<MimeMessage> cap = ArgumentCaptor.forClass(MimeMessage.class);
        verify(mailSender, timeout(5000).times(1)).send(cap.capture());
        Matcher m = OTP_REGEX.matcher(extractHtml(cap.getValue()));
        assertTrue(m.find());
        String newOtp = m.group(1);

        // Old token fails
        mockMvc.perform(post("/api/auth/admin/verify-otp")
                        .header("X-Forwarded-For", "10.10.1.8")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of("otpToken", tok[0], "otp", oldOtp))))
                .andExpect(status().isUnauthorized());

        // New token + new OTP succeeds & issues ADMIN JWT
        MvcResult okRes = mockMvc.perform(post("/api/auth/admin/verify-otp")
                        .header("X-Forwarded-For", "10.10.1.9")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of("otpToken", newToken, "otp", newOtp))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.role").value("ADMIN"))
                .andExpect(jsonPath("$.data.token").isNotEmpty())
                .andReturn();

        String jwt = mapper.readTree(okRes.getResponse().getContentAsString()).path("data").path("token").asText();
        assertEquals("ADMIN", jwtUtil.extractClaim(jwt, claims -> claims.get("role", String.class)));
        assertEquals(TEST_ADMIN_EMAIL, jwtUtil.extractUsername(jwt));

        // Role preservation: ADMIN can access /api/admin/dashboard, denied on /api/worker/dashboard
        mockMvc.perform(get("/api/admin/dashboard").header("Authorization", "Bearer " + jwt))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/worker/dashboard").header("Authorization", "Bearer " + jwt))
                .andExpect(status().isForbidden());

        // OTP reuse fails
        mockMvc.perform(post("/api/auth/admin/verify-otp")
                        .header("X-Forwarded-For", "10.10.1.10")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of("otpToken", newToken, "otp", newOtp))))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @Order(7)
    void testConcurrentOtpReplayPrevention() throws Exception {
        String[] tok = new String[1];
        String realOtp = initiateAndCaptureOtp("10.10.1.11", tok);
        String vBody = mapper.writeValueAsString(Map.of("otpToken", tok[0], "otp", realOtp));

        int threads = 5;
        ExecutorService ex = Executors.newFixedThreadPool(threads);
        CountDownLatch gate = new CountDownLatch(1);
        List<Future<Integer>> futures = new ArrayList<>();

        for (int i = 0; i < threads; i++) {
            final int idx = i;
            futures.add(ex.submit(() -> {
                gate.await();
                return mockMvc.perform(post("/api/auth/admin/verify-otp")
                                .header("X-Forwarded-For", "10.20.1." + idx)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(vBody))
                        .andReturn().getResponse().getStatus();
            }));
        }
        gate.countDown();
        ex.shutdown();
        assertTrue(ex.awaitTermination(15, TimeUnit.SECONDS));

        int okCount = 0;
        int unauthCount = 0;
        for (Future<Integer> f : futures) {
            int st = f.get();
            if (st == 200) okCount++;
            else if (st == 401) unauthCount++;
        }
        assertEquals(1, okCount, "Exactly ONE concurrent verify request may succeed");
        assertEquals(threads - 1, unauthCount, "All replay requests must fail with 401");
    }

    @Test
    @Order(8)
    void testRateLimitingAndMalformedErrors() throws Exception {
        // Malformed OTP format -> 400
        mockMvc.perform(post("/api/auth/admin/verify-otp")
                        .header("X-Forwarded-For", "10.30.1.1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"otpToken\":\"some-tok\",\"otp\":\"abc\"}"))
                .andExpect(status().isBadRequest());

        // Non-admin user on /admin/login -> 401
        mockMvc.perform(post("/api/auth/admin/login")
                        .header("X-Forwarded-For", "10.30.1.2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"worker1@autoconsultancy.com\",\"password\":\"Worker@123\"}"))
                .andExpect(status().isUnauthorized());

        // 5 attempts pass/fail from same IP, 6th triggers 429 Too Many Requests
        String rateIp = "10.99.99.99";
        for (int i = 0; i < 5; i++) {
            mockMvc.perform(post("/api/auth/admin/login")
                            .header("X-Forwarded-For", rateIp)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"email\":\"bad@example.com\",\"password\":\"bad\"}"))
                    .andExpect(status().isUnauthorized());
        }
        mockMvc.perform(post("/api/auth/admin/login")
                        .header("X-Forwarded-For", rateIp)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"bad@example.com\",\"password\":\"bad\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "60"));
    }

    @Test
    @Order(9)
    void testSmtpFailureDoesNotReturnSuccessOrOrphanOtp() throws Exception {
        reset(mailSender);
        when(mailSender.createMimeMessage()).thenAnswer(inv -> new MimeMessage((Session) null));
        doThrow(new org.springframework.mail.MailSendException("535-5.7.8 Username and Password not accepted"))
                .when(mailSender).send(any(MimeMessage.class));

        String body = mapper.writeValueAsString(Map.of("email", TEST_ADMIN_EMAIL, "password", TEST_ADMIN_PASS));
        mockMvc.perform(post("/api/auth/admin/login")
                        .header("X-Forwarded-For", "10.40.1.1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("Failed to send OTP email")));

        assertTrue(otpRepository.findFirstByAdminEmailOrderByGeneratedAtDesc(TEST_ADMIN_EMAIL).isEmpty(),
                "Failed SMTP send must clean up OTP record instead of leaving unusable challenge or cooldown");
    }
}

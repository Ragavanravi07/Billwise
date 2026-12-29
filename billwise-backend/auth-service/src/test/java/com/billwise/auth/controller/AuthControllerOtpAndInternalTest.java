package com.billwise.auth.controller;

import com.billwise.auth.dto.AuthDtos.AuthResponse;
import com.billwise.auth.dto.AuthDtos.ForgotPasswordRequest;
import com.billwise.auth.dto.AuthDtos.ForgotPasswordResponse;
import com.billwise.auth.dto.AuthDtos.RegisterRequest;
import com.billwise.auth.dto.AuthDtos.SendOtpRequest;
import com.billwise.auth.dto.AuthDtos.SendOtpResponse;
import com.billwise.auth.entity.EmailOtpVerification;
import com.billwise.auth.entity.Merchant;
import com.billwise.auth.entity.User;
import com.billwise.auth.repository.EmailOtpVerificationRepository;
import com.billwise.auth.repository.MerchantRepository;
import com.billwise.auth.repository.PasswordResetRequestRepository;
import com.billwise.auth.repository.UserRepository;
import com.billwise.auth.service.EmailService;
import com.billwise.auth.service.GoogleTokenVerifierService;
import com.billwise.common.entity.MerchantStatus;
import com.billwise.common.entity.Role;
import com.billwise.common.exception.BadRequestException;
import com.billwise.common.exception.UnauthorizedException;
import com.billwise.common.security.JwtUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class AuthControllerOtpAndInternalTest {

    @Mock
    private AuthenticationManager authenticationManager;
    @Mock
    private UserRepository userRepository;
    @Mock
    private MerchantRepository merchantRepository;
    @Mock
    private EmailOtpVerificationRepository emailOtpVerificationRepository;
    @Mock
    private PasswordResetRequestRepository passwordResetRequestRepository;
    @Mock
    private EmailService emailService;
    @Mock
    private GoogleTokenVerifierService googleTokenVerifierService;
    @Mock
    private JwtUtils jwtUtils;

    private PasswordEncoder passwordEncoder;
    private AuthController controller;

    @BeforeEach
    void setup() {
        passwordEncoder = new BCryptPasswordEncoder();
        controller = new AuthController(
                authenticationManager,
                userRepository,
                merchantRepository,
                passwordEncoder,
                jwtUtils,
                emailOtpVerificationRepository,
                passwordResetRequestRepository,
                emailService,
                googleTokenVerifierService
        );
        ReflectionTestUtils.setField(controller, "devMode", false);
        ReflectionTestUtils.setField(controller, "internalSecret", "super-secret-key");
    }

    @Test
    void registerRejectsUnverifiedEmailWithoutOtp() {
        RegisterRequest req = new RegisterRequest();
        req.setUsername("priya_acc");
        req.setEmail("priya@example.com");
        req.setPassword("secret123");
        req.setAdminUsername("admin");
        req.setRole(Role.ACCOUNTANT);

        when(userRepository.existsByUsername("priya_acc")).thenReturn(false);
        when(userRepository.existsByEmail("priya@example.com")).thenReturn(false);
        when(userRepository.findByEmailIgnoreCase("priya@example.com")).thenReturn(Optional.empty());
        when(emailOtpVerificationRepository.findTopByEmailIgnoreCaseAndPurposeOrderByCreatedAtDesc(
                "priya@example.com", "ACCOUNTANT_SIGNUP_VERIFICATION"
        )).thenReturn(Optional.empty());
        when(emailOtpVerificationRepository.findTopByEmailIgnoreCaseOrderByCreatedAtDesc("priya@example.com"))
                .thenReturn(Optional.empty());

        BadRequestException ex = assertThrows(BadRequestException.class, () -> controller.register(req));
        assertTrue(ex.getMessage().toLowerCase().contains("email verification"));
        verify(userRepository, never()).save(any());
    }

    @Test
    void registerSucceedsAndMarksEmailVerifiedWhenOtpMatches() {
        RegisterRequest req = new RegisterRequest();
        req.setUsername("priya_acc");
        req.setEmail("priya@example.com");
        req.setPassword("secret123");
        req.setAdminUsername("admin");
        req.setEmailOtp("654321");
        req.setRole(Role.ACCOUNTANT);

        EmailOtpVerification otpRecord = new EmailOtpVerification(
                "priya@example.com",
                passwordEncoder.encode("654321"),
                "ACCOUNTANT_SIGNUP_VERIFICATION",
                Instant.now().plus(Duration.ofMinutes(10))
        );

        Merchant merchant = new Merchant();
        merchant.setId("merch-1");
        merchant.setAdminUsername("admin");
        merchant.setTradeName("Apex Trade");
        merchant.setStatus(MerchantStatus.VERIFIED);

        when(userRepository.existsByUsername("priya_acc")).thenReturn(false);
        when(userRepository.existsByEmail("priya@example.com")).thenReturn(false);
        when(userRepository.findByEmailIgnoreCase("priya@example.com")).thenReturn(Optional.empty());
        when(emailOtpVerificationRepository.findTopByEmailIgnoreCaseAndPurposeOrderByCreatedAtDesc(
                "priya@example.com", "ACCOUNTANT_SIGNUP_VERIFICATION"
        )).thenReturn(Optional.of(otpRecord));
        when(merchantRepository.findAll()).thenReturn(List.of(merchant));
        when(userRepository.save(any(User.class))).thenAnswer(inv -> inv.getArgument(0));
        when(jwtUtils.generateToken("priya_acc", "ACCOUNTANT", "merch-1")).thenReturn("jwt-token");

        ResponseEntity<AuthResponse> resp = controller.register(req);
        assertEquals(HttpStatus.CREATED, resp.getStatusCode());
        assertNotNull(resp.getBody());
        assertEquals("priya@example.com", resp.getBody().getEmail());
        assertTrue(otpRecord.isVerified());
        verify(emailOtpVerificationRepository).deleteByEmailIgnoreCaseAndPurpose(
                "priya@example.com", "ACCOUNTANT_SIGNUP_VERIFICATION"
        );
    }

    @Test
    void internalRecipientsEndpointRejectsInvalidSecretAndReturnsVerifiedMerchants() {
        assertThrows(UnauthorizedException.class, () -> controller.getGstReminderRecipients("wrong-secret"));

        Merchant merchant = new Merchant();
        merchant.setId("merch-1");
        merchant.setTradeName("Sri Traders");
        merchant.setContactEmail("contact@sritraders.in");
        merchant.setAdminUsername("owner");
        merchant.setStatus(MerchantStatus.VERIFIED);

        User admin = new User();
        admin.setUsername("owner");
        admin.setEmail("owner@sritraders.in");
        admin.setRole(Role.ADMIN);
        admin.setMerchantId("merch-1");
        admin.setEnabled(true);

        when(merchantRepository.findAll()).thenReturn(List.of(merchant));
        when(userRepository.findAll()).thenReturn(List.of(admin));

        ResponseEntity<List<Map<String, Object>>> resp = controller.getGstReminderRecipients("super-secret-key");
        assertEquals(HttpStatus.OK, resp.getStatusCode());
        assertNotNull(resp.getBody());
        assertEquals(1, resp.getBody().size());
        assertEquals("owner@sritraders.in", resp.getBody().get(0).get("email"));
    }

    @Test
    void sendSignupOtpReturns503AndRollsBackOtpWhenDeliveryFailsInProd() {
        SendOtpRequest req = new SendOtpRequest();
        req.setEmail("owner@example.com");
        req.setPurpose("ADMIN_SIGNUP_VERIFICATION");

        when(emailOtpVerificationRepository.findTopByEmailIgnoreCaseAndPurposeOrderByCreatedAtDesc(
                "owner@example.com", "ADMIN_SIGNUP_VERIFICATION"
        )).thenReturn(Optional.empty());
        when(emailService.dispatchSignupOtpEmail(eq("owner@example.com"), anyString(), eq(10)))
                .thenReturn(new EmailService.EmailDeliveryResult(
                        false, "SMTP", "Could not reach SMTP mail server (connect timed out)."));

        ResponseEntity<SendOtpResponse> resp = controller.sendSignupOtp(req);

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, resp.getStatusCode());
        assertNotNull(resp.getBody());
        assertFalse(resp.getBody().isSuccess());
        assertNull(resp.getBody().getDevOtp());
        assertEquals(0, resp.getBody().getCooldownSeconds());
        assertTrue(resp.getBody().getMessage().contains("SMTP"));
        verify(emailOtpVerificationRepository).delete(any(EmailOtpVerification.class));
    }

    @Test
    void sendSignupOtpReturns200WhenEmailDeliverySucceeds() {
        SendOtpRequest req = new SendOtpRequest();
        req.setEmail("owner@example.com");
        req.setPurpose("ADMIN_SIGNUP_VERIFICATION");

        when(emailOtpVerificationRepository.findTopByEmailIgnoreCaseAndPurposeOrderByCreatedAtDesc(
                "owner@example.com", "ADMIN_SIGNUP_VERIFICATION"
        )).thenReturn(Optional.empty());
        when(emailService.dispatchSignupOtpEmail(eq("owner@example.com"), anyString(), eq(10)))
                .thenReturn(new EmailService.EmailDeliveryResult(true, "WEBHOOK", "Email dispatched via HTTPS Webhook"));

        ResponseEntity<SendOtpResponse> resp = controller.sendSignupOtp(req);

        assertEquals(HttpStatus.OK, resp.getStatusCode());
        assertNotNull(resp.getBody());
        assertTrue(resp.getBody().isSuccess());
        assertNull(resp.getBody().getDevOtp());
        assertEquals(60, resp.getBody().getCooldownSeconds());
        verify(emailOtpVerificationRepository, never()).delete(any());
    }

    @Test
    void forgotPasswordReturns503AndClearsOtpWhenDeliveryFailsInProd() {
        User user = new User();
        user.setUsername("ragavan");
        user.setEmail("ragavan@example.com");
        user.setEnabled(true);

        ForgotPasswordRequest req = new ForgotPasswordRequest();
        req.setIdentifier("ragavan");

        when(userRepository.findByUsernameIgnoreCase("ragavan")).thenReturn(Optional.of(user));
        when(emailService.dispatchPasswordResetOtpEmail(eq("ragavan@example.com"), anyString(), eq(15)))
                .thenReturn(new EmailService.EmailDeliveryResult(false, "SMTP", "SMTP timed out"));

        ResponseEntity<ForgotPasswordResponse> resp = controller.forgotPassword(req);

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, resp.getStatusCode());
        assertNotNull(resp.getBody());
        assertFalse(resp.getBody().isSuccess());
        assertNull(user.getResetOtp());
        assertNull(user.getResetOtpExpiresAt());
        verify(userRepository, atLeast(2)).save(user);
    }
}

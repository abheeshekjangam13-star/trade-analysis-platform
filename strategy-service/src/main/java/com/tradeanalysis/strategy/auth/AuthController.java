package com.tradeanalysis.strategy.auth;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/** Login and sign-up. /api/auth/status, /plans, /signup (+ /signup/payment, /signup/verify), /setup and /login are the only calls open without a token. */
@RestController
@Tag(name = "Auth", description = "Login, first-admin setup and passwords")
public class AuthController {

    public record LoginRequest(String username, String password, String code) {}
    public record SetupRequest(String username, String password, String fullName, String email) {}
    public record ChangePassword(String currentPassword, String newPassword) {}
    public record SetPassword(String password) {}
    public record SignupRequest(String username, String password, String email, String phone, String fullName,
                                com.tradeanalysis.strategy.user.Plan plan, Boolean acceptTerms, String pan) {}
    public record SignupPaymentRequest(String username, String password, com.tradeanalysis.strategy.user.Plan plan) {}
    public record SignupVerifyRequest(String orderId, String paymentId, String signature) {}

    private final AuthService auth;
    private final com.tradeanalysis.strategy.user.PlanSales planSales;

    public AuthController(AuthService auth, com.tradeanalysis.strategy.user.PlanSales planSales) { this.auth = auth; this.planSales = planSales; }

    @GetMapping("/api/auth/status")
    @Operation(summary = "Whether the first admin still has to be set up, and whether new sign-ups are open here")
    public Map<String, Object> status() {
        return auth.signupsOpen() ? Map.of("setupRequired", auth.setupRequired(), "signupsOpen", true)
                : Map.of("setupRequired", auth.setupRequired(), "signupsOpen", false, "signupsClosedMessage", AuthService.SIGNUPS_CLOSED);
    }

    @PostMapping("/api/auth/setup")
    @Operation(summary = "One time: create the first admin (or give an existing user ADMIN and a password)")
    public AuthService.LoginResult setup(@RequestBody SetupRequest r) {
        return auth.setup(r.username(), r.password(), r.fullName(), r.email());
    }

    @GetMapping("/api/auth/plans")
    @Operation(summary = "Subscription plans with prices and what each allows")
    public java.util.List<com.tradeanalysis.strategy.user.Plan.Info> plans() { return planSales.catalog(); }

    @PostMapping("/api/auth/signup")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Sign up (email, phone, PAN, full name as on the PAN card and acceptTerms=true required). GOLD/PREMIUM: pay in Checkout with the returned order; "
            + "the sign-up reaches the admin after paying. FREE: waits for admin approval")
    public AuthService.SignupResponse signup(@RequestBody SignupRequest r) {
        return auth.signup(r.username(), r.password(), r.email(), r.phone(), r.fullName(), r.plan(),
                Boolean.TRUE.equals(r.acceptTerms()), r.pan());
    }

    @PostMapping("/api/auth/signup/payment")
    @Operation(summary = "Unpaid GOLD/PREMIUM sign-up: start the payment again (or plan FREE to go to the admin as FREE)")
    public AuthService.SignupResponse signupPayment(@RequestBody SignupPaymentRequest r) {
        return auth.signupPayment(r.username(), r.password(), r.plan());
    }

    @PostMapping("/api/auth/signup/verify")
    @Operation(summary = "After a sign-up's Checkout succeeds: check Razorpay's signature; the sign-up then goes to the admin")
    public com.tradeanalysis.strategy.payment.PaymentService.Outcome signupVerify(@RequestBody SignupVerifyRequest r) {
        return auth.signupPaid(r.orderId(), r.paymentId(), r.signature());
    }

    @PostMapping("/api/auth/login")
    @Operation(summary = "Log in with username or client ID; with two-factor on, also send code. Returns a token to send as 'Authorization: Bearer <token>'")
    public AuthService.LoginResult login(@RequestBody LoginRequest r) { return auth.login(r.username(), r.password(), r.code()); }

    @PostMapping("/api/auth/change-password")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Change your own password")
    public void changePassword(@RequestBody ChangePassword r) { auth.changePassword(r.currentPassword(), r.newPassword()); }

    @PostMapping("/api/users/{id}/password")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "ADMIN: set a user's password")
    public void setPassword(@PathVariable Long id, @RequestBody SetPassword r) { auth.setPassword(id, r.password()); }
}

package com.tradeanalysis.strategy.auth;

import com.tradeanalysis.strategy.user.AppRole;
import com.tradeanalysis.strategy.user.AppRoleRepository;
import com.tradeanalysis.strategy.user.AppUser;
import com.tradeanalysis.strategy.user.AppUserRepository;
import com.tradeanalysis.strategy.user.CurrentUser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.Set;

@Service
public class AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);

    public record LoginResult(String token, Instant expiresAt, AppUser user) {}

    /** Sign-up result; {@code checkout} is set when a GOLD/PREMIUM sign-up should pay in Razorpay Checkout now. */
    public record SignupResponse(Long id, String username, AppUser.Status status,
                                 com.tradeanalysis.strategy.user.Plan requestedPlan, String message,
                                 com.tradeanalysis.strategy.payment.PaymentService.Checkout checkout) {
        /** The new account's client ID (SG + 6 digits), linked to its PAN. */
        @com.fasterxml.jackson.annotation.JsonProperty("clientCode")
        public String clientCode() { return id == null || id <= 0 || id >= 1_000_000 ? null : com.tradeanalysis.strategy.user.ClientIds.code(id); }
    }

    private final AppUserRepository users;
    private final AppRoleRepository roles;
    private final PasswordEncoder encoder;
    private final TokenService tokens;
    private final LoginAttempts attempts;
    private final String dummyHash;
    private final com.tradeanalysis.strategy.notify.EmailService emails;
    private final com.tradeanalysis.strategy.user.UserService userService;   // checked for unknown users so timing doesn't reveal which usernames exist
    private final com.tradeanalysis.strategy.payment.PaymentService payments;
    private final com.tradeanalysis.strategy.compliance.TwoFactor twoFactor;
    private final com.tradeanalysis.strategy.compliance.PanRegistry pans;
    private final com.tradeanalysis.strategy.user.PlanSales planSales;
    private boolean signupsOpen = true;

    /** auth.signups-open (SIGNUPS_OPEN): false closes new sign-ups here and sends people to the new address. */
    @org.springframework.beans.factory.annotation.Value("${auth.signups-open:true}")
    void setSignupsOpen(boolean open) { this.signupsOpen = open; }

    public boolean signupsOpen() { return signupsOpen; }

    /** Why a sign-up is refused while sign-ups are closed here. */
    public static final String SIGNUPS_CLOSED = "New sign-ups have moved to " + com.tradeanalysis.strategy.notify.EmailService.NEW_APP_URL
            + ": please sign up there.";

    private void requireSignupsOpen() {
        if (!signupsOpen) throw new ResponseStatusException(HttpStatus.FORBIDDEN, SIGNUPS_CLOSED);
    }

    public AuthService(AppUserRepository users, AppRoleRepository roles, PasswordEncoder encoder, TokenService tokens,
                       LoginAttempts attempts, com.tradeanalysis.strategy.user.UserService userService,
                       com.tradeanalysis.strategy.notify.EmailService emails,
                       com.tradeanalysis.strategy.payment.PaymentService payments,
                       com.tradeanalysis.strategy.compliance.TwoFactor twoFactor,
                       com.tradeanalysis.strategy.compliance.PanRegistry pans,
                       com.tradeanalysis.strategy.user.PlanSales planSales) {
        this.twoFactor = twoFactor; this.pans = pans; this.planSales = planSales;
        this.userService = userService;
        this.payments = payments;
        this.emails = emails;
        this.users = users; this.roles = roles; this.encoder = encoder; this.tokens = tokens; this.attempts = attempts;
        this.dummyHash = encoder.encode("not-a-real-password-1");
    }

    /** Setup is needed until some ACTIVE admin has a password. */
    @Transactional(readOnly = true)
    public boolean setupRequired() {
        return users.findAll().stream().noneMatch(u -> u.isAdmin() && u.isPasswordSet() && u.getStatus() == AppUser.Status.ACTIVE);
    }

    /** One-time: makes the first admin (an existing user keeps its history and gains ADMIN). */
    @Transactional
    public LoginResult setup(String username, String password, String fullName, String email) {
        if (!setupRequired()) throw new ResponseStatusException(HttpStatus.CONFLICT, "Setup is already done: log in instead");
        checkPassword(password);
        String name = clean(username);
        AppUser user = users.findByUsernameIgnoreCase(name).orElseGet(() -> users.save(new AppUser(name, blankToNull(email), blankToNull(fullName))));
        Set<AppRole> r = new LinkedHashSet<>(user.getRoles());
        r.add(role("ADMIN"));
        r.add(role("TRADER"));
        user.setRoles(r);
        if (fullName != null && !fullName.isBlank()) user.setFullName(fullName.trim());
        if (email != null && !email.isBlank()) user.setEmail(email.trim());
        user.setStatus(AppUser.Status.ACTIVE);
        user.setPlan(com.tradeanalysis.strategy.user.Plan.PREMIUM, null);
        user.setPasswordHash(encoder.encode(password));
        if (user.getTermsAcceptedAt() == null) user.acceptTerms(com.tradeanalysis.strategy.user.Terms.VERSION, Instant.now());
        log.info("AUTH_SETUP first admin {}", user.getUsername());
        return issue(user);
    }

    @Transactional
    public LoginResult login(String username, String password) { return login(username, password, null); }

    /** Two-factor: users who turned it on also send the current code from their authenticator app. */
    public static final String CODE_REQUIRED = "Two-factor code required: enter the 6-digit code from your authenticator app";

    // Transactional so the login is saved (last login time and the new session id that logs out older sessions);
    // the controller calls this one directly, so the annotation on the two-argument login doesn't cover it.
    @Transactional
    public LoginResult login(String username, String password, String code) {
        AppUser user = checkCredentials(username, password);
        if (user.awaitingSignupPayment() && userService.payAtSignup(user.getRequestedPlan()))
            throw new ResponseStatusException(HttpStatus.PAYMENT_REQUIRED, "Complete the payment for "
                    + user.getRequestedPlan() + " to send your sign-up to the admin");
        if (user.getStatus() != AppUser.Status.ACTIVE)
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, com.tradeanalysis.strategy.user.UserService.statusMessage(user.getStatus()));
        if (twoFactor.enabled(user.getId())) {
            if (code == null || code.isBlank()) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, CODE_REQUIRED);
            if (!twoFactor.verify(user.getId(), code)) {
                attempts.failed(user.getUsername());
                log.warn("AUTH_2FA_FAILED user={}", user.getUsername());
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Wrong two-factor code: enter the current code from your app");
            }
        }
        attempts.succeeded(user.getUsername());
        return issue(user);
    }

    /** Username and password check shared by login and sign-up payment; same message either way. */
    private AppUser checkCredentials(String username, String password) {
        String name = username == null ? "" : username.trim();
        long locked = attempts.lockedFor(name);
        if (locked > 0) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                "Too many failed logins: try again in " + Math.max(1, (locked + 59) / 60) + " minute(s)");
        // Username, or the client ID (SG + 6 digits) like a broker login.
        AppUser user = users.findByUsernameIgnoreCase(name)
                .or(() -> com.tradeanalysis.strategy.user.ClientIds.userId(name).flatMap(users::findById)).orElse(null);
        // Same message and a hash check either way, so it never reveals which usernames exist.
        boolean ok = user != null && user.isPasswordSet() && password != null && encoder.matches(password, user.getPasswordHash());
        if (!ok) {
            if (user == null || !user.isPasswordSet()) encoder.matches(String.valueOf(password), dummyHash);
            attempts.failed(name);
            log.warn("AUTH_LOGIN_FAILED user={}", name);
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Wrong username or password");
        }
        return user;
    }

    /**
     * Self sign-up (see UserService.signup): checks and hashes the password; no token until an admin approves. A
     * GOLD/PREMIUM sign-up gets a Razorpay order to pay right away; the admin sees it only after the payment.
     */
    public SignupResponse signup(String username, String password, String email,
            String phone, String fullName, com.tradeanalysis.strategy.user.Plan plan, boolean acceptTerms, String pan) {
        requireSignupsOpen();
        if (!acceptTerms)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Please accept the Terms and Conditions to sign up");
        checkPassword(password);
        if (!planSales.onSale(plan))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, com.tradeanalysis.strategy.user.PlanSales.COMING_SHORTLY);
        // PAN and the full name exactly as on the PAN card: one PAN per account, linked to the new client ID. A Free
        // sign-up may leave them (and the phone) for later: they are asked when upgrading to a paid plan or connecting Kite.
        boolean paid = plan != null && plan != com.tradeanalysis.strategy.user.Plan.FREE;
        boolean hasPan = pan != null && !pan.isBlank();
        if (paid && (!hasPan || phone == null || phone.isBlank()))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A paid plan needs your PAN, full name as on PAN and phone number");
        String panNorm = null, nameOnPan = fullName == null || fullName.isBlank() ? null : fullName.trim();
        if (hasPan) {
            try {
                panNorm = com.tradeanalysis.strategy.compliance.PanRegistry.normalize(pan);
                nameOnPan = com.tradeanalysis.strategy.compliance.PanRegistry.normalizeName(fullName);
            } catch (IllegalArgumentException e) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
            }
            if (pans.taken(panNorm, null)) throw new ResponseStatusException(HttpStatus.CONFLICT, "This PAN is already linked to another account: log in instead");
        }
        var r = userService.signup(username, email, phone, nameOnPan, plan, encoder.encode(password), acceptTerms);
        if (panNorm != null) {
            try {
                pans.save(r.id(), panNorm, nameOnPan, true);
            } catch (RuntimeException e) {
                log.error("AUTH_SIGNUP PAN not saved user={}: {}", r.username(), e.getMessage());
            }
        }
        log.info("AUTH_SIGNUP user={} plan={}", r.username(), r.requestedPlan());
        com.tradeanalysis.strategy.payment.PaymentService.Checkout checkout = null;
        String message = r.message();
        if (userService.payAtSignup(r.requestedPlan())) {
            try {
                checkout = payments.signupOrder(r.id());
            } catch (ResponseStatusException e) {   // the account exists; they can pay when they next log in
                log.warn("AUTH_SIGNUP payment not started user={}: {}", r.username(), e.getReason());
                message = "Your account is created, but the payment couldn't start (" + e.getReason()
                        + "). Log in in a minute to pay and send your sign-up to the admin.";
            }
        }
        return new SignupResponse(r.id(), r.username(), r.status(), r.requestedPlan(), message, checkout);
    }

    /**
     * A GOLD/PREMIUM sign-up that hasn't paid (Checkout closed or failed): with the right password, starts a new
     * payment, or with {@code plan} FREE sends the sign-up to the admin as FREE instead.
     */
    public SignupResponse signupPayment(String username, String password, com.tradeanalysis.strategy.user.Plan plan) {
        requireSignupsOpen();
        AppUser user = checkCredentials(username, password);
        if (!user.awaitingSignupPayment() || !userService.payAtSignup(user.getRequestedPlan()))
            throw new ResponseStatusException(HttpStatus.CONFLICT, user.getStatus() == AppUser.Status.PENDING
                    ? "Your sign-up is already with the admin for approval" : "Your account is already set up: log in");
        attempts.succeeded(user.getUsername());
        if (plan == com.tradeanalysis.strategy.user.Plan.FREE) {
            userService.switchSignupToFree(user.getId());
            log.info("AUTH_SIGNUP_FREE user={}", user.getUsername());
            return new SignupResponse(user.getId(), user.getUsername(), user.getStatus(), plan,
                    "Your sign-up is sent to the admin with the FREE plan. You can log in once it is approved.", null);
        }
        return new SignupResponse(user.getId(), user.getUsername(), user.getStatus(), user.getRequestedPlan(),
                "Complete the payment to send your sign-up to the admin.", payments.signupOrder(user.getId()));
    }

    /** Checkout success for a sign-up: verifies Razorpay's signature; the sign-up then goes to the admin. */
    public com.tradeanalysis.strategy.payment.PaymentService.Outcome signupPaid(String orderId, String paymentId, String signature) {
        return payments.verifySignupCheckout(orderId, paymentId, signature);
    }

    @Transactional
    public void changePassword(String current, String next) {
        AppUser user = currentUser();
        if (!user.isPasswordSet() || current == null || !encoder.matches(current, user.getPasswordHash()))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Current password is wrong");
        checkPassword(next);
        user.setPasswordHash(encoder.encode(next));
        emails.passwordChanged(user, false);
    }

    /** ADMIN: set someone's password (new users, forgotten passwords). */
    @Transactional
    public void setPassword(Long userId, String password) {
        requireAdmin();
        checkPassword(password);
        AppUser user = users.findById(userId).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "User not found: " + userId));
        boolean firstPassword = !user.isPasswordSet();
        user.setPasswordHash(encoder.encode(password));
        if (!firstPassword) emails.passwordChanged(user, true);
    }

    @Transactional(readOnly = true)
    public void requireAdmin() {
        if (!currentUser().isAdmin()) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only an ADMIN can do this");
    }

    private AppUser currentUser() {
        Long id = CurrentUser.id().orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Log in first"));
        return users.findById(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Log in first"));
    }

    private LoginResult issue(AppUser user) {
        user.loggedIn(Instant.now());
        TokenService.Issued t = tokens.issue(user);
        log.info("AUTH_LOGIN user={} (earlier sessions logged out)", user.getUsername());
        return new LoginResult(t.token(), t.expiresAt(), user);
    }

    private AppRole role(String name) {
        return roles.findByName(name).orElseThrow(() -> new IllegalStateException("Role missing: " + name));
    }

    /** At least 8 characters with a letter and a digit. */
    static void checkPassword(String p) {
        if (p == null || p.length() < 8 || p.length() > 128 || !p.matches(".*[A-Za-z].*") || !p.matches(".*\\d.*"))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Password must be 8-128 characters with at least one letter and one digit");
    }

    private static String clean(String username) {
        String name = username == null ? "" : username.trim();
        if (!name.matches("[A-Za-z0-9._@-]{1,64}"))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Username must be 1-64 characters of letters, digits, '.', '_', '@' or '-'");
        return name;
    }

    private static String blankToNull(String s) { return s == null || s.isBlank() ? null : s.trim(); }
}

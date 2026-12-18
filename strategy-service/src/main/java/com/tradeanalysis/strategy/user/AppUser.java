package com.tradeanalysis.strategy.user;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.*;

import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.Set;

/** A person using the platform: logs in with a password; self sign-ups wait (PENDING) until an admin approves them. */
@Entity
@Table(name = "app_user")
public class AppUser {

    public enum Status { PENDING, ACTIVE, DISABLED, REJECTED }

    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, unique = true, length = 64)
    private String username;

    @Column(unique = true)
    private String email;

    private String fullName;

    @JsonIgnore
    private String passwordHash;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private Status status = Status.ACTIVE;

    @Column(nullable = false)
    private Instant createdAt = Instant.now();

    private Instant lastSeenAt;
    private Instant passwordChangedAt;
    private Instant lastLoginAt;

    /** The latest login's session id (in its token); older tokens carry another one and are refused. */
    @JsonIgnore
    @Column(length = 36)
    private String sessionId;

    @Column(unique = true, length = 20)
    private String phone;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private Plan plan = Plan.FREE;

    @Enumerated(EnumType.STRING)
    @Column(length = 20)
    private Plan requestedPlan;

    private Instant planExpiresAt;
    private Instant approvedAt;
    private Long approvedByUserId;

    @Column(length = 500)
    private String reviewNote;

    /** Paid at sign-up and waiting for approval: the plan and days start when an admin approves. */
    @Enumerated(EnumType.STRING)
    @Column(length = 20)
    private Plan prepaidPlan;
    private Integer prepaidDays;

    /** An admin's limit on how many strategies this user may own, in place of their plan's (NULL = the plan's limit). */
    private Integer strategyLimitOverride;

    /** When the user accepted the Terms and Conditions, and which version (see {@link Terms}). */
    private Instant termsAcceptedAt;
    @Column(length = 20)
    private String termsVersion;

    /** The user's own maximum loss for a day across all their strategies (per mode), or null when not set. */
    private Double maxDayLoss;

    /**
     * Pair stop: when two of the user's strategies bought the same option on the same signal minute and one is stopped
     * out at a loss, the other is closed too, at once (0) or once the index moves this many more points against it.
     * Null = off.
     */
    private Integer pairStopPoints;

    // One side at a time: while one strategy holds a CE (PE) on an index, the others open no PE (CE) on it (same mode)
    @Column(name = "one_side_at_a_time", nullable = false)
    private boolean oneSideAtATime;

    // One position per side: while one strategy holds a CE (PE) on an index, the others open no other CE (PE) on it (same mode)
    @Column(name = "one_position_per_side", nullable = false)
    private boolean onePositionPerSide;

    // May trade live while an admin restricts live trading to picked users (trading_control.live_restricted)
    @Column(nullable = false)
    private boolean liveAccess;

    // Outbound IP group for this user's own broker calls (EgressGroups); null = this server's own IP
    @Column(length = 32)
    private String egressGroup;

    @ManyToMany(fetch = FetchType.EAGER)
    @JoinTable(name = "app_user_role",
            joinColumns = @JoinColumn(name = "user_id"),
            inverseJoinColumns = @JoinColumn(name = "role_id"))
    private Set<AppRole> roles = new LinkedHashSet<>();

    protected AppUser() {}

    public AppUser(String username, String email, String fullName) {
        this.username = username; this.email = email; this.fullName = fullName;
    }

    public void seen(Instant at)            { this.lastSeenAt = at; }
    public void setStatus(Status status)    { this.status = status; }
    public void setEmail(String email)      { this.email = email; }
    public void setFullName(String name)    { this.fullName = name; }
    public void setRoles(Set<AppRole> roles){ this.roles = new LinkedHashSet<>(roles); }
    public void setPasswordHash(String hash){ this.passwordHash = hash; this.passwordChangedAt = Instant.now(); }
    /** A new login: starts a new session, which ends every earlier one (other windows and devices). */
    public void loggedIn(Instant at)        { this.lastLoginAt = at; this.lastSeenAt = at; this.sessionId = java.util.UUID.randomUUID().toString(); }
    /** Null until the first login after sessions were added. */
    public String getSessionId()            { return sessionId; }
    @JsonIgnore public String getPasswordHash() { return passwordHash; }
    public boolean isPasswordSet()          { return passwordHash != null && !passwordHash.isBlank(); }
    public Instant getPasswordChangedAt()   { return passwordChangedAt; }
    public Instant getLastLoginAt()         { return lastLoginAt; }
    public boolean isAdmin()                { return roles.stream().anyMatch(r -> "ADMIN".equals(r.getName())); }

    public void setPhone(String phone)      { this.phone = phone; }
    public void requestPlan(Plan p)         { this.requestedPlan = p; }
    public void setPlan(Plan p, Instant expiresAt) { this.plan = p; this.planExpiresAt = p == Plan.FREE ? null : expiresAt; }
    public void approved(Long byUserId, Instant at) { this.approvedByUserId = byUserId; this.approvedAt = at; }
    public void setReviewNote(String note)  { this.reviewNote = note; }
    public void prepaid(Plan p, int days)   { this.prepaidPlan = p; this.prepaidDays = days; }
    public void clearPrepaid()              { this.prepaidPlan = null; this.prepaidDays = null; }
    public void acceptTerms(String version, Instant at) { this.termsVersion = version; this.termsAcceptedAt = at; }
    public void setMaxDayLoss(Double amount) { this.maxDayLoss = amount; }
    public Double getMaxDayLoss()           { return maxDayLoss; }
    public Integer getPairStopPoints()      { return pairStopPoints; }
    public void setPairStopPoints(Integer points) { this.pairStopPoints = points; }
    public boolean isOneSideAtATime()       { return oneSideAtATime; }
    public void setOneSideAtATime(boolean on) { this.oneSideAtATime = on; }
    public boolean isOnePositionPerSide()   { return onePositionPerSide; }
    public void setOnePositionPerSide(boolean on) { this.onePositionPerSide = on; }
    public boolean isLiveAccess()           { return liveAccess; }
    public void setLiveAccess(boolean on)   { this.liveAccess = on; }
    public String getEgressGroup()          { return egressGroup; }
    public void setEgressGroup(String g)    { this.egressGroup = g; }

    /** A GOLD/PREMIUM sign-up that hasn't paid yet (it reaches the admin only after paying). */
    public boolean awaitingSignupPayment() {
        return status == Status.PENDING && requestedPlan != null && requestedPlan != Plan.FREE && prepaidPlan == null;
    }

    /** What the user may do now: admins everything; a paid plan whose expiry has passed counts as FREE. */
    public Plan effectivePlan(Instant now) {
        if (isAdmin()) return Plan.PREMIUM_PRO;   // the highest plan (admins also skip every plan limit)
        if (plan != Plan.FREE && planExpiresAt != null && !planExpiresAt.isAfter(now)) return Plan.FREE;
        return plan;
    }
    public Plan getEffectivePlan()          { return effectivePlan(Instant.now()); }

    public String getPhone()                { return phone; }
    public Plan getPlan()                   { return plan; }
    public Plan getRequestedPlan()          { return requestedPlan; }
    public Instant getPlanExpiresAt()       { return planExpiresAt; }
    public Instant getApprovedAt()          { return approvedAt; }
    public Long getApprovedByUserId()       { return approvedByUserId; }
    public String getReviewNote()           { return reviewNote; }
    public Plan getPrepaidPlan()            { return prepaidPlan; }
    public Integer getPrepaidDays()         { return prepaidDays; }
    public Integer getStrategyLimitOverride() { return strategyLimitOverride; }
    public void setStrategyLimitOverride(Integer limit) { this.strategyLimitOverride = limit; }

    /** The admin's override while the paid plan is active; null once it has lapsed to Free (the plan's limit applies). */
    public Integer activeStrategyLimitOverride(Instant now) {
        return plan != Plan.FREE && effectivePlan(now) == plan ? strategyLimitOverride : null;
    }
    public Instant getTermsAcceptedAt()     { return termsAcceptedAt; }
    public String getTermsVersion()         { return termsVersion; }

    public Long getId()             { return id; }
    /** Permanent client ID shown to the user and usable to log in (see {@link ClientIds}). */
    public String getClientCode()   { return id == null || id <= 0 || id >= 1_000_000 ? null : ClientIds.code(id); }
    public String getUsername()     { return username; }
    public String getEmail()        { return email; }
    public String getFullName()     { return fullName; }
    public Status getStatus()       { return status; }
    public Instant getCreatedAt()   { return createdAt; }
    public Instant getLastSeenAt()  { return lastSeenAt; }
    public Set<AppRole> getRoles()  { return roles; }
}

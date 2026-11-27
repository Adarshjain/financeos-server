package com.financeos.domain.account;

import com.financeos.core.time.AppTime;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.Filter;
import com.financeos.domain.reward.RewardType;
import com.financeos.domain.user.User;

import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

@Entity
@Table(name = "accounts")
@Getter
@Setter
@NoArgsConstructor
@Filter(name = "userFilter", condition = "user_id = :userId")
public class Account {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(length = 36)
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "user_id")
    @JdbcTypeCode(SqlTypes.VARCHAR)
    private User user;

    @Column(nullable = false)
    private String name;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private AccountType type;

    @Column(name = "exclude_from_net_asset", nullable = false)
    private Boolean excludeFromNetAsset = false;

    @Enumerated(EnumType.STRING)
    @Column(name = "financial_position")
    private FinancialPosition financialPosition;

    @Column
    private String description;

    @Column(name = "ingest_from_date")
    private LocalDate ingestFromDate;

    @Column(name = "last_statement_date")
    private LocalDate lastStatementDate;

    @Column(name = "closed_on")
    private LocalDate closedOn;

    /** {@link BankCatalog} id of the issuing bank (bank accounts and credit cards only); null = not set. V104. */
    @Column(name = "bank", length = 32)
    private String bank;

    /** Per-card opt-out from bill notifications (e.g. a card on autopay). V90. */
    @Column(name = "notifications_muted", nullable = false)
    private Boolean notificationsMuted = false;

    /** The daily rewards alert pass (milestones closing / achieved, caps exhausted) last ran on this day. V92. */
    @Column(name = "reward_alerts_checked_on")
    private LocalDate rewardAlertsCheckedOn;

    /** The projected statement period end the user was already told has not arrived. V92. */
    @Column(name = "statement_expected_notified_for")
    private LocalDate statementExpectedNotifiedFor;

    /** Anchor for ANNIVERSARY_YEAR reward windows (card membership anniversary). */
    @Column(name = "reward_anniversary_date")
    private LocalDate rewardAnniversaryDate;

    /** Default currency new reward rules pay in (each rule can override it). */
    @Enumerated(EnumType.STRING)
    @Column(name = "default_reward_type", nullable = false, length = 20)
    private RewardType defaultRewardType = RewardType.CASH;

    /** Value of 1 reward point in INR for cross-card recommendation scoring. */
    @Column(name = "point_value_inr", precision = 12, scale = 4)
    private BigDecimal pointValueInr;

    @Column(name = "created_at")
    private Instant createdAt;

    @Column(name = "updated_at")
    private Instant updatedAt;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "replaces_account_id")
    @JdbcTypeCode(SqlTypes.VARCHAR)
    private Account replacesAccount;

    @OneToOne(mappedBy = "account", cascade = CascadeType.ALL, orphanRemoval = true)
    private AccountBankDetails bankDetails;

    @OneToOne(mappedBy = "account", cascade = CascadeType.ALL, orphanRemoval = true)
    private AccountCreditCardDetails creditCardDetails;

    @OneToOne(mappedBy = "account", cascade = CascadeType.ALL, orphanRemoval = true)
    private AccountBrokerDetails brokerDetails;

    @OneToMany(mappedBy = "account", cascade = CascadeType.ALL, orphanRemoval = true)
    @OrderBy("role ASC, createdAt ASC")
    @org.hibernate.annotations.BatchSize(size = 50)
    private java.util.List<com.financeos.domain.account.card.Cardholder> cardholders = new java.util.ArrayList<>();

    public java.util.Optional<com.financeos.domain.account.card.Cardholder> primaryCardholder() {
        if (cardholders == null) return java.util.Optional.empty();
        return cardholders.stream().filter(com.financeos.domain.account.card.Cardholder::isPrimary).findFirst();
    }

    public java.util.Optional<com.financeos.domain.account.card.Card> primaryCard() {
        return primaryCardholder().flatMap(com.financeos.domain.account.card.Cardholder::openCard);
    }

    public String primaryLast4() {
        return primaryCard().map(com.financeos.domain.account.card.Card::getLast4).orElse(null);
    }

    @Transient
    private java.math.BigDecimal calculatedBalance;

    /** The latest date among the account's transactions (all of them count toward the balance); null when none. */
    @Transient
    private LocalDate lastTransactionDate;

    /** Gmail backfill progress while months are still being fetched (see AccountCoverageService); null otherwise. */
    @Transient
    private GmailFetchProgress gmailFetch;

    /** Whether to ask "Close this account?" (see {@link AccountClosePrompt}); set with the last transaction date. */
    @Transient
    private boolean suggestClose;

    /** When the user answered "Not yet" to "Close this account?"; the prompt rests for 90 days after. */
    @Column(name = "close_prompt_dismissed_at")
    private Instant closePromptDismissedAt;

    /** Wallet and cash accounts: JSON {headerSignature, mapping} of the last column-mapped import. Never in a response. */
    @JdbcTypeCode(SqlTypes.CLOB)
    @Column(name = "table_import_mapping")
    private String tableImportMapping;

    @Transient
    private Boolean balanceAnchored;

    @Transient
    private java.math.BigDecimal reconciliationGap;

    @Transient
    private LocalDate anchorDate;

    /**
     * The last day the anchor statement bills ({@link BalanceMath#cutoff}: its period end, or its
     * latest line's date when earlier); the balance adds every transaction dated after it. Null
     * when the balance is not anchored.
     */
    @Transient
    private LocalDate anchorCutoff;

    /** Credit cards only: live utilisation (see {@link CardUtilization}); null when unknown or not a card. */
    @Transient
    private java.math.BigDecimal utilizationPct;

    /**
     * Credit cards only: the limit {@link #utilizationPct} divides by — the shared limit for a pooled
     * card, else the card's own limit, else the latest statement's (see {@link CardUtilization#creditLimit}); null when neither is known.
     */
    @Transient
    private java.math.BigDecimal effectiveCreditLimit;

    /** Credit cards in a shared limit only: the pool with what all its accounts owe now; else null. */
    @Transient
    private CreditLimitPoolUsage limitPoolUsage;

    public boolean isClosed() {
        return isClosed(AppTime.today());
    }

    public boolean isClosed(LocalDate asOf) {
        return closedOn != null && !asOf.isBefore(closedOn);
    }

    public boolean isClosing() {
        return isClosing(AppTime.today());
    }

    public boolean isClosing(LocalDate asOf) {
        return closedOn != null && closedOn.isAfter(asOf);
    }

    public AccountStatus getStatus() {
        return getStatus(AppTime.today());
    }

    public AccountStatus getStatus(LocalDate asOf) {
        if (closedOn == null) {
            return AccountStatus.ACTIVE;
        }
        return closedOn.isAfter(asOf) ? AccountStatus.CLOSING : AccountStatus.CLOSED;
    }

    @PrePersist
    protected void onCreate() {
        Instant now = Instant.now();
        if (createdAt == null) {
            createdAt = now;
        }
        if (updatedAt == null) {
            updatedAt = now;
        }
    }

    @PreUpdate
    protected void onUpdate() {
        updatedAt = Instant.now();
    }

    public Account(String name, AccountType type) {
        this.name = name;
        this.type = type;
        this.excludeFromNetAsset = false;
    }
}

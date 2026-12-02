package com.financeos.domain.transaction;

import com.financeos.api.transaction.dto.CreateTransactionRequest;
import com.financeos.api.transaction.dto.TransactionSearchRequest;

import com.financeos.core.exception.ResourceNotFoundException;
import com.financeos.core.exception.ValidationException;
import com.financeos.core.security.UserContext;
import com.financeos.domain.user.User;
import com.financeos.domain.user.UserRepository;
import com.financeos.domain.account.Account;
import com.financeos.domain.account.AccountRepository;
import com.financeos.domain.category.Tag;
import com.financeos.domain.category.TagRepository;
import com.financeos.domain.categorization.CategorizationService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import com.financeos.api.transaction.dto.MergeTransactionsResponse;
import com.financeos.domain.transaction.link.TransactionLink;
import com.financeos.domain.transaction.link.TransactionLinkMember;
import com.financeos.domain.transaction.link.TransactionLinkRepository;
import com.financeos.domain.statement.StatementTransaction;
import com.financeos.domain.statement.StatementTransactionId;
import com.financeos.domain.statement.StatementTransactionRepository;
import java.util.Optional;

@Service
@Transactional
@Slf4j
public class TransactionService {

    private final TransactionRepository transactionRepository;
    private final AccountRepository accountRepository;
    private final TagRepository tagRepository;
    private final UserRepository userRepository;
    private final ReviewStatusManager reviewStatusManager;
    private final CategorizationService categorizationService;
    private final com.financeos.domain.transaction.link.TransactionLinkService transactionLinkService;
    private final TransactionLinkRepository transactionLinkRepository;
    private final StatementTransactionRepository statementTransactionRepository;
    private final com.financeos.core.observability.AuditLogger auditLogger;
    private final com.financeos.domain.account.card.CardRepository cardRepository;
    private final com.financeos.domain.obligation.ObligationRefService obligationRefService;
    private final TransactionCategoryWriter categoryWriter;
    private final TransactionService self;

    /** Optional so tests that build the service by hand need no publisher. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.context.ApplicationEventPublisher eventPublisher;

    /** Categorise-on-arrival for a manual add without a picked category: optional so hand-built tests need none. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.financeos.domain.categorization.CategoryAssigner categoryAssigner;

    @org.springframework.beans.factory.annotation.Autowired
    public TransactionService(TransactionRepository transactionRepository,
            AccountRepository accountRepository,
            TagRepository tagRepository,
            UserRepository userRepository,
            ReviewStatusManager reviewStatusManager,
            CategorizationService categorizationService,
            @org.springframework.context.annotation.Lazy com.financeos.domain.transaction.link.TransactionLinkService transactionLinkService,
            @org.springframework.context.annotation.Lazy TransactionLinkRepository transactionLinkRepository,
            @org.springframework.context.annotation.Lazy StatementTransactionRepository statementTransactionRepository,
            com.financeos.core.observability.AuditLogger auditLogger,
            com.financeos.domain.account.card.CardRepository cardRepository,
            @org.springframework.context.annotation.Lazy com.financeos.domain.obligation.ObligationRefService obligationRefService,
            TransactionCategoryWriter categoryWriter,
            @org.springframework.context.annotation.Lazy TransactionService self) {
        this.transactionRepository = transactionRepository;
        this.accountRepository = accountRepository;
        this.tagRepository = tagRepository;
        this.userRepository = userRepository;
        this.reviewStatusManager = reviewStatusManager;
        this.categorizationService = categorizationService;
        this.transactionLinkService = transactionLinkService;
        this.transactionLinkRepository = transactionLinkRepository;
        this.statementTransactionRepository = statementTransactionRepository;
        this.auditLogger = auditLogger;
        this.cardRepository = cardRepository;
        this.obligationRefService = obligationRefService;
        this.categoryWriter = categoryWriter;
        this.self = self != null ? self : this;
    }

    /** Test convenience (12-arg form used by existing tests): no obligation-ref service. */
    public TransactionService(TransactionRepository transactionRepository,
            AccountRepository accountRepository,
            TagRepository tagRepository,
            UserRepository userRepository,
            ReviewStatusManager reviewStatusManager,
            CategorizationService categorizationService,
            com.financeos.domain.transaction.link.TransactionLinkService transactionLinkService,
            TransactionLinkRepository transactionLinkRepository,
            StatementTransactionRepository statementTransactionRepository,
            com.financeos.core.observability.AuditLogger auditLogger,
            com.financeos.domain.account.card.CardRepository cardRepository,
            TransactionService self) {
        this(transactionRepository, accountRepository, tagRepository, userRepository, reviewStatusManager, categorizationService, transactionLinkService, transactionLinkRepository, statementTransactionRepository, auditLogger, cardRepository, null, null, self);
    }

    public TransactionService(TransactionRepository transactionRepository,
            AccountRepository accountRepository,
            TagRepository tagRepository,
            UserRepository userRepository,
            ReviewStatusManager reviewStatusManager,
            CategorizationService categorizationService,
            TransactionService self) {
        this(transactionRepository, accountRepository, tagRepository, userRepository, reviewStatusManager, categorizationService, null, null, null, null, null, self);
    }

    public TransactionService(TransactionRepository transactionRepository,
            AccountRepository accountRepository,
            TagRepository tagRepository,
            UserRepository userRepository,
            ReviewStatusManager reviewStatusManager,
            CategorizationService categorizationService,
            com.financeos.domain.transaction.link.TransactionLinkService transactionLinkService,
            TransactionLinkRepository transactionLinkRepository,
            StatementTransactionRepository statementTransactionRepository,
            com.financeos.core.observability.AuditLogger auditLogger,
            TransactionService self) {
        this(transactionRepository, accountRepository, tagRepository, userRepository, reviewStatusManager, categorizationService, transactionLinkService, transactionLinkRepository, statementTransactionRepository, auditLogger, null, self);
    }


    /**
     * Overwrite semantics: a present rewardDetails object applies all six fields
     * (nulls clear); an absent one leaves stored values untouched, so callers that
     * don't know about reward details can't wipe them.
     */
    private static void applyRewardDetails(Transaction transaction,
            com.financeos.api.transaction.dto.RewardDetailsRequest details) {
        if (details == null) {
            return;
        }
        transaction.setSettlementDate(details.settlementDate());
        transaction.setInstantDiscount(details.instantDiscount());
        transaction.setConvenienceFee(details.convenienceFee());
        transaction.setChannel(details.channel());
        transaction.setIsEmi(details.isEmi());
        transaction.setIsInternational(details.isInternational());
    }

    public Transaction createTransaction(CreateTransactionRequest request) {
        // Validate non-zero amount
        if (request.amount().compareTo(BigDecimal.ZERO) == 0) {
            throw new ValidationException("Transaction amount cannot be zero");
        }

        Account account = accountRepository.findById(request.accountId())
                .orElseThrow(() -> new ResourceNotFoundException("Account", request.accountId()));

        // Convert signed amount to unsigned + type
        BigDecimal absoluteAmount = request.amount().abs();
        TransactionType type = request.amount().compareTo(BigDecimal.ZERO) >= 0 ? TransactionType.CREDIT
                : TransactionType.DEBIT;

        Transaction transaction = new Transaction(
                account,
                request.date(),
                absoluteAmount, // Store unsigned
                request.description(),
                TransactionSource.manual, // Corrected to lowercase
                type, // Store type
                request.isTransactionUnderMonitoring() != null && request.isTransactionUnderMonitoring(),
                request.isTransactionExcluded() != null && request.isTransactionExcluded());

        if (transaction.isTransactionUnderMonitoring()) {
            transaction.setMonitoringReason(request.monitoringReason());
        } else {
            transaction.setMonitoringReason(null);
        }
        transaction.setMcc(request.mcc());
        applyRewardDetails(transaction, request.rewardDetails());

        if (request.cardId() != null) {
            com.financeos.domain.account.card.Card card = cardRepository.findWithCardholderById(request.cardId())
                    .orElseThrow(() -> new ResourceNotFoundException("Card", request.cardId()));
            if (!card.getAccount().getId().equals(account.getId())) {
                throw new ValidationException("Card does not belong to the transaction's account");
            }
            transaction.setCard(card);
        }

        // SECURITY: Enforce session-based identity.
        // We do NOT trust the account owner alone; we use the current session user.
        UUID currentSessionUserId = com.financeos.core.security.UserContext.getCurrentUserId();

        // SECURITY: Verify that the account actually belongs to the session user.
        if (!account.getUser().getId().equals(currentSessionUserId)) {
            log.error("Security Breach Attempt: User {} tried to add transaction to Account {} owned by User {}",
                    currentSessionUserId, account.getId(), account.getUser().getId());
            throw new ValidationException("You do not have permission to add transactions to this account.");
        }

        User currentUser = userRepository.getReferenceById(currentSessionUserId);
        transaction.setUser(currentUser);

        if (request.tagIds() != null && !request.tagIds().isEmpty()) {
            transaction.setTags(new java.util.HashSet<>(loadOwnTags(request.tagIds(), currentSessionUserId)));
        }

        // An explicit exclusion choice is the user's; the category's default must not overwrite it.
        if (request.isTransactionExcluded() != null) {
            transaction.setExcludeSetByUser(true);
        }

        // A category in the request is the user's choice; without one the arrival steps (rules, engine) run once.
        if (request.categoryKey() != null) {
            categoryWriter.set(transaction, request.categoryKey(), request.subcategoryKey(), CategorySource.USER, (UUID) null);
        } else if (categoryAssigner != null) {
            // No pick: the arrival steps (rules, then the engine) run once, now.
            categoryAssigner.assignOnArrival(List.of(transaction));
        }

        reviewStatusManager.transitionTo(transaction, ReviewType.NA);

        Transaction savedTxn = transactionRepository.save(transaction);
        auditLogger.mutation("Transaction", savedTxn.getId(), "CREATE", "user:" + currentSessionUserId, "manual",
                List.of("amount", "description", "account", "date"), null, savedTxn.getAmount(), "INR");

        if (eventPublisher != null) {
            eventPublisher.publishEvent(new com.financeos.domain.transaction.autolink.TransactionsIngestedEvent(currentSessionUserId,
                    com.financeos.domain.transaction.autolink.LinkScope.of(savedTxn.getDate(), savedTxn.getDate())));
        }
        return savedTxn;
    }

    /** The given tags, which must all be the user's (unknown and foreign ids are indistinguishable). */
    private List<Tag> loadOwnTags(List<UUID> tagIds, UUID userId) {
        Set<UUID> wanted = new HashSet<>(tagIds);
        List<Tag> found = tagRepository.findAllById(List.copyOf(wanted)).stream()
                .filter(t -> t.getUser() != null && t.getUser().getId().equals(userId))
                .toList();
        if (found.size() != wanted.size()) {
            throw new com.financeos.core.exception.ResourceNotFoundException("One or more tags not found");
        }
        return found;
    }

    private Page<Transaction> queryTransactions(TransactionSearchCriteria criteria, Pageable pageable) {
        UUID userId = com.financeos.core.security.UserContext.getCurrentUserId();
        log.debug("Fetching transactions with running balance for user session: {}", userId);

        // 1. Fetch IDs and running balances with pagination
        Page<TransactionRepository.TransactionBalanceProjection> idPage = transactionRepository
                .findFiltered(userId, criteria, pageable);

        if (idPage.isEmpty()) {
            return Page.empty(pageable);
        }

        List<UUID> ids = idPage.getContent().stream()
                .map(TransactionRepository.TransactionBalanceProjection::getId)
                .toList();

        // 2. Fetch full entities with associations
        List<Transaction> transactions = transactionRepository.findAllByIdIn(ids);

        // 3. Map balances and restore order
        Map<UUID, java.math.BigDecimal> balanceMap = idPage.getContent().stream()
                .collect(Collectors.toMap(
                        TransactionRepository.TransactionBalanceProjection::getId,
                        TransactionRepository.TransactionBalanceProjection::getBalance));
        // Collectors.toMap rejects null values, so the sparse bank balance is read straight off the page.
        Map<UUID, java.math.BigDecimal> bankBalanceMap = new java.util.HashMap<>();
        idPage.getContent().forEach(p -> {
            if (p.getBankBalance() != null) {
                bankBalanceMap.put(p.getId(), p.getBankBalance());
            }
        });

        Map<UUID, Transaction> transactionById = new java.util.HashMap<>();
        for (Transaction tx : transactions) {
            transactionById.putIfAbsent(tx.getId(), tx);
        }
        List<Transaction> orderedTransactions = ids.stream()
                .map(id -> {
                    Transaction t = transactionById.get(id);
                    if (t == null) {
                        throw new IllegalStateException("Transaction not found for ID: " + id);
                    }
                    t.setBalance(balanceMap.get(id));
                    t.setBankBalance(bankBalanceMap.get(id));
                    return t;
                })
                .toList();

        return new org.springframework.data.domain.PageImpl<>(
                orderedTransactions,
                pageable,
                idPage.getTotalElements());
    }

    @Transactional(readOnly = true)
    public Page<Transaction> getAllTransactions(Pageable pageable) {
        return queryTransactions(new TransactionSearchCriteria(List.of(), null), pageable);
    }

    @Transactional(readOnly = true)
    public Page<Transaction> searchTransactions(TransactionSearchRequest request, Pageable pageable) {
        TransactionSearchCriteria criteria = new TransactionSearchCriteria(
                request.filters() != null ? request.filters() : List.of(),
                request.search());
        return queryTransactions(criteria, pageable);
    }

    /** Number of transactions matching a search: the search's total without building the page. */
    @Transactional(readOnly = true)
    public long countTransactions(TransactionSearchRequest request) {
        UUID userId = com.financeos.core.security.UserContext.getCurrentUserId();
        TransactionSearchCriteria criteria = new TransactionSearchCriteria(
                request.filters() != null ? request.filters() : List.of(),
                request.search());
        return transactionRepository.countFiltered(userId, criteria);
    }

    /**
     * Loads one transaction with the same associations the list endpoints fetch. The lookup is scoped to the
     * current user, so an unknown id and another user's id are indistinguishable (both 404).
     */
    @Transactional(readOnly = true)
    public Transaction getTransaction(UUID id) {
        UUID userId = com.financeos.core.security.UserContext.getCurrentUserId();
        return transactionRepository.findAllByIdInAndUserId(List.of(id), userId).stream()
                .findFirst()
                .orElseThrow(() -> new ResourceNotFoundException("Transaction", id));
    }

    public Transaction updateTransaction(UUID id, com.financeos.api.transaction.dto.UpdateTransactionRequest request) {
        Transaction transaction = transactionRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Transaction", id));

        // SECURITY: Verify ownership
        UUID currentSessionUserId = com.financeos.core.security.UserContext.getCurrentUserId();
        if (!transaction.getUser().getId().equals(currentSessionUserId)) {
            log.error("Security Breach Attempt: User {} tried to update Transaction {} owned by User {}",
                    currentSessionUserId, id, transaction.getUser().getId());
            throw new ValidationException("You do not have permission to update this transaction.");
        }

        if (request.reviewType() == ReviewType.NEEDS_REVIEW) {
            if (request.reviewReasons() != null && request.reviewReasons().isEmpty()) {
                throw new ValidationException("Pick at least one reason it needs review");
            }
        } else if (request.reviewReasons() != null && !request.reviewReasons().isEmpty()) {
            throw new ValidationException("Review reasons can only be set when the review type is NEEDS_REVIEW");
        }

        // Amount: required, except on a foreign charge still waiting for its rupee amount, where null keeps it unknown.
        if (request.amount() == null) {
            if (transaction.getAmount() != null) {
                throw new ValidationException("Amount is required");
            }
        } else if (request.amount().compareTo(BigDecimal.ZERO) == 0) {
            throw new ValidationException("Transaction amount cannot be zero");
        }

        BigDecimal amountBefore = transaction.getAmount();

        if (request.accountId() != null && !request.accountId().equals(transaction.getAccount().getId())) {
            Account newAccount = accountRepository.findById(request.accountId())
                    .orElseThrow(() -> new ResourceNotFoundException("Account", request.accountId()));
            if (!newAccount.getUser().getId().equals(currentSessionUserId)) {
                throw new ValidationException("You do not have permission to move transaction to this account.");
            }
            transaction.setAccount(newAccount);
            if (transaction.getCard() != null && !transaction.getCard().getAccount().getId().equals(newAccount.getId())) {
                transaction.setCard(null);
            }
        }

        if (request.cardId() != null) {
            com.financeos.domain.account.card.Card card = cardRepository.findWithCardholderById(request.cardId())
                    .orElseThrow(() -> new ResourceNotFoundException("Card", request.cardId()));
            if (!card.getAccount().getId().equals(transaction.getAccount().getId())) {
                throw new ValidationException("Card does not belong to the transaction's account");
            }
            transaction.setCard(card);
        } else {
            transaction.setCard(null);
        }

        // Update fields
        java.time.LocalDate dateBefore = transaction.getDate();
        transaction.setDate(request.date());
        transaction.setDescription(request.description());

        if (request.isTransactionUnderMonitoring() != null) {
            transaction.setTransactionUnderMonitoring(request.isTransactionUnderMonitoring());
        }
        if (transaction.isTransactionUnderMonitoring()) {
            transaction.setMonitoringReason(request.monitoringReason());
        } else {
            transaction.setMonitoringReason(null);
        }
        if (request.isTransactionExcluded() != null) {
            if (request.isTransactionExcluded() != transaction.isTransactionExcluded()) {
                // The user chose it; the category's default no longer drives it.
                transaction.setExcludeSetByUser(true);
            }
            transaction.setTransactionExcluded(request.isTransactionExcluded());
        }
        if (request.mcc() != null) {
            transaction.setMcc(request.mcc().isBlank() ? null : request.mcc());
        }
        applyRewardDetails(transaction, request.rewardDetails());
        // Capture the stored review status before any mutation so we can tell an
        // explicit status change apart from the client merely echoing the current value.
        ReviewType originalReviewType = transaction.getReviewType();

        // The user setting the date themselves settles a date the server capped from an email alert.
        if (request.date() != null && !request.date().equals(dateBefore)
                && transaction.getReviewReasons() != null
                && transaction.getReviewReasons().contains(ReviewReason.DATE_CORRECTED)) {
            reviewStatusManager.clearReason(transaction, ReviewReason.DATE_CORRECTED, ReviewType.MANUALLY_REVIEWED);
        }

        if (request.reviewType() == ReviewType.NEEDS_REVIEW && request.reviewReasons() != null) {
            reviewStatusManager.setReasons(transaction, request.reviewReasons());
        } else if (request.reviewType() != null && request.reviewType() != originalReviewType) {
            reviewStatusManager.transitionTo(transaction, request.reviewType());
        }

        // Handle amount and type (a null amount, allowed only above, leaves both as stored)
        if (request.amount() != null) {
            BigDecimal absoluteAmount = request.amount().abs();
            TransactionType type = request.amount().compareTo(BigDecimal.ZERO) >= 0 ? TransactionType.CREDIT
                    : TransactionType.DEBIT;
            if (type != transaction.getType() && obligationRefService != null && obligationRefService.hasRefs(id)) {
                throw new ValidationException(
                        "This transaction is linked to a loan/lending/dividend record; unlink it before changing its direction.");
            }
            transaction.setAmount(absoluteAmount);
            transaction.setType(type);
        }

        // Update tags (clears if null)
        if (request.tagIds() != null) {
            transaction.setTags(new java.util.HashSet<>(loadOwnTags(request.tagIds(), currentSessionUserId)));
        } else {
            transaction.setTags(new java.util.HashSet<>());
        }

        // Category: only a changed one is written (as the user's choice); editing description, amount
        // or account never re-categorises. Clearing goes through setCategory.
        if (request.categoryKey() != null
                && (!request.categoryKey().equals(transaction.getCategoryKey())
                        || !java.util.Objects.equals(request.subcategoryKey(), transaction.getSubcategoryKey()))) {
            categoryWriter.set(transaction, request.categoryKey(), request.subcategoryKey(), CategorySource.USER, (UUID) null);
        }

        Transaction saved = transactionRepository.save(transaction);
        if (auditLogger != null) {
            auditLogger.mutation("Transaction", saved.getId(), "UPDATE", "user:" + currentSessionUserId, "manual",
                    List.of("amount", "description", "date", "category", "tags"), amountBefore, saved.getAmount(), "INR");
        }
        org.hibernate.Hibernate.initialize(saved.getReviewReasons());
        org.hibernate.Hibernate.initialize(saved.getAppliedRule());
        return saved;
    }

    /** What setCategory changed: the transaction as it is now, and its category state before. */
    public record CategoryChange(Transaction transaction, String previousCategoryKey, String previousSubcategoryKey,
                                 CategorySource previousSource, UUID previousRuleId, java.time.Instant previousSetAt) {
    }

    /** A category state to put back when undoing a setCategory. */
    public record CategoryRestore(CategorySource source, UUID ruleId, java.time.Instant setAt) {
    }

    /**
     * Sets (or clears, with null keys) the category of one of the user's transactions as the user's
     * choice, or, with {@code restore}, puts back the state an undo is returning to. Returns the
     * previous state so the caller can undo this in turn.
     */
    public CategoryChange setCategory(UUID id, String categoryKey, String subcategoryKey, CategoryRestore restore) {
        UUID userId = UserContext.getCurrentUserId();
        Transaction transaction = transactionRepository.findAllByIdInAndUserId(List.of(id), userId).stream()
                .findFirst()
                .orElseThrow(() -> new ResourceNotFoundException("Transaction", id));
        String prevKey = transaction.getCategoryKey();
        String prevSub = transaction.getSubcategoryKey();
        CategorySource prevSource = transaction.getCategorySource();
        UUID prevRuleId = transaction.getAppliedRule() != null ? transaction.getAppliedRule().getId() : null;
        java.time.Instant prevSetAt = transaction.getCategorySetAt();

        if (restore == null) {
            categoryWriter.set(transaction, categoryKey, subcategoryKey, CategorySource.USER, (UUID) null);
        } else {
            categoryWriter.restore(transaction, categoryKey, subcategoryKey, restore.source(), restore.ruleId(),
                    restore.setAt());
        }
        Transaction saved = transactionRepository.save(transaction);
        org.hibernate.Hibernate.initialize(saved.getAppliedRule());
        return new CategoryChange(saved, prevKey, prevSub, prevSource, prevRuleId, prevSetAt);
    }

    /**
     * The short payee key a "do the same next time" rule would match for this transaction: the counterparty name
     * the Sort them grouping uses (same text, same analyser), upper-cased like a Sort them rule's pattern; null when none.
     */
    public String ruleKeyOf(Transaction t) {
        if (categoryAssigner == null) {
            return null;
        }
        String text = t.getSourcedDescription() != null && !t.getSourcedDescription().isBlank()
                ? t.getSourcedDescription() : t.getDescription();
        if (text == null || text.isBlank()) {
            return null;
        }
        com.financeos.domain.categorization.builtin.BuiltinMatch m = categoryAssigner.analyse(
                com.financeos.domain.categorization.CategoryAssigner.payeeText(text, t.getSource()), t.getType(), null, t.getMcc());
        String name = m == null ? null : m.counterpartyName();
        return name == null || name.isBlank() ? null : name.trim().toUpperCase(java.util.Locale.ROOT);
    }

    public void deleteTransaction(UUID id) {
        Transaction transaction = transactionRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Transaction", id));

        // SECURITY: Verify ownership
        UUID currentSessionUserId = com.financeos.core.security.UserContext.getCurrentUserId();
        if (!transaction.getUser().getId().equals(currentSessionUserId)) {
            log.error("Security Breach Attempt: User {} tried to delete Transaction {} owned by User {}",
                    currentSessionUserId, id, transaction.getUser().getId());
            throw new ValidationException("You do not have permission to delete this transaction.");
        }

        if (transactionLinkService != null) {
            transactionLinkService.autoDissolveLinksForDeletedTransactions(List.of(id));
        }
        logOrphanedObligationRefs(List.of(id));
        if (auditLogger != null) {
            auditLogger.mutation("Transaction", id, "DELETE", "user:" + currentSessionUserId, "manual",
                    List.of("amount", "description"), transaction.getAmount(), null, "INR");
        }
        transactionRepository.delete(transaction);
    }

    /**
     * Loan/lending FKs are ON DELETE SET NULL: the referencing row survives, unlinked. Deleting is
     * allowed (a duplicate bank row is a legitimate delete) but must be observable.
     */
    private void logOrphanedObligationRefs(java.util.Collection<UUID> deletedIds) {
        if (obligationRefService == null || deletedIds == null || deletedIds.isEmpty()) {
            return;
        }
        var refMap = obligationRefService.refsFor(deletedIds);
        refMap.forEach((txnId, refs) -> refs.forEach(ref -> log.info(
                "Obligation ref orphaned by transaction delete: txnId={}, kind={}, refId={}", txnId, ref.kind(), ref.id(),
                net.logstash.logback.argument.StructuredArguments.keyValue("event",
                        com.financeos.core.observability.Events.OBLIGATION_REF_ORPHANED),
                net.logstash.logback.argument.StructuredArguments.keyValue("txnId", String.valueOf(txnId)),
                net.logstash.logback.argument.StructuredArguments.keyValue("kind", String.valueOf(ref.kind())),
                net.logstash.logback.argument.StructuredArguments.keyValue("refId", String.valueOf(ref.id())),
                net.logstash.logback.argument.StructuredArguments.keyValue("parentId", String.valueOf(ref.parentId())))));
    }

    @Transactional
    public com.financeos.api.transaction.dto.BatchReviewResponse batchReview(List<UUID> transactionIds, ReviewType reviewType, List<ReviewReason> reviewReasons) {
        if (transactionIds == null || transactionIds.isEmpty()) {
            return new com.financeos.api.transaction.dto.BatchReviewResponse(List.of(), List.of(), List.of(), List.of());
        }
        if (transactionIds.size() > 500) {
            throw new ValidationException("Transaction IDs batch cannot exceed 500");
        }

        // Validate reasons for clearing types
        if (reviewType == ReviewType.MANUALLY_REVIEWED || reviewType == ReviewType.AUTO_REVIEWED || reviewType == ReviewType.NA) {
            if (reviewReasons == null || reviewReasons.isEmpty()) {
                throw new ValidationException("Review reasons must not be empty when transitioning to a cleared review state.");
            }
        }

        UUID currentSessionUserId = UserContext.getCurrentUserId();
        List<Transaction> fetched = transactionRepository.findAllByIdIn(transactionIds);
        Map<UUID, Transaction> map = fetched.stream()
                .collect(Collectors.toMap(Transaction::getId, t -> t, (a, b) -> a));

        List<String> succeededIds = new ArrayList<>();
        List<String> skippedIds = new ArrayList<>();
        List<com.financeos.api.transaction.dto.BatchFailure> failures = new ArrayList<>();
        List<Transaction> toSave = new ArrayList<>();

        boolean clearing = reviewType == ReviewType.MANUALLY_REVIEWED || reviewType == ReviewType.AUTO_REVIEWED || reviewType == ReviewType.NA;
        // Prior state of every row, taken before anything mutates.
        Map<UUID, CategorizationService.ClearedTransaction> prior = new HashMap<>();
        if (clearing) {
            for (Transaction t : fetched) {
                if (t.getUser() != null && t.getUser().getId().equals(currentSessionUserId)) {
                    prior.put(t.getId(), new CategorizationService.ClearedTransaction(t.getId(), t.getReviewType(),
                            t.getReviewReasons() == null ? new HashSet<>() : new HashSet<>(t.getReviewReasons()),
                            t.getReviewedAt(), null));
                }
            }
        }

        for (UUID id : transactionIds) {
            Transaction transaction = map.get(id);
            if (transaction == null) {
                failures.add(new com.financeos.api.transaction.dto.BatchFailure(id.toString(), "NOT_FOUND"));
                continue;
            }

            if (transaction.getUser() == null || !transaction.getUser().getId().equals(currentSessionUserId)) {
                failures.add(new com.financeos.api.transaction.dto.BatchFailure(id.toString(), "NOT_OWNED"));
                continue;
            }

            if (reviewType == ReviewType.MANUALLY_REVIEWED || reviewType == ReviewType.AUTO_REVIEWED || reviewType == ReviewType.NA) {
                boolean hasAny = false;
                if (transaction.getReviewReasons() != null) {
                    for (ReviewReason r : reviewReasons) {
                        if (transaction.getReviewReasons().contains(r)) {
                            hasAny = true;
                            break;
                        }
                    }
                }
                if (!hasAny) {
                    skippedIds.add(id.toString());
                    continue;
                }

                for (ReviewReason r : reviewReasons) {
                    reviewStatusManager.clearReason(transaction, r, reviewType);
                }
            } else if (reviewType == ReviewType.NEEDS_REVIEW && reviewReasons != null && !reviewReasons.isEmpty()) {
                // Re-entering review (e.g. undoing an approve): put the given reasons back
                for (ReviewReason r : reviewReasons) {
                    reviewStatusManager.addReason(transaction, r);
                }
            } else {
                reviewStatusManager.transitionTo(transaction, reviewType);
            }

            toSave.add(transaction);
            succeededIds.add(id.toString());
        }

        if (!toSave.isEmpty()) {
            // Flush so @PreUpdate has stamped updatedAt on every save of this request; those final stamps go to undo.
            transactionRepository.saveAll(toSave);
            transactionRepository.flush();
        }

        List<CategorizationService.ClearedTransaction> approvedTransactions = new ArrayList<>();
        if (clearing) {
            for (Transaction t : toSave) {
                CategorizationService.ClearedTransaction p = prior.get(t.getId());
                approvedTransactions.add(new CategorizationService.ClearedTransaction(t.getId(), p.previousReviewType(),
                        p.previousReviewReasons(), p.previousReviewedAt(),
                        t.getUpdatedAt() == null ? null : t.getUpdatedAt().truncatedTo(java.time.temporal.ChronoUnit.MICROS)));
            }
        }

        return new com.financeos.api.transaction.dto.BatchReviewResponse(succeededIds, skippedIds, failures, approvedTransactions);
    }

    /** Undo of a clearing batchReview, all or nothing; see {@link CategorizationService#undoApprove}. */
    @Transactional
    public com.financeos.api.transaction.dto.UndoApproveResponse undoApprove(com.financeos.api.transaction.dto.UndoApproveRequest request) {
        List<CategorizationService.ClearedTransaction> approved = request.approved() == null ? List.of() : request.approved();
        CategorizationService.UndoApproveResult result = categorizationService.undoApprove(approved, UserContext.getCurrentUserId());
        return new com.financeos.api.transaction.dto.UndoApproveResponse(result.restoredTransactionIds(), result.skippedTransactionIds());
    }

    @Transactional
    public com.financeos.api.transaction.dto.BatchDeleteResponse batchDelete(List<UUID> transactionIds) {
        if (transactionIds == null || transactionIds.isEmpty()) {
            return new com.financeos.api.transaction.dto.BatchDeleteResponse(List.of(), List.of());
        }
        if (transactionIds.size() > 500) {
            throw new ValidationException("Transaction IDs batch cannot exceed 500");
        }

        UUID currentSessionUserId = UserContext.getCurrentUserId();
        List<Transaction> fetched = transactionRepository.findAllByIdIn(transactionIds);
        Map<UUID, Transaction> map = fetched.stream()
                .collect(Collectors.toMap(Transaction::getId, t -> t, (a, b) -> a));

        List<String> succeededIds = new ArrayList<>();
        List<com.financeos.api.transaction.dto.BatchFailure> failures = new ArrayList<>();
        List<UUID> toDeleteIds = new ArrayList<>();

        for (UUID id : transactionIds) {
            Transaction transaction = map.get(id);
            if (transaction == null) {
                failures.add(new com.financeos.api.transaction.dto.BatchFailure(id.toString(), "NOT_FOUND"));
            } else if (transaction.getUser() == null || !transaction.getUser().getId().equals(currentSessionUserId)) {
                failures.add(new com.financeos.api.transaction.dto.BatchFailure(id.toString(), "NOT_OWNED"));
            } else {
                toDeleteIds.add(id);
                succeededIds.add(id.toString());
            }
        }

        if (!toDeleteIds.isEmpty()) {
            if (transactionLinkService != null) {
                transactionLinkService.autoDissolveLinksForDeletedTransactions(toDeleteIds);
            }
            logOrphanedObligationRefs(toDeleteIds);
            transactionRepository.deleteAllByIdInBatch(toDeleteIds);
        }

        return new com.financeos.api.transaction.dto.BatchDeleteResponse(succeededIds, failures);
    }

    @Transactional
    public MergeTransactionsResponse mergeTransactions(UUID keepId, UUID deleteId) {
        if (keepId == null || deleteId == null) {
            throw new ValidationException("keepId and deleteId must not be null");
        }
        if (keepId.equals(deleteId)) {
            throw new ValidationException("Cannot merge a transaction with itself");
        }

        Transaction kept = transactionRepository.findById(keepId)
                .orElseThrow(() -> new ResourceNotFoundException("Transaction", keepId));
        Transaction deleted = transactionRepository.findById(deleteId)
                .orElseThrow(() -> new ResourceNotFoundException("Transaction", deleteId));

        UUID currentSessionUserId = UserContext.getCurrentUserId();
        if (kept.getUser() == null || !kept.getUser().getId().equals(currentSessionUserId)
                || deleted.getUser() == null || !deleted.getUser().getId().equals(currentSessionUserId)) {
            log.error("Security Breach Attempt: User {} tried to merge transactions {} and {}",
                    currentSessionUserId, keepId, deleteId);
            throw new ValidationException("You do not have permission to merge these transactions.");
        }

        if (!kept.getAccount().getId().equals(deleted.getAccount().getId())) {
            throw new ValidationException("Cannot merge transactions from different accounts.");
        }
        if (obligationRefService != null) {
            String incompatible = obligationRefService.checkMergeCompatibility(kept, deleted);
            if (incompatible != null) {
                throw new ValidationException(incompatible);
            }
        }

        return doMerge(kept, deleted, "user:" + currentSessionUserId, false);
    }

    /**
     * Folds an alert or manual row into the statement row that covers the same payment, for the
     * duplicate reconcile on statement import (a background job, so no session user). The statement row
     * is kept; the absorbed row's user-chosen category wins over an automatic one. Returns false, and
     * changes nothing, when the rows cannot be merged (different accounts, incompatible loan references).
     */
    public boolean mergeStatementDuplicate(UUID keepId, UUID deleteId) {
        Transaction kept = transactionRepository.findById(keepId).orElse(null);
        Transaction deleted = transactionRepository.findById(deleteId).orElse(null);
        if (kept == null || deleted == null || keepId.equals(deleteId)) {
            return false;
        }
        if (kept.getAccount() == null || deleted.getAccount() == null
                || !kept.getAccount().getId().equals(deleted.getAccount().getId())) {
            return false;
        }
        if (obligationRefService != null && obligationRefService.checkMergeCompatibility(kept, deleted) != null) {
            return false;
        }
        if (deleted.getCategorySource() == CategorySource.USER && deleted.getCategoryKey() != null) {
            kept.setCategoryKey(deleted.getCategoryKey());
            kept.setSubcategoryKey(deleted.getSubcategoryKey());
            kept.setCategorySource(deleted.getCategorySource());
            kept.setCategorySetAt(deleted.getCategorySetAt());
            kept.setAppliedRule(deleted.getAppliedRule());
        }
        doMerge(kept, deleted, "system:statement-duplicate", true);
        return true;
    }

    private MergeTransactionsResponse doMerge(Transaction kept, Transaction deleted, String actor, boolean system) {
        UUID keepId = kept.getId();
        UUID deleteId = deleted.getId();

        // --- CARRY-OVER ---
        if (system) {
            // Only the system merge carries these: the user's own exclusion and the alert's mail id must survive the absorb.
            if (deleted.isTransactionExcluded()) {
                kept.setTransactionExcluded(true);
            }
            if (kept.getSourceMessageId() == null && deleted.getSourceMessageId() != null) {
                String messageId = deleted.getSourceMessageId();
                // Unique per user: free the id on the absorbed row before the kept row takes it.
                deleted.setSourceMessageId(null);
                transactionRepository.saveAndFlush(deleted);
                kept.setSourceMessageId(messageId);
            }
        }
        if (kept.getTags().isEmpty() && !deleted.getTags().isEmpty()) {
            Set<Tag> deletedTags = deleted.getTags().stream()
                    .map(TransactionTag::getTag)
                    .collect(Collectors.toSet());
            kept.setTags(deletedTags);
        }
        if (kept.getCategoryKey() == null && deleted.getCategoryKey() != null) {
            kept.setCategoryKey(deleted.getCategoryKey());
            kept.setSubcategoryKey(deleted.getSubcategoryKey());
            kept.setCategorySource(deleted.getCategorySource());
            kept.setCategorySetAt(deleted.getCategorySetAt());
            kept.setAppliedRule(deleted.getAppliedRule());
        }

        if (kept.getChannel() == null && deleted.getChannel() != null) {
            kept.setChannel(deleted.getChannel());
        }
        // A foreign charge waiting for its statement takes the other row's rupee amount, and a rupee row takes the
        // other row's foreign amount and currency.
        if (kept.getAmount() == null && deleted.getAmount() != null) {
            kept.setAmount(deleted.getAmount());
        }
        if (kept.getOriginalCurrency() == null && deleted.getOriginalCurrency() != null) {
            kept.setOriginalAmount(deleted.getOriginalAmount());
            kept.setOriginalCurrency(deleted.getOriginalCurrency());
        }
        if ((kept.getIsEmi() == null || !kept.getIsEmi()) && Boolean.TRUE.equals(deleted.getIsEmi())) {
            kept.setIsEmi(true);
        }
        if ((kept.getIsInternational() == null || !kept.getIsInternational()) && Boolean.TRUE.equals(deleted.getIsInternational())) {
            kept.setIsInternational(true);
        }
        if (kept.getConvenienceFee() == null && deleted.getConvenienceFee() != null) {
            kept.setConvenienceFee(deleted.getConvenienceFee());
        }
        if (kept.getInstantDiscount() == null && deleted.getInstantDiscount() != null) {
            kept.setInstantDiscount(deleted.getInstantDiscount());
        }
        if (kept.getSettlementDate() == null && deleted.getSettlementDate() != null) {
            kept.setSettlementDate(deleted.getSettlementDate());
        }
        if (deleted.isTransactionUnderMonitoring()) {
            kept.setTransactionUnderMonitoring(true);
        }
        if ((kept.getMonitoringReason() == null || kept.getMonitoringReason().isBlank())
                && deleted.getMonitoringReason() != null && !deleted.getMonitoringReason().isBlank()) {
            kept.setMonitoringReason(deleted.getMonitoringReason());
        }
        if ((kept.getDescription() == null || kept.getDescription().isBlank())
                && deleted.getDescription() != null && !deleted.getDescription().isBlank()) {
            kept.setDescription(deleted.getDescription());
        }
        if ((kept.getSourcedDescription() == null || kept.getSourcedDescription().isBlank())
                && deleted.getSourcedDescription() != null && !deleted.getSourcedDescription().isBlank()) {
            kept.setSourcedDescription(deleted.getSourcedDescription());
        }
        if (kept.getMcc() == null && deleted.getMcc() != null) {
            kept.setMcc(deleted.getMcc());
        }
        if (kept.getCard() == null && deleted.getCard() != null) {
            kept.setCard(deleted.getCard());
        }

        // --- TRANSACTION LINKS RE-POINTING ---
        if (transactionLinkRepository != null) {
            List<UUID> affectedLinkIds = transactionLinkRepository.findLinkIdsByMemberTransactionIds(List.of(deleteId));
            if (!affectedLinkIds.isEmpty()) {
                List<TransactionLink> affectedLinks = transactionLinkRepository.findWithMembersByIdIn(affectedLinkIds);
                for (TransactionLink link : affectedLinks) {
                    boolean keptIsMember = link.getMembers().stream()
                            .anyMatch(m -> m.getTransaction().getId().equals(keepId));

                    Optional<TransactionLinkMember> deletedMemberOpt = link.getMembers().stream()
                            .filter(m -> m.getTransaction().getId().equals(deleteId))
                            .findFirst();

                    boolean deletedWasAnchor = deletedMemberOpt.map(TransactionLinkMember::isAnchor).orElse(false);

                    link.getMembers().removeIf(m -> m.getTransaction().getId().equals(deleteId));

                    if (keptIsMember) {
                        dissolveOrSaveLink(link);
                    } else {
                        Optional<TransactionLink> existingKeptLink = transactionLinkRepository.findByMembers_Transaction_Id(keepId);
                        if (existingKeptLink.isPresent()) {
                            dissolveOrSaveLink(link);
                        } else {
                            TransactionLinkMember newMember = new TransactionLinkMember(link, kept, deletedWasAnchor);
                            link.getMembers().add(newMember);
                            transactionLinkRepository.save(link);
                        }
                    }
                }
            }
        }

        // --- STATEMENT TRANSACTIONS RE-POINTING ---
        if (statementTransactionRepository != null) {
            List<StatementTransaction> deletedStRows = statementTransactionRepository.findByIdTransactionId(deleteId);
            for (StatementTransaction st : deletedStRows) {
                UUID stmtId = st.getId().getStatementId();
                statementTransactionRepository.delete(st);
                statementTransactionRepository.flush();

                boolean keptAlreadyHasRow = statementTransactionRepository
                        .existsById(new StatementTransactionId(stmtId, keepId));
                if (!keptAlreadyHasRow) {
                    StatementTransaction newSt = new StatementTransaction(
                            stmtId, keepId, st.getLineIndex(), st.getBalanceAfter(), st.getChainValid());
                    statementTransactionRepository.save(newSt);
                }
            }
        }

        // --- LOAN / LENDING FK RE-POINTING ---
        // Direct FKs (lendings, loan_payments, loan_events, loan_charges) are ON DELETE SET NULL, so
        // they must be moved onto the kept transaction BEFORE the absorbed row is deleted.
        if (obligationRefService != null) {
            List<String> moved = obligationRefService.repoint(deleted, kept);
            if (!moved.isEmpty()) {
                log.info("Obligation refs re-pointed by merge: from={}, to={}, refs={}", deleteId, keepId, moved,
                        net.logstash.logback.argument.StructuredArguments.keyValue("event",
                                com.financeos.core.observability.Events.OBLIGATION_REF_REPOINTED),
                        net.logstash.logback.argument.StructuredArguments.keyValue("fromTxnId", String.valueOf(deleteId)),
                        net.logstash.logback.argument.StructuredArguments.keyValue("toTxnId", String.valueOf(keepId)),
                        net.logstash.logback.argument.StructuredArguments.keyValue("count", moved.size()));
                if (auditLogger != null) {
                    auditLogger.mutation("Transaction", keepId, "OBLIGATION_REFS_REPOINTED", actor,
                            "manual", moved, null, null, "INR");
                }
            }
        }

        // --- HARD-DELETE DELETED TRANSACTION ---
        if (auditLogger != null) {
            auditLogger.mutation("Transaction", deleteId, "DELETE_MERGED", actor, "manual",
                    List.of("mergedInto:" + keepId), deleted.getAmount(), null, "INR");
        }
        transactionRepository.delete(deleted);

        // --- REVIEW REASONS CLEARING ON KEPT ---
        // Only touch review state when there is actually something to clear, so a kept
        // transaction that is already NA/AUTO_REVIEWED is not re-stamped MANUALLY_REVIEWED.
        if (system) {
            // A system merge never stamps the kept row manually reviewed and keeps reasons from other sources:
            // only the duplicate flag tied to this pair goes, and the row is auto-reviewed if nothing else remains.
            if (kept.getReviewReasons() != null && kept.getReviewReasons().contains(ReviewReason.DUPLICATE_SUSPECT)) {
                reviewStatusManager.clearReason(kept, ReviewReason.DUPLICATE_SUSPECT, ReviewType.AUTO_REVIEWED);
            }
        } else {
            boolean hasClearableReason = kept.getReviewReasons() != null
                    && (kept.getReviewReasons().contains(ReviewReason.UNRECONCILED)
                            || kept.getReviewReasons().contains(ReviewReason.DUPLICATE_SUSPECT));
            if (hasClearableReason) {
                reviewStatusManager.clearReason(kept, ReviewReason.UNRECONCILED, ReviewType.MANUALLY_REVIEWED);
                reviewStatusManager.clearReason(kept, ReviewReason.DUPLICATE_SUSPECT, ReviewType.MANUALLY_REVIEWED);
            }
        }

        Transaction savedKept = transactionRepository.save(kept);
        org.hibernate.Hibernate.initialize(savedKept.getReviewReasons());

        return new MergeTransactionsResponse(savedKept.getId(), savedKept.getReviewType(), savedKept.getReviewReasons());
    }

    private void dissolveOrSaveLink(TransactionLink link) {
        List<TransactionLinkMember> remainingMembers = new ArrayList<>(link.getMembers());
        boolean hasAnchor = remainingMembers.stream().anyMatch(TransactionLinkMember::isAnchor);
        long counterpartCount = remainingMembers.stream().filter(m -> !m.isAnchor()).count();
        int remainingCount = remainingMembers.size();

        boolean shouldDissolve = (remainingCount < 2) || !hasAnchor || (counterpartCount < 1);
        if (shouldDissolve) {
            transactionLinkRepository.delete(link);
        } else {
            transactionLinkRepository.save(link);
        }
    }

    @Transactional
    public com.financeos.api.transaction.dto.BulkReattributeResponse bulkReattributeCard(
            com.financeos.api.transaction.dto.BulkReattributeCardRequest request) {
        UUID currentSessionUserId = com.financeos.core.security.UserContext.getCurrentUserId();
        Account account = accountRepository.findById(request.accountId())
                .orElseThrow(() -> new ResourceNotFoundException("Account", request.accountId()));

        if (!account.getUser().getId().equals(currentSessionUserId)) {
            throw new ValidationException("You do not have permission to modify this account's transactions.");
        }

        com.financeos.domain.account.card.Card targetCard = null;
        if (request.cardId() != null) {
            targetCard = cardRepository.findById(request.cardId())
                    .orElseThrow(() -> new ResourceNotFoundException("Card", request.cardId()));
            if (!targetCard.getAccount().getId().equals(account.getId())) {
                throw new ValidationException("Target card does not belong to the specified account.");
            }
        }

        if (request.currentCardId() != null) {
            com.financeos.domain.account.card.Card currentCard = cardRepository.findById(request.currentCardId())
                    .orElseThrow(() -> new ResourceNotFoundException("Card", request.currentCardId()));
            if (!currentCard.getAccount().getId().equals(account.getId())) {
                throw new ValidationException("Current card filter does not belong to the specified account.");
            }
        }

        List<Transaction> txns = transactionRepository.findForBulkReattribute(
                currentSessionUserId,
                account.getId(),
                request.from(),
                request.to(),
                request.currentCardId()
        );

        for (Transaction txn : txns) {
            txn.setCard(targetCard);
        }
        transactionRepository.saveAll(txns);

        return new com.financeos.api.transaction.dto.BulkReattributeResponse(txns.size());
    }
}


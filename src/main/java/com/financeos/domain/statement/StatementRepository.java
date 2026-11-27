package com.financeos.domain.statement;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface StatementRepository extends JpaRepository<Statement, UUID> {

    boolean existsByAccountIdAndPeriodStartAndPeriodEnd(UUID accountId, LocalDate periodStart, LocalDate periodEnd);

    boolean existsByAccountIdAndFileSha256(UUID accountId, String fileSha256);

    /** Ids of the account's statements read from this file that have no stored original file yet. */
    @Query("SELECT s.id FROM Statement s WHERE s.account.id = :accountId AND s.fileSha256 = :sha AND s.fileId IS NULL")
    List<UUID> findIdsByAccountIdAndFileSha256WithoutFile(@Param("accountId") UUID accountId, @Param("sha") String fileSha256);

    /** One back-fill candidate: ids and the Gmail message/hash only, no entity graph. */
    interface FileBackfillCandidate {
        String getId();
        String getUserId();
        String getAccountId();
        String getSourceRef();
        String getFileSha256();
    }

    /**
     * Gmail statements still without a stored file that the back-fill has not tried, or tried with a retryable outcome
     * (NO_CONNECTION, ERROR, STORE_UNAVAILABLE) before {@code retryBefore}. Final outcomes are never selected. Oldest first, interleaved
     * across users (each user's oldest, then each user's second oldest, ...) so one user never takes the whole batch.
     */
    @Query(value = "SELECT id AS id, user_id AS userId, account_id AS accountId, source_ref AS sourceRef, file_sha256 AS fileSha256 FROM ("
            + "SELECT id, user_id, account_id, source_ref, file_sha256, created_at, "
            + "ROW_NUMBER() OVER (PARTITION BY user_id ORDER BY created_at, id) AS rn FROM statements "
            + "WHERE source = 'gmail' AND file_id IS NULL AND source_ref IS NOT NULL AND file_sha256 IS NOT NULL "
            + "AND (file_backfill_at IS NULL OR (file_backfill_outcome IN ('NO_CONNECTION', 'ERROR', 'STORE_UNAVAILABLE') AND file_backfill_at < :retryBefore))) "
            + "ORDER BY rn, created_at, id FETCH FIRST :batch ROWS ONLY", nativeQuery = true)
    List<FileBackfillCandidate> findFileBackfillCandidates(@Param("batch") int batch, @Param("retryBefore") java.time.Instant retryBefore);

    /** Date of the earliest transaction currently linked to the statement; null when none is linked. */
    @Query("SELECT MIN(t.date) FROM StatementTransaction st, Transaction t WHERE st.id.statementId = :statementId AND t.id = st.id.transactionId")
    java.time.LocalDate findEarliestLinkedDate(@Param("statementId") UUID statementId);

    /** One re-read candidate: ids and the file hash only, no entity graph. */
    interface ReparseCandidate {
        String getId();
        String getUserId();
        String getAccountId();
        String getFileId();
        String getFileSha256();
        /** The statement's source ({@code gmail}, {@code file_upload}). */
        String getSource();
        String getReparseOutcome();
        String getReparseSummary();
    }

    /**
     * What the re-read job picks, interleaved across users, oldest first: statements with a stored file and
     * (1) a stored parse older than {@code current} not yet examined at that version; or (2) examined at that version
     * with ERROR or an IN_PROGRESS stamp that was never settled, at or before {@code retryBefore}, fewer than
     * {@code maxAttempts} times; or (3) when {@code applyOn} is 1, whose recorded outcome at that version is WOULD_CHANGE
     * (switching apply on applies recorded differences without a parser bump); or (4) a gmail statement stamped
     * WOULD_CHANGE at that version with addRows above 0 and no {@code dropped=} in its summary: recorded before the job
     * applied the Gmail ingest watermark, so re-examined once (the re-examination always writes {@code dropped=} or
     * another outcome). Column-mapped imports (statement_type TABLE_IMPORT) are never picked: no statement reader opens them.
     */
    @Query(value = "SELECT id AS id, user_id AS userId, account_id AS accountId, file_id AS fileId, file_sha256 AS fileSha256, "
            + "source AS source, reparse_outcome AS reparseOutcome, reparse_summary AS reparseSummary FROM ("
            + "SELECT id, user_id, account_id, file_id, file_sha256, source, reparse_outcome, reparse_summary, created_at, "
            + "ROW_NUMBER() OVER (PARTITION BY user_id ORDER BY created_at, id) AS rn FROM statements "
            + "WHERE file_id IS NOT NULL AND NVL(statement_type, ' ') <> 'TABLE_IMPORT' AND ("
            + "(NVL(parser_version, 0) < :current AND NVL(reparse_version, 0) < :current) "
            + "OR (NVL(parser_version, 0) < :current AND reparse_version = :current AND reparse_outcome IN ('ERROR', 'IN_PROGRESS') "
            + "AND reparse_at <= :retryBefore AND NVL(reparse_attempts, 0) < :maxAttempts) "
            + "OR (:applyOn = 1 AND reparse_version = :current AND reparse_outcome = 'WOULD_CHANGE') "
            + "OR (reparse_version = :current AND reparse_outcome = 'WOULD_CHANGE' AND source = 'gmail' "
            + "AND reparse_summary LIKE '%addRows=%' AND reparse_summary NOT LIKE '%addRows=0%' "
            + "AND reparse_summary NOT LIKE '%dropped=%'))) "
            + "ORDER BY rn, created_at, id FETCH FIRST :batch ROWS ONLY", nativeQuery = true)
    List<ReparseCandidate> findReparseCandidates(@Param("batch") int batch, @Param("current") int current,
                                                 @Param("retryBefore") java.time.Instant retryBefore,
                                                 @Param("maxAttempts") int maxAttempts, @Param("applyOn") int applyOn);

    /**
     * Makes the user's locked statements (PARSE_FAILED, summary LOCKED or LOCKED:cap) selectable again by clearing their
     * re-read stamp: called when a statement password is saved or changed, since the schedule no longer retries them.
     */
    @org.springframework.data.jpa.repository.Modifying
    @Query("UPDATE Statement s SET s.reparseVersion = NULL, s.reparseAttempts = NULL, s.reparseAt = NULL, "
            + "s.reparseOutcome = NULL, s.reparseSummary = NULL "
            + "WHERE s.user.id = :userId AND s.reparseOutcome = 'PARSE_FAILED' AND s.reparseSummary IN ('LOCKED', 'LOCKED:cap')")
    int clearLockedReparse(@Param("userId") UUID userId);

    /**
     * Parks a statement before the job examines it (so one that kills the JVM is not picked first again): version,
     * IN_PROGRESS, now, and the attempt count at this version (1 when the version rose). Not when stamped by a later version.
     */
    @org.springframework.data.jpa.repository.Modifying
    @Query("UPDATE Statement s SET s.reparseAttempts = CASE WHEN s.reparseVersion = :version THEN COALESCE(s.reparseAttempts, 0) + 1 ELSE 1 END, "
            + "s.reparseVersion = :version, s.reparseAt = :at, s.reparseOutcome = 'IN_PROGRESS', s.reparseSummary = NULL "
            + "WHERE s.id = :id AND (s.reparseVersion IS NULL OR s.reparseVersion <= :version)")
    int markReparseStarted(@Param("id") UUID id, @Param("version") int version, @Param("at") java.time.Instant at);

    /**
     * Stamps the outcome of a re-read without loading the statement; only over nothing, an older version's stamp, or
     * this version's own IN_PROGRESS / WOULD_CHANGE (a settled outcome is never overwritten), touching nothing but the reparse columns.
     */
    @org.springframework.data.jpa.repository.Modifying
    @Query("UPDATE Statement s SET s.reparseVersion = :version, s.reparseAt = :at, s.reparseOutcome = :outcome, s.reparseSummary = :summary "
            + "WHERE s.id = :id AND (s.reparseVersion IS NULL OR s.reparseVersion < :version "
            + "OR (s.reparseVersion = :version AND s.reparseOutcome IN ('IN_PROGRESS', 'WOULD_CHANGE')))")
    int markReparse(@Param("id") UUID id, @Param("version") int version, @Param("at") java.time.Instant at,
                    @Param("outcome") String outcome, @Param("summary") String summary);

    /** The statement's data provably equals what parser {@code version} reads: records that, never lowering a version. */
    @org.springframework.data.jpa.repository.Modifying
    @Query("UPDATE Statement s SET s.parserVersion = :version, s.parseRecordedAt = :at "
            + "WHERE s.id = :id AND (s.parserVersion IS NULL OR s.parserVersion < :version)")
    int markParsedAtVersion(@Param("id") UUID id, @Param("version") int version, @Param("at") java.time.Instant at);

    @Query("SELECT s.fileId FROM Statement s WHERE s.id = :id")
    Optional<UUID> findFileIdById(@Param("id") UUID id);

    /**
     * Stamps a back-fill attempt without loading the statement. Only a statement never stamped, or stamped with a
     * retryable outcome, is updated: a final outcome (or a second node's stamp of one) is never overwritten.
     */
    @org.springframework.data.jpa.repository.Modifying
    @Query("UPDATE Statement s SET s.fileBackfillAt = :at, s.fileBackfillOutcome = :outcome WHERE s.id = :id AND (s.fileBackfillAt IS NULL OR s.fileBackfillOutcome IN ('NO_CONNECTION', 'ERROR', 'STORE_UNAVAILABLE'))")
    int markFileBackfill(@Param("id") UUID id, @Param("at") java.time.Instant at, @Param("outcome") String outcome);

    /** Re-upload gap fill: the account's statements of the same file / the same period end. */
    @Query("SELECT s FROM Statement s LEFT JOIN FETCH s.creditCardDetails WHERE s.account.id = :accountId AND s.fileSha256 = :sha ORDER BY s.createdAt ASC")
    List<Statement> findByAccountIdAndFileSha256(@Param("accountId") UUID accountId, @Param("sha") String fileSha256);

    @Query("SELECT s FROM Statement s LEFT JOIN FETCH s.creditCardDetails WHERE s.account.id = :accountId AND s.periodEnd = :periodEnd ORDER BY s.createdAt ASC")
    List<Statement> findByAccountIdAndPeriodEnd(@Param("accountId") UUID accountId, @Param("periodEnd") LocalDate periodEnd);

    /** Re-upload refresh: the account's live (non-rejected) statements ending on or after the date, card details fetched, oldest first. */
    @Query("SELECT s FROM Statement s LEFT JOIN FETCH s.creditCardDetails WHERE s.account.id = :accountId AND s.periodEnd >= :from "
           + "AND (s.verdict IS NULL OR s.verdict <> com.financeos.domain.statement.StatementVerdict.REJECTED) ORDER BY s.createdAt ASC")
    List<Statement> findLiveByAccountIdEndingOnOrAfter(@Param("accountId") UUID accountId, @Param("from") LocalDate from);

    /** The account's live statement with exactly this period that has no stored original file (at most one: unique period key). */
    @Query("SELECT s FROM Statement s LEFT JOIN FETCH s.creditCardDetails WHERE s.account.id = :accountId AND s.periodStart = :periodStart "
           + "AND s.periodEnd = :periodEnd AND s.fileId IS NULL "
           + "AND (s.verdict IS NULL OR s.verdict <> com.financeos.domain.statement.StatementVerdict.REJECTED)")
    Optional<Statement> findLiveWithoutFileByAccountIdAndPeriod(@Param("accountId") UUID accountId,
            @Param("periodStart") LocalDate periodStart, @Param("periodEnd") LocalDate periodEnd);

    /** Sets the stored file and its hash only while the statement still has no file; 1 when it did. */
    @org.springframework.data.jpa.repository.Modifying
    @Query("UPDATE Statement s SET s.fileId = :fileId, s.fileSha256 = :sha256 WHERE s.id = :id AND s.fileId IS NULL")
    int setFileAndShaIfMissing(@Param("id") UUID id, @Param("fileId") UUID fileId, @Param("sha256") String sha256);

    /** The statement only when it belongs to this account — the caller has already proven the account is theirs. */
    Optional<Statement> findByIdAndAccount_Id(UUID id, UUID accountId);

    @Query("SELECT MAX(s.periodEnd) FROM Statement s WHERE s.account.id = :accountId")
    LocalDate findLatestPeriodEnd(@Param("accountId") UUID accountId);

    @EntityGraph(attributePaths = {"creditCardDetails"})
    @Query("SELECT s FROM Statement s WHERE s.account.id = :accountId ORDER BY s.periodEnd DESC NULLS LAST, s.createdAt DESC")
    List<Statement> findByAccountIdOrderByPeriodEndDescNullsLast(@Param("accountId") UUID accountId);

    /** Statements of several accounts in the same order as the single-account query, credit-card details fetched with them. */
    @EntityGraph(attributePaths = {"creditCardDetails"})
    @Query("SELECT s FROM Statement s WHERE s.account.id IN :accountIds ORDER BY s.periodEnd DESC NULLS LAST, s.createdAt DESC")
    List<Statement> findByAccountIdInOrderByPeriodEndDescNullsLast(@Param("accountIds") java.util.Collection<UUID> accountIds);

    @EntityGraph(attributePaths = {"creditCardDetails"})
    List<Statement> findByAccountIdOrderByPeriodEndAsc(UUID accountId);

    /** Statements whose review digest has not run yet, ingested inside [from, to] (old enough to be fully linked, new enough to matter). */
    @Query("SELECT s FROM Statement s WHERE s.user.id = :userId AND s.reviewNotifiedOn IS NULL AND s.createdAt BETWEEN :from AND :to AND (s.verdict IS NULL OR s.verdict <> com.financeos.domain.statement.StatementVerdict.REJECTED) ORDER BY s.createdAt ASC")
    List<Statement> findReviewDigestCandidates(@Param("userId") UUID userId, @Param("from") java.time.Instant from, @Param("to") java.time.Instant to);

    interface AnchorStatementProjection {
        UUID getId();
        LocalDate getPeriodEnd();
        java.math.BigDecimal getClosingBalance();
    }

    @Query("SELECT s FROM Statement s JOIN FETCH s.creditCardDetails d WHERE s.account.id = :accountId AND s.statementType = 'credit_card' AND s.verdict != com.financeos.domain.statement.StatementVerdict.REJECTED ORDER BY s.periodEnd ASC NULLS LAST, s.createdAt ASC")
    List<Statement> findQualifyingCreditCardStatements(@Param("accountId") UUID accountId);

    /** {@link #findQualifyingCreditCardStatements} for several accounts at once (the expected-statement inbox rows). */
    @Query("SELECT s FROM Statement s JOIN FETCH s.creditCardDetails d WHERE s.account.id IN :accountIds AND s.statementType = 'credit_card' AND s.verdict != com.financeos.domain.statement.StatementVerdict.REJECTED ORDER BY s.periodEnd ASC NULLS LAST, s.createdAt ASC")
    List<Statement> findQualifyingCreditCardStatementsIn(@Param("accountIds") java.util.Collection<UUID> accountIds);

    /** What picks the latest live statement of a card: {@link #findQualifyingCreditCardStatements}' rows without their entities. */
    interface QualifyingStatementKey {
        UUID getId();
        UUID getAccountId();
        LocalDate getPeriodEnd();
        java.time.Instant getCreatedAt();
    }

    /** {@link #findQualifyingCreditCardStatements} for several accounts at once, keys only (the bills list), oldest period first. */
    @Query("SELECT s.id AS id, s.account.id AS accountId, s.periodEnd AS periodEnd, s.createdAt AS createdAt FROM Statement s JOIN s.creditCardDetails d WHERE s.account.id IN :accountIds AND s.statementType = 'credit_card' AND s.verdict != com.financeos.domain.statement.StatementVerdict.REJECTED ORDER BY s.periodEnd ASC NULLS LAST, s.createdAt ASC")
    List<QualifyingStatementKey> findQualifyingCreditCardStatementKeysIn(@Param("accountIds") java.util.Collection<UUID> accountIds);

    /** The statements with these ids, credit-card details fetched with them. */
    @EntityGraph(attributePaths = {"creditCardDetails"})
    @Query("SELECT s FROM Statement s WHERE s.id IN :ids")
    List<Statement> findWithCreditCardDetailsByIdIn(@Param("ids") java.util.Collection<UUID> ids);

    /** The dates and verdict of a statement: all the billing cycles read of it. */
    interface StatementIdPeriod {
        UUID getId();
        LocalDate getPeriodStart();
        LocalDate getPeriodEnd();
    }

    /** The periods of these statements, no entities (the not-on-statement detail of a transaction page). */
    @Query("SELECT s.id AS id, s.periodStart AS periodStart, s.periodEnd AS periodEnd FROM Statement s WHERE s.id IN :ids")
    List<StatementIdPeriod> findPeriodsByIdIn(@Param("ids") java.util.Collection<UUID> ids);

    /** A statement's id, account, period and verdict: what coverage and matching read. */
    interface StatementCoveragePeriod {
        UUID getId();
        UUID getAccountId();
        LocalDate getPeriodStart();
        LocalDate getPeriodEnd();
        com.financeos.domain.statement.StatementVerdict getVerdict();
    }

    /** Every statement's id and period of several accounts, no entities (statement coverage and alert matching). */
    @Query("SELECT s.id AS id, s.account.id AS accountId, s.periodStart AS periodStart, s.periodEnd AS periodEnd, s.verdict AS verdict FROM Statement s WHERE s.account.id IN :accountIds")
    List<StatementCoveragePeriod> findCoveragePeriodsByAccountIdIn(@Param("accountIds") java.util.Collection<UUID> accountIds);

    interface StatementPeriod {
        UUID getAccountId();
        LocalDate getPeriodStart();
        LocalDate getPeriodEnd();
        com.financeos.domain.statement.StatementVerdict getVerdict();
    }

    /** Every statement's period of several accounts (the bills list's next expected statement), no entities. */
    @Query("SELECT s.account.id AS accountId, s.periodStart AS periodStart, s.periodEnd AS periodEnd, s.verdict AS verdict FROM Statement s WHERE s.account.id IN :accountIds")
    List<StatementPeriod> findPeriodsByAccountIdIn(@Param("accountIds") java.util.Collection<UUID> accountIds);

    /** Every non-rejected credit-card statement of the user, details (if any) and account fetched, for the missing-details scan. */
    @Query("SELECT s FROM Statement s LEFT JOIN FETCH s.creditCardDetails d JOIN FETCH s.account a WHERE s.user.id = :userId AND s.statementType = 'credit_card' AND (s.verdict IS NULL OR s.verdict <> com.financeos.domain.statement.StatementVerdict.REJECTED) ORDER BY s.periodEnd DESC NULLS LAST, s.createdAt DESC")
    List<Statement> findLiveCreditCardStatementsByUser(@Param("userId") UUID userId);

    interface StatementLastLine {
        UUID getStatementId();
        LocalDate getLastLineDate();
    }

    /** {@link #findLastLineDate} for several statements at once; a statement without lines has no row. */
    @Query("SELECT st.id.statementId AS statementId, MAX(t.date) AS lastLineDate FROM StatementTransaction st, Transaction t "
           + "WHERE st.id.statementId IN :statementIds AND t.id = st.id.transactionId GROUP BY st.id.statementId")
    List<StatementLastLine> findLastLineDates(@Param("statementIds") java.util.Collection<UUID> statementIds);

    /**
     * The statements an account balance can anchor on, latest first: dated, not rejected, with a
     * closing balance — the parser's, else (credit cards) the total amount due, the same figure:
     * what the card owed when the statement closed. A card statement the parser could not
     * reconcile carries no closing balance yet still prints the total due, and the bill
     * ({@code CardBillService}) already treats it as the current statement; without the fallback
     * the balance would stay anchored on the previous statement and disagree with the bill. The
     * batch query ({@code AccountRepositoryCustomImpl.findAccountBalanceBatches}) applies the same rule.
     */
    @Query("SELECT s.id AS id, s.periodEnd AS periodEnd, COALESCE(s.closingBalance, d.totalAmountDue) AS closingBalance "
           + "FROM Statement s LEFT JOIN s.creditCardDetails d "
           + "WHERE s.account.id = :accountId AND s.periodEnd IS NOT NULL "
           + "AND COALESCE(s.closingBalance, d.totalAmountDue) IS NOT NULL "
           + "AND s.verdict != com.financeos.domain.statement.StatementVerdict.REJECTED "
           + "ORDER BY s.periodEnd DESC, s.createdAt DESC")
    List<AnchorStatementProjection> findEligibleAnchorStatements(@Param("accountId") UUID accountId, org.springframework.data.domain.Pageable pageable);

    /**
     * The latest transaction date among the statement's linked lines, null when it has none: with
     * the period end, the last day the statement bills (see
     * {@link com.financeos.domain.account.BalanceMath#cutoff}).
     */
    @Query("SELECT MAX(t.date) FROM StatementTransaction st, Transaction t WHERE st.id.statementId = :statementId AND t.id = st.id.transactionId")
    LocalDate findLastLineDate(@Param("statementId") UUID statementId);

    /**
     * Credit limits printed on the account's non-rejected statements, newest first (pass a one-row
     * page for the latest): the utilisation fallback for a card without a limit of its own.
     */
    @Query("SELECT d.creditLimit FROM StatementCreditCardDetails d JOIN d.statement s " +
           "WHERE s.account.id = :accountId AND d.creditLimit IS NOT NULL " +
           "AND (s.verdict IS NULL OR s.verdict <> com.financeos.domain.statement.StatementVerdict.REJECTED) " +
           "ORDER BY s.periodEnd DESC NULLS LAST, s.createdAt DESC")
    List<java.math.BigDecimal> findLatestCreditLimits(@Param("accountId") UUID accountId,
                                                       org.springframework.data.domain.Pageable pageable);
}
